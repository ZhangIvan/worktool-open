package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"fmt"
	"testing"
	"time"
)

func TestOutboxDeadAuditFailureNeverRepeatsNetwork(t *testing.T) {
	db := newOutboxDB(t)
	ctx := context.Background()
	r := newReceiver(t, "synthetic-secret", 100)
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackURL: r.srv.URL + "/callback", CallbackSecret: "synthetic-secret", RetryDelays: []time.Duration{time.Millisecond}}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	now := time.Now().UTC().Add(time.Second)
	w.now = func() time.Time { return now }
	enqueueOutboxRow(t, db, "synthetic-dead")
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	now = now.Add(time.Second)
	if _, e = db.Exec(ctx, `CREATE TRIGGER fail_dead_audit BEFORE INSERT ON audit_log WHEN NEW.kind='outbox_dead_letter' BEGIN SELECT RAISE(ABORT,'synthetic audit failure');END`); e != nil {
		t.Fatal(e)
	}
	if e = w.DeliverDue(ctx); e == nil {
		t.Fatal("audit failure silently reported success")
	}
	if r.attempts() != 2 {
		t.Fatal("wrong terminal attempt count", r.attempts())
	}
	dead, e := db.OutboxByStatus(ctx, "dead")
	if e != nil || len(dead) != 1 || dead[0].Attempts != 2 {
		t.Fatal("dead state lost", dead, e)
	}
	// Restarting a worker must retry only local audit repair, not callback payload.
	w2, e := NewOutboxWorker(db, OutboxConfig{CallbackURL: r.srv.URL + "/callback", CallbackSecret: "synthetic-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	if e = w2.DeliverDue(ctx); e == nil {
		t.Fatal("persisting audit failure hidden after restart")
	}
	if r.attempts() != 2 {
		t.Fatal("dead callback resent")
	}
	if _, e = db.Exec(ctx, `DROP TRIGGER fail_dead_audit`); e != nil {
		t.Fatal(e)
	}
	for i := 0; i < 2; i++ {
		if e = w2.DeliverDue(ctx); e != nil {
			t.Fatal(e)
		}
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE kind='outbox_dead_letter' AND subject='synthetic-dead'`)
	if e != nil || rows[0][0] != "1" {
		t.Fatal("audit recovery not once", rows, e)
	}
	if r.attempts() != 2 {
		t.Fatal("repair resent callback")
	}
	dead, e = db.OutboxByStatus(ctx, "dead")
	if e != nil || len(dead) != 1 || dead[0].LastError != "http 500" {
		t.Fatal("repair altered terminal outcome", e)
	}
}

func TestOutboxDeadAuditRecoveryIsBoundedAndDoesNotAdoptLegacy(t *testing.T) {
	db := newOutboxDB(t)
	ctx := context.Background()
	now := time.Now().UTC()
	for i := 0; i < 34; i++ {
		enqueueOutboxRow(t, db, fmt.Sprintf("synthetic-%d", i))
	}
	if _, e := db.Exec(ctx, `UPDATE outbox SET status='dead',attempts=4,last_error=? WHERE id<=33`, sqlite.OutboxDeadAuditPending+"http 500"); e != nil {
		t.Fatal(e)
	}
	if _, e := db.Exec(ctx, `UPDATE outbox SET status='dead',attempts=4,last_error='http 500' WHERE id=34`); e != nil {
		t.Fatal(e)
	}
	for _, want := range []string{"32", "33", "33"} {
		if e := db.RecoverDeadOutboxAudits(ctx, now); e != nil {
			t.Fatal(e)
		}
		r, e := db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE kind='outbox_dead_letter'`)
		if e != nil || r[0][0] != want {
			t.Fatal("unbounded/duplicate/legacy adoption", r, e)
		}
	}
	r, e := db.QueryDump(ctx, `SELECT count(*) FROM outbox WHERE status='dead' AND attempts=4`)
	if e != nil || r[0][0] != "34" {
		t.Fatal("changed delivery state", r, e)
	}
}

func TestOutboxAuditRepairFailureDoesNotStarvePendingCallback(t *testing.T) {
	db := newOutboxDB(t)
	ctx := context.Background()
	r := newReceiver(t, "synthetic-secret", 0)
	enqueueOutboxRow(t, db, "synthetic-old-dead")
	if _, e := db.Exec(ctx, `UPDATE outbox SET status='dead',attempts=4,last_error=?`, sqlite.OutboxDeadAuditPending+"http 500"); e != nil {
		t.Fatal(e)
	}
	if _, e := db.Exec(ctx, `CREATE TRIGGER fail_dead_audit BEFORE INSERT ON audit_log WHEN NEW.kind='outbox_dead_letter' BEGIN SELECT RAISE(ABORT,'synthetic audit failure');END`); e != nil {
		t.Fatal(e)
	}
	enqueueOutboxRow(t, db, "synthetic-live")
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackURL: r.srv.URL + "/callback", CallbackSecret: "synthetic-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	if e = w.DeliverDue(ctx); e == nil {
		t.Fatal("audit failure hidden")
	}
	got, e := db.OutboxByStatus(ctx, "delivered")
	if e != nil || len(got) != 1 || got[0].CommandID != "synthetic-live" || r.attempts() != 1 {
		t.Fatal("repair starved unrelated callback", got, e)
	}
}
