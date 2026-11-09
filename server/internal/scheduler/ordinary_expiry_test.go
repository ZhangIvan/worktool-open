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

func TestOrdinaryExpiryTerminalReplay(t *testing.T) {
	for _, code := range []int{0, 1} {
		t.Run(map[int]string{0: "same-success", 1: "conflicting-failure"}[code], func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			now := *f.now
			q, e := f.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
			if e != nil {
				t.Fatal(e)
			}
			f.svc.QueryRetention = q
			ctx = queryPairFixture(t, f.db, testTarget, "synthetic", *f.now)
			if e = f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "terminal-expiry", Target: testTarget, CommandType: 506, Payload: `{}`, State: "running", CreatedAt: now}); e != nil {
				t.Fatal(e)
			}
			if _, e = q.Admit(ctx, testTarget, "terminal-expiry", json.RawMessage(`{"type":506,"corpList":["synthetic"]}`), now); e != nil {
				t.Fatal(e)
			}
			if _, e = f.svc.HandleResult(ctx, "terminal-expiry", &wire.ExecResult{Type: 506, ErrorCode: 0}); e != nil {
				t.Fatal(e)
			}
			f.advance(7 * 24 * time.Hour)
			state, e := f.svc.HandleResult(ctx, "terminal-expiry", &wire.ExecResult{Type: 506, ErrorCode: code})
			if e != nil || state != "succeeded" {
				t.Fatal("execution-state contract", state, e)
			}
			rows, e := f.db.QueryDump(ctx, `SELECT body FROM query_retention_v1 WHERE command_id='terminal-expiry'`)
			if e != nil || len(rows) != 1 || rows[0][0] != "" {
				t.Fatal("terminal replay retained expired body", rows, e)
			}
		})
	}
}
