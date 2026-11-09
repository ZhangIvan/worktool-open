package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"testing"
)

// Invalid 505 receipts return before reliable canonicalization/ledger handling.
// This is not a reliable protocol or JCS conformance test.
func TestRecent505DirectReceiptBodyRejected(t *testing.T) {
	for _, route := range []string{"ordinary", "reliable"} {
		t.Run(route, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			now := *f.now
			q, err := f.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
			if err != nil {
				t.Fatal(err)
			}
			f.svc.QueryRetention = q
			ctx = queryPairFixture(t, f.db, testTarget, "synthetic", now)
			if err = f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "recent", Target: testTarget, CommandType: 505, Payload: `{}`, State: "running", CreatedAt: now}); err != nil {
				t.Fatal(err)
			}
			if _, err = f.db.OpenSyntheticReliableInbox(ctx, sqlite.DefaultReliableLimits()); err != nil {
				t.Fatal(err)
			}
			r := &wire.ExecResult{Type: 505, ErrorCode: 0}
			if route == "ordinary" {
				r.RawMsg = "synthetic-private"
				_, err = f.svc.HandleResult(ctx, "recent", r)
			} else {
				tx, e := f.db.Tx(ctx)
				if e != nil {
					t.Fatal(e)
				}
				_, err = f.svc.HandleReliableResultTx(ctx, tx, testTarget, "recent", r, json.RawMessage(`[{"type":505,"errorCode":0,"messageList":["synthetic-private"]}]`))
				tx.Rollback()
			}
			if err == nil || err.Error() != "invalid recent query execution receipt" {
				t.Fatal("expected the pre-canonical 505 guard rejection", err)
			}
			cmd, found, err := f.db.GetCommand(ctx, "recent")
			if err != nil || !found || cmd.State != "running" {
				t.Fatal(cmd, err)
			}
			for _, table := range []string{"outbox", "reliable_result_v1", "query_retention_v1"} {
				rows, err := f.db.QueryDump(ctx, "SELECT count(*) FROM "+table)
				if err != nil || rows[0][0] != "0" {
					t.Fatal(table, rows, err)
				}
			}
		})
	}
}
