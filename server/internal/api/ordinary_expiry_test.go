package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"testing"
	"time"
)

func TestOrdinaryExpiryActualQueryRoute(t *testing.T) {
	for _, mode := range []string{"A", "B"} {
		t.Run(mode, func(t *testing.T) {
			ctx := context.Background()
			s, db := newEventsServer(t)
			now := time.Unix(1800000000, 0)
			s.Now = func() time.Time { return now }
			q, e := db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
			if e != nil {
				t.Fatal(e)
			}
			if e = s.EnableSyntheticQueryRetention(q); e != nil {
				t.Fatal(e)
			}
			if mode == "A" {
				tx, e := db.Tx(ctx)
				if e != nil {
					t.Fatal(e)
				}
				if e = q.SetConfigTx(ctx, tx, 1, "A", true, "admin", now); e != nil {
					tx.Rollback()
					t.Fatal(e)
				}
				if e = tx.Commit(); e != nil {
					t.Fatal(e)
				}
			}
			ctx = queryPairFixture(t, db, "synthetic-device", "synthetic", now)
			if e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "route-expiry", Target: "synthetic-device", CommandType: 506, Payload: `{}`, State: "running", CreatedAt: now}); e != nil {
				t.Fatal(e)
			}
			if ok, e := s.HandleQueryResult(ctx, "synthetic-device", "route-expiry", json.RawMessage(`{"type":506,"corpList":["original"]}`)); e != nil || !ok {
				t.Fatal(ok, e)
			}
			ttl := 48 * time.Hour
			if mode == "A" {
				ttl = 24 * time.Hour
			}
			now = now.Add(ttl)
			if ok, e := s.HandleQueryResult(ctx, "synthetic-device", "route-expiry", json.RawMessage(`{"type":506,"corpList":["different"]}`)); e != nil || !ok {
				t.Fatal("conflict contract", ok, e)
			}
			rows, e := db.QueryDump(ctx, `SELECT body,data_state FROM query_retention_v1 WHERE command_id='route-expiry'`)
			if e != nil || len(rows) != 1 || rows[0][0] != "" || rows[0][1] != "conflict" {
				t.Fatal(rows, e)
			}
			if _, ok, e := q.AcquirePermit(ctx, "route-expiry", now); e != nil || ok {
				t.Fatal("expired conflict send", ok, e)
			}
		})
	}
}
