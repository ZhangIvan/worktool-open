package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"testing"
	"time"
)

func TestQueryRetentionSchedulerTerminalRelease(t *testing.T) {
	for _, route := range []string{"ordinary-success", "ordinary-failure", "reliable-success"} {
		t.Run(route, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			first := *f.now
			q, e := f.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: first, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
			if e != nil {
				t.Fatal(e)
			}
			f.svc.QueryRetention = q
			ctx = queryPairFixture(t, f.db, testTarget, "synthetic", *f.now)
			e = f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "retained", Target: testTarget, CommandType: 506, Payload: `{}`, State: "running", CreatedAt: first})
			if e != nil {
				t.Fatal(e)
			}
			item := json.RawMessage(`{"type":506,"corpList":["synthetic"]}`)
			if _, e = q.Admit(ctx, testTarget, "retained", item, first); e != nil {
				t.Fatal(e)
			}
			f.advance(time.Hour)
			result := &wire.ExecResult{Type: 506, ErrorCode: 0}
			if route == "ordinary-failure" {
				result.ErrorCode = 1
			}
			if route == "reliable-success" {
				if _, e = f.db.OpenSyntheticReliableInbox(ctx, sqlite.DefaultReliableLimits()); e != nil {
					t.Fatal(e)
				}
				tx, e := f.db.Tx(ctx)
				if e != nil {
					t.Fatal(e)
				}
				if _, e = f.svc.HandleReliableResultTx(ctx, tx, testTarget, "retained", result, json.RawMessage(`[{"type":506,"errorCode":0}]`)); e != nil {
					tx.Rollback()
					t.Fatal(e)
				}
				if e = tx.Commit(); e != nil {
					t.Fatal(e)
				}
			} else {
				if _, e = f.svc.HandleResult(ctx, "retained", result); e != nil {
					t.Fatal(e)
				}
			}
			// Direct SQL asserts that the hook ran in the execution transaction; Record
			// would itself release and could hide a missing scheduler hook.
			rows, e := f.db.QueryDump(ctx, `SELECT data_state,delivery_state,body_expires FROM query_retention_v1 WHERE command_id='retained'`)
			if e != nil || len(rows) != 1 {
				t.Fatal(rows, e)
			}
			if route == "ordinary-failure" {
				if rows[0][0] != "rejected-terminal" || rows[0][1] != "suppressed" {
					t.Fatal(rows)
				}
			} else {
				if rows[0][0] != "confirmed" || rows[0][1] != "pending" {
					t.Fatal("terminal hook missing", rows)
				}
			}
		})
	}
}

func TestQueryRetentionRealSubmitAndConflictingTerminal(t *testing.T) {
	for _, kind := range []string{"success-to-failure", "failure-to-success", "reliable-conflict"} {
		t.Run(kind, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			first := *f.now
			q, err := f.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: first, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
			if err != nil {
				t.Fatal(err)
			}
			f.svc.QueryRetention = q
			ctx = queryPairFixture(t, f.db, testTarget, "synthetic", *f.now)
			req := SubmitRequest{Target: testTarget, CommandType: 506, Payload: `{"type":506}`, RiskClass: RiskL0, Tenant: "synthetic", Actor: "synthetic", Operation: "query", Key: "same-key"}
			result, err := f.svc.Submit(ctx, req)
			if err != nil {
				t.Fatal(err)
			}
			id := result.CommandID
			repeated, err := f.svc.Submit(ctx, req)
			if err != nil || repeated.CommandID != id {
				t.Fatal(repeated, err)
			}
			newReq := req
			newReq.Key = "new-request"
			raw, _ := json.Marshal(map[string]any{"type": 506, "messageId": id})
			newReq.Payload = string(raw)
			distinct, e := f.svc.Submit(ctx, newReq)
			if e != nil || distinct.CommandID == id {
				t.Fatal("caller messageId reused server identity", distinct, e)
			}
			rows, err := f.db.QueryDump(ctx, `SELECT count(*) FROM query_retention_enrollment_v1 WHERE command_id=?`, id)
			if err != nil || rows[0][0] != "1" {
				t.Fatal("real submit not enrolled exactly once", rows, err)
			}
			if err = f.svc.MarkDispatched(ctx, id, 1, 1, "synthetic-event"); err != nil {
				t.Fatal(err)
			}
			if _, err = q.Admit(ctx, testTarget, id, json.RawMessage(`{"type":506,"corpList":[]}`), first); err != nil {
				t.Fatal(err)
			}
			firstCode := 0
			if kind == "failure-to-success" {
				firstCode = 1
			}
			send := func(code int) {
				t.Helper()
				r := &wire.ExecResult{Type: 506, ErrorCode: code}
				if kind == "reliable-conflict" {
					tx, e := f.db.Tx(ctx)
					if e != nil {
						t.Fatal(e)
					}
					raw, _ := json.Marshal([]*wire.ExecResult{r})
					_, e = f.svc.HandleReliableResultTx(ctx, tx, testTarget, id, r, raw)
					if e != nil {
						tx.Rollback()
						t.Fatal(e)
					}
					if e = tx.Commit(); e != nil {
						t.Fatal(e)
					}
				} else {
					if _, e := f.svc.HandleResult(ctx, id, r); e != nil {
						t.Fatal(e)
					}
				}
			}
			if kind == "reliable-conflict" {
				if _, err = f.db.OpenSyntheticReliableInbox(ctx, sqlite.DefaultReliableLimits()); err != nil {
					t.Fatal(err)
				}
			}
			f.advance(time.Hour)
			send(firstCode)
			before, _, err := f.db.GetCommand(ctx, id)
			if err != nil {
				t.Fatal(err)
			}
			send(firstCode) // duplicate remains idempotent, with no anchor movement.
			f.advance(time.Hour)
			send(1 - firstCode)
			after, _, err := f.db.GetCommand(ctx, id)
			if err != nil || after.State != before.State || after.TerminalAt != before.TerminalAt {
				t.Fatal("conflict rewrote execution", before, after, err)
			}
			row, err := q.Record(ctx, testTarget, id, *f.now, false)
			if err != nil || row.DataState != "terminal_conflict" || row.DeliveryState != "suppressed" {
				t.Fatal(row, err)
			}
			if _, ok, err := q.AcquirePermit(ctx, id, *f.now); err != nil || ok {
				t.Fatal("conflicting terminal released", ok, err)
			}
		})
	}
}
