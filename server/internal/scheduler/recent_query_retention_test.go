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

func TestRecent505SchedulerTerminalRelease(t *testing.T) {
	for _, route := range []string{"ordinary-success", "ordinary-failure"} {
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
			e = f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "retained", Target: testTarget, CommandType: 505, Payload: `{}`, State: "running", CreatedAt: first})
			if e != nil {
				t.Fatal(e)
			}
			item := json.RawMessage(`{"type":505,"messageList":["synthetic"]}`)
			if _, e = q.Admit(ctx, testTarget, "retained", item, first); e != nil {
				t.Fatal(e)
			}
			f.advance(time.Hour)
			result := &wire.ExecResult{Type: 505, ErrorCode: 0}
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
				if _, e = f.svc.HandleReliableResultTx(ctx, tx, testTarget, "retained", result, json.RawMessage(`[{"type":505,"errorCode":0}]`)); e != nil {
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
