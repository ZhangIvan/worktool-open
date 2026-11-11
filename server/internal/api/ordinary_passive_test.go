package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"
)

func passiveFixture(t *testing.T) (*Server, *sqlite.DB, context.Context, *receiver, *OutboxWorker) {
	t.Helper()
	s, db := newEventsServer(t)
	ctx := queryPairFixture(t, db, "passive-device", "passive-robot", time.Now().UTC())
	r := newReceiver(t, "secret", 0)
	bindRobotCallback(t, db, "passive-robot", 11, r.srv.URL+"/callback")
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackURL: r.srv.URL + "/callback", CallbackSecret: "secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	return s, db, ctx, r, w
}
func passiveCount(t *testing.T, db *sqlite.DB, table string) string {
	t.Helper()
	r, e := db.QueryDump(context.Background(), "SELECT COUNT(*) FROM "+table)
	if e != nil {
		t.Fatal(e)
	}
	return r[0][0]
}

const passiveEvent = `[{"type":105,"friendName":"local-test"}]`

func TestOrdinaryPassiveAtomicDuplicateAndWire(t *testing.T) {
	s, db, ctx, r, w := passiveFixture(t)
	for i := 0; i < 2; i++ {
		h, d, c, _, e := s.HandleOrdinaryPassiveFrame(ctx, "passive-device", "", "event", "digest", json.RawMessage(passiveEvent))
		if !h || d != (i == 1) || c || e != nil {
			t.Fatal(h, d, c, e)
		}
	}
	if passiveCount(t, db, "inbound_events") != "1" || passiveCount(t, db, "outbox") != "1" {
		t.Fatal("duplicate side effect")
	}
	deliverAll(t, w)
	if r.attempts() != 1 || r.badSignSeen {
		t.Fatal("delivery/signature", r.attempts())
	}
	if strings.Contains(r.gotBodies[0], passiveRouteField) || strings.Contains(r.gotBodies[0], "incarnation") {
		t.Fatal("private route leaked")
	}
	if !strings.Contains(r.gotBodies[0], "local-test") {
		t.Fatal("body lost")
	}
}
func TestOrdinaryPassiveAtomicRollback(t *testing.T) {
	for _, table := range []string{"outbox", "audit_log", "inbound_events"} {
		t.Run(table, func(t *testing.T) {
			s, db, ctx, _, _ := passiveFixture(t)
			if _, e := db.Exec(ctx, "CREATE TRIGGER passive_abort BEFORE INSERT ON "+table+" BEGIN SELECT RAISE(ABORT,'test'); END"); e != nil {
				t.Fatal(e)
			}
			h, _, _, _, e := s.HandleOrdinaryPassiveFrame(ctx, "passive-device", "", "event", "digest", json.RawMessage(passiveEvent))
			if !h || e == nil {
				t.Fatal("failure not surfaced")
			}
			if passiveCount(t, db, "inbound_events") != "0" || passiveCount(t, db, "outbox") != "0" {
				t.Fatal("partial commit")
			}
			if _, e = db.Exec(ctx, "DROP TRIGGER passive_abort"); e != nil {
				t.Fatal(e)
			}
			if _, _, _, _, e = s.HandleOrdinaryPassiveFrame(ctx, "passive-device", "", "event", "digest", json.RawMessage(passiveEvent)); e != nil {
				t.Fatal(e)
			}
			if passiveCount(t, db, "outbox") != "1" {
				t.Fatal("partial dedupe")
			}
		})
	}
}
func TestOrdinaryPassiveRevocationAndLegacyNoFallback(t *testing.T) {
	for _, mode := range []string{"robot", "receiver", "legacy"} {
		t.Run(mode, func(t *testing.T) {
			s, db, ctx, r, w := passiveFixture(t)
			if mode == "legacy" {
				tx, e := db.Tx(ctx)
				if e != nil {
					t.Fatal(e)
				}
				e = db.EnqueueOutbox(ctx, tx, outboxKindEventCallback, "passive-device", map[string]any{"type": 105}, time.Now())
				if e != nil {
					t.Fatal(e)
				}
				if e = tx.Commit(); e != nil {
					t.Fatal(e)
				}
			} else {
				if _, _, _, _, e := s.HandleOrdinaryPassiveFrame(ctx, "passive-device", "", "event", "digest", json.RawMessage(passiveEvent)); e != nil {
					t.Fatal(e)
				}
				q := `UPDATE devices SET robot_id='another' WHERE device_id='passive-device'`
				if mode == "receiver" {
					q = `UPDATE openapi_callbacks SET updated_ms=updated_ms+1 WHERE robot_id='passive-robot'`
				}
				if _, e := db.Exec(ctx, q); e != nil {
					t.Fatal(e)
				}
			}
			deliverAll(t, w)
			if r.attempts() != 0 {
				t.Fatal("revoked/historical delivery")
			}
			rows, e := db.QueryDump(ctx, `SELECT status FROM outbox`)
			if e != nil || len(rows) != 1 || rows[0][0] != "skipped" {
				t.Fatal(rows, e)
			}
		})
	}
}
func TestOrdinaryPassiveMissingOwnerMixedAndMessageMetadata(t *testing.T) {
	s, db, ctx, r, w := passiveFixture(t)
	if _, _, _, _, e := s.HandleOrdinaryPassiveFrame(context.Background(), "passive-device", "", "missing", "digest", json.RawMessage(passiveEvent)); e == nil {
		t.Fatal("untrusted owner")
	}
	if _, _, _, _, e := s.HandleOrdinaryPassiveFrame(ctx, "passive-device", "", "mixed", "digest", json.RawMessage(`[{"type":105,"friendName":"x"},{"type":503}]`)); e == nil {
		t.Fatal("mixed admitted")
	}
	if passiveCount(t, db, "inbound_events") != "0" {
		t.Fatal("refused remembered")
	}
	if _, _, _, _, e := s.HandleOrdinaryPassiveFrame(ctx, "passive-device", "", "message", "digest", json.RawMessage(`[{"type":101,"roomType":1,"subMessageList":[{"private":"never-on-wire"}]}]`)); e == nil || !strings.Contains(e.Error(), "CONTINUOUS_MESSAGE_BODY_UNSUPPORTED") {
		t.Fatal("unsupported private body must be explicit", e)
	}
	deliverAll(t, w)
	if r.attempts() != 0 || passiveCount(t, db, "inbound_events") != "0" || passiveCount(t, db, "outbox") != "0" {
		t.Fatal("unsupported body admitted or published")
	}

}
func TestOrdinaryPassiveRetryRestartAndConflict(t *testing.T) {
	s, db, ctx, r, w := passiveFixture(t)
	r.failFirst = 1
	if _, _, _, _, e := s.HandleOrdinaryPassiveFrame(ctx, "passive-device", "", "event", "digest", json.RawMessage(passiveEvent)); e != nil {
		t.Fatal(e)
	}
	if e := w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if r.attempts() != 1 {
		t.Fatal("first request")
	}
	// New worker, same persistent DB: retry sends the exact frozen payload.
	next, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	next.now = func() time.Time { return time.Now().Add(time.Hour) }
	if e = next.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if r.attempts() != 2 || r.gotBodies[0] != r.gotBodies[1] {
		t.Fatal("retry changed payload")
	}
	h, d, c, _, e := s.HandleOrdinaryPassiveFrame(ctx, "passive-device", "", "event", "changed", json.RawMessage(passiveEvent))
	if !h || !d || !c || e != nil {
		t.Fatal("event conflict", h, d, c, e)
	}
	if passiveCount(t, db, "outbox") != "1" {
		t.Fatal("conflict side effect")
	}
}

type forbiddenPassiveReplyBody struct{ t *testing.T }

func (b forbiddenPassiveReplyBody) Read([]byte) (int, error) {
	b.t.Fatal("ordinary passive callback must not parse a reply command")
	return 0, nil
}
func (b forbiddenPassiveReplyBody) Close() error { return nil }
func TestOrdinaryPassiveDoesNotAuthorizeReplyCommand(t *testing.T) {
	_, _, ctx, _, w := passiveFixture(t)
	w.maybeReplyOnBehalf(ctx, sqlite.OutboxItem{Kind: outboxKindMessagePush, CommandID: "passive-device"}, []byte(`{"receivedName":"private"}`), &http.Response{Body: forbiddenPassiveReplyBody{t}})
}
