package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestRetainedCallbackSuccessfulHTTPFailedCommitDoesNotReplay(t *testing.T) {
	s, db := newEventsServer(t)
	now := time.Now().UTC()
	s.Now = func() time.Time { return now }
	var calls atomic.Int32
	r := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { calls.Add(1); w.WriteHeader(204) }))
	defer r.Close()
	q, e := db.OpenSyntheticQueryRetention(context.Background(), sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(v []byte) (string, error) { h := sha256.Sum256(v); return hex.EncodeToString(h[:]), nil }})
	if e != nil {
		t.Fatal(e)
	}
	if e = s.EnableSyntheticQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	ctx := queryPairFixture(t, db, "synthetic-device", "synthetic-robot", now)
	bindRobotCallback(t, db, "synthetic-robot", 11, r.URL)
	cmd := sqlite.Command{CommandID: "synthetic-command", Target: "synthetic-device", CommandType: 505, Payload: `{}`, State: "running", CreatedAt: now}
	if e = db.InsertCommand(ctx, nil, cmd); e != nil {
		t.Fatal(e)
	}
	cmd.State = "succeeded"
	cmd.TerminalState = sql.NullString{String: "succeeded", Valid: true}
	cmd.TerminalAt = sql.NullTime{Time: now, Valid: true}
	if e = db.UpdateCommandState(ctx, nil, cmd); e != nil {
		t.Fatal(e)
	}
	if ok, e := s.HandleQueryResult(ctx, cmd.Target, cmd.CommandID, json.RawMessage(`{"type":505,"messageList":["synthetic"]}`)); e != nil || !ok {
		t.Fatal(ok, e)
	}
	if _, e = db.Exec(ctx, `CREATE TRIGGER fail_query_completion BEFORE UPDATE ON query_retention_v1 WHEN NEW.delivery_state='delivered' BEGIN SELECT RAISE(ABORT,'synthetic completion failure');END`); e != nil {
		t.Fatal(e)
	}
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "synthetic-key", Now: func() time.Time { return now }}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.QueryRetention = q
	if e = w.DeliverDue(ctx); e == nil {
		t.Fatal("completion failure hidden")
	}
	if calls.Load() != 1 {
		t.Fatal("expected actual HTTP")
	}
	rows, e := db.QueryDump(ctx, `SELECT delivery_state,http_status FROM query_retention_v1 WHERE command_id=?`, cmd.CommandID)
	if e != nil || rows[0][0] != "inflight" {
		t.Fatal("false delivery confirmation", rows, e)
	}
	if _, e = db.Exec(ctx, `DROP TRIGGER fail_query_completion`); e != nil {
		t.Fatal(e)
	}
	if e = q.RecoverInflight(ctx, now); e != nil {
		t.Fatal(e)
	}
	for i := 0; i < 2; i++ {
		if e = w.DeliverDue(ctx); e != nil {
			t.Fatal(e)
		}
	}
	rows, e = db.QueryDump(ctx, `SELECT delivery_state FROM query_retention_v1 WHERE command_id=?`, cmd.CommandID)
	if e != nil || rows[0][0] != "delivery_unknown" || calls.Load() != 1 {
		t.Fatal("unknown delivery replayed", rows, calls.Load(), e)
	}
}
