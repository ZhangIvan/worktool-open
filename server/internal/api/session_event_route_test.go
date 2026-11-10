package api

import (
	"context"
	"testing"
	"time"
)

func TestSessionEventCallbackFrozenRouteRejectsChanges(t *testing.T) {
	for _, change := range []string{
		`UPDATE devices SET robot_id='robot-b' WHERE device_id='dev-a'`,
		`UPDATE devices SET paired_at=paired_at+1 WHERE device_id='dev-a'`,
		`UPDATE devices SET ed25519_public_key='changed' WHERE device_id='dev-a'`,
		`UPDATE openapi_callbacks SET updated_ms=updated_ms+1 WHERE robot_id='robot-a'`,
		`UPDATE openapi_callbacks SET callback_url='http://127.0.0.1:9/new' WHERE robot_id='robot-a'`,
		`DELETE FROM openapi_callbacks WHERE robot_id='robot-a'`,
		`UPDATE outbox SET payload='{"robotId":"robot-a","type":5,"timestamp":1}' WHERE kind='session_event'`,
	} {
		t.Run(change, func(t *testing.T) {
			s, db := newEventsServer(t)
			a := newReceiver(t, "secret", 0)
			b := newReceiver(t, "secret", 0)
			bindRobotCallback(t, db, "robot-a", 5, a.srv.URL)
			bindRobotCallback(t, db, "robot-b", 5, b.srv.URL)
			seedDevice(t, db, "dev-a", "robot-a")
			s.HandleSessionEvent(context.Background(), "dev-a", true)
			if len(outboxRowsByKind(t, db, outboxKindSessionEvent)) != 1 {
				t.Fatal("not enqueued")
			}
			if _, err := db.Exec(context.Background(), change); err != nil {
				t.Fatal(err)
			}
			w, err := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "secret"}, testLogger{t})
			if err != nil {
				t.Fatal(err)
			}
			deliverAll(t, w)
			if a.attempts() != 0 || b.attempts() != 0 {
				t.Fatal("stale event delivered")
			}
			rows, err := db.OutboxByStatus(context.Background(), "skipped")
			if err != nil || len(rows) != 1 {
				t.Fatalf("not skipped: %d %v", len(rows), err)
			}
		})
	}
}

func TestSessionEventCallbackFrozenRouteRetry(t *testing.T) {
	s, db := newEventsServer(t)
	r := newReceiver(t, "secret", 1)
	bindRobotCallback(t, db, "robot-a", 5, r.srv.URL+"/callback")
	seedDevice(t, db, "dev-a", "robot-a")
	s.HandleSessionEvent(context.Background(), "dev-a", true)
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	now := time.Now().UTC()
	w.now = func() time.Time { return now }
	if e := w.DeliverDue(context.Background()); e != nil {
		t.Fatal(e)
	}
	now = now.Add(time.Hour)
	if e := w.DeliverDue(context.Background()); e != nil {
		t.Fatal(e)
	}
	if r.attempts() != 2 || r.badSignSeen {
		t.Fatalf("retry/signature %d %v", r.attempts(), r.badSignSeen)
	}
	rows, e := db.OutboxByStatus(context.Background(), "delivered")
	if e != nil || len(rows) != 1 {
		t.Fatalf("not delivered %v", e)
	}
}
