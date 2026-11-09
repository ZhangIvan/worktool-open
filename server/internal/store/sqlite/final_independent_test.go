package sqlite

import (
	"context"
	"encoding/json"
	"testing"
	"time"
)

func TestFinalReviewOrdinaryConflictAtExpiryErasesBody(t *testing.T) {
	ctx := context.Background()
	db, q, now := queryRetentionFixture(t)
	queryRetentionCommand(t, db, "expiry-conflict", now)
	if _, e := q.Admit(ctx, "synthetic-device", "expiry-conflict", json.RawMessage(`{"type":506,"corpList":["synthetic-sensitive"]}`), now); e != nil {
		t.Fatal(e)
	}
	r, e := q.Admit(ctx, "synthetic-device", "expiry-conflict", json.RawMessage(`{"type":506,"corpList":["different"]}`), now.Add(48*time.Hour))
	if e != nil {
		t.Fatal(e)
	}
	rows, e := db.QueryDump(ctx, `SELECT body,data_state FROM query_retention_v1 WHERE command_id='expiry-conflict'`)
	if e != nil {
		t.Fatal(e)
	}
	if len(rows) != 1 || rows[0][0] != "" || len(r.Body) > 0 {
		t.Fatalf("successful ordinary admission at expiry retained/returned body: db=%v returned=%s", rows, r.Body)
	}
}
