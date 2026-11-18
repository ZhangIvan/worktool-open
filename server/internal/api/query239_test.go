package api

import (
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"testing"
	"time"
)

const qr239Body = `{"type":504,"extraText":"239","groupName":"local-group","qrcode":"local-qr"}`

func qr239Fixture(t *testing.T) (*Server, *sqlite.DB, context.Context, *sqlite.QueryRetention, *scheduler.Service, *receiver, *OutboxWorker) {
	t.Helper()
	s, db := newEventsServer(t)
	q, e := db.OpenRuntimeQueryRetention(context.Background(), true, "", "", true)
	if e != nil {
		t.Fatal(e)
	}
	if e = s.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	ctx := queryPairFixture(t, db, "qr-device", "qr-robot", time.Now())
	r := newReceiver(t, "local-secret", 0)
	bindRobotCallback(t, db, "qr-robot", 0, r.srv.URL+"/callback")
	p := scheduler.New(db, statemachine.Default())
	p.QueryRetention = q
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "local-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.QueryRetention = q
	return s, db, ctx, q, p, r, w
}
func insertQR239(t *testing.T, db *sqlite.DB, ctx context.Context, id string) {
	t.Helper()
	if e := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: "qr-device", CommandType: 239, Payload: `{"type":239}`, State: "running", CreatedAt: time.Now().UTC()}); e != nil {
		t.Fatal(e)
	}
}
func TestQuery239ActualResultReleasesOnlyFrozenTypeZero(t *testing.T) {
	s, db, ctx, q, p, r, w := qr239Fixture(t)
	insertQR239(t, db, ctx, "qr-command")
	if ok, e := s.HandleQueryResult(ctx, "qr-device", "qr-command", json.RawMessage(qr239Body)); e != nil || !ok {
		t.Fatal(ok, e)
	}
	rec, e := q.Record(ctx, "qr-device", "qr-command", time.Now(), true)
	if e != nil || rec.DataState != "provisional" {
		t.Fatal(rec, e)
	}
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if r.attempts() != 0 {
		t.Fatal("body falsely confirmed")
	}
	if e = p.ReconcileJournal(ctx, "qr-device", []scheduler.JournalEntry{{CommandID: "qr-command", Started: true, Outcome: "success"}}); e != nil {
		t.Fatal(e)
	}
	rec, e = q.Record(ctx, "qr-device", "qr-command", time.Now(), true)
	if e != nil || rec.DataState != "provisional" {
		t.Fatal("journal invented confirmation", e)
	}
	if _, e = p.HandleResult(ctx, "qr-command", &wire.ExecResult{Type: 239, ErrorCode: 0, TimeCost: 432}); e != nil {
		t.Fatal(e)
	}
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if r.attempts() != 1 || r.badSignSeen {
		t.Fatal("delivery", r.attempts())
	}
	var body map[string]any
	if e = json.Unmarshal([]byte(r.gotBodies[0]), &body); e != nil {
		t.Fatal(e)
	}
	if body["type"] != float64(0) || body["messageId"] != "qr-command" || body["qrCode"] != "local-qr" || len(body) != 4 {
		t.Fatal(body)
	}
}
func TestQuery239FailureExpiryDisableAndReceiverChange(t *testing.T) {
	for _, mode := range []string{"failure", "expiry", "disable", "receiver", "rebind"} {
		t.Run(mode, func(t *testing.T) {
			s, db, ctx, q, p, r, w := qr239Fixture(t)
			insertQR239(t, db, ctx, "qr-command")
			if _, e := s.HandleQueryResult(ctx, "qr-device", "qr-command", json.RawMessage(qr239Body)); e != nil {
				t.Fatal(e)
			}
			if mode == "disable" {
				tx, e := db.Tx(ctx)
				if e != nil {
					t.Fatal(e)
				}
				if e = q.SetConfigTx(ctx, tx, 1, "B", false, "local", time.Now()); e != nil {
					t.Fatal(e)
				}
				if e = tx.Commit(); e != nil {
					t.Fatal(e)
				}
			}
			if mode == "expiry" {
				w.now = func() time.Time { return time.Now().Add(8 * 24 * time.Hour) }
			}
			if mode == "receiver" {
				if _, e := db.Exec(ctx, `UPDATE openapi_callbacks SET updated_ms=updated_ms+1 WHERE type=0`); e != nil {
					t.Fatal(e)
				}
			}
			if mode == "rebind" {
				if _, e := db.Exec(ctx, `UPDATE devices SET robot_id='new' WHERE device_id='qr-device'`); e != nil {
					t.Fatal(e)
				}
			}
			code := 0
			if mode == "failure" {
				code = 201104
			}
			_, e := p.HandleResult(ctx, "qr-command", &wire.ExecResult{Type: 239, ErrorCode: code})
			if e != nil && mode != "rebind" {
				t.Fatal(e)
			}
			if e = w.DeliverDue(ctx); e != nil && mode != "rebind" {
				t.Fatal(e)
			}
			if r.attempts() != 0 {
				t.Fatal("forbidden delivery")
			}
			if mode == "failure" {
				rec, e := q.Record(ctx, "qr-device", "qr-command", time.Now(), true)
				if e != nil || len(rec.Body) != 0 {
					t.Fatal("failed body retained", e)
				}
			}
		})
	}
}
func TestQuery239SourceRejectsNoMarkerWrongCommandAndOld(t *testing.T) {
	s, db, ctx, _, _, _, _ := qr239Fixture(t)
	insertQR239(t, db, ctx, "qr-command")
	for _, body := range []string{`{"type":504,"groupName":"g","qrcode":"q"}`, `{"type":504,"extraText":"504","groupName":"g","qrcode":"q"}`, `{"type":504,"extraText":"239","groupName":"g","qrcode":"q","unexpected":"private"}`, `{"type":504,"extraText":"239","groupName":"g","qrcode":"  \t"}`} {
		if ok, e := s.HandleQueryResult(ctx, "qr-device", "qr-command", json.RawMessage(body)); ok {
			t.Fatal("bad body accepted", body, e)
		}
	}
	if ok, e := s.HandleQueryResult(context.Background(), "qr-device", "qr-command", json.RawMessage(qr239Body)); e == nil || ok {
		t.Fatal("owner missing accepted")
	}
	if ok, e := s.HandleQueryResult(ctx, "qr-device", "old-command", json.RawMessage(qr239Body)); e == nil || ok {
		t.Fatal("old accepted")
	}
}
func TestQuery239ExtensionDisableRevokesPendingAndUnstarted(t *testing.T) {
	s, db, ctx, q, p, r, w := qr239Fixture(t)
	insertQR239(t, db, ctx, "pending")
	insertQR239(t, db, ctx, "not-started")
	if _, e := db.Exec(ctx, `UPDATE commands SET state='queued' WHERE command_id='not-started'`); e != nil {
		t.Fatal(e)
	}
	if _, e := s.HandleQueryResult(ctx, "qr-device", "pending", json.RawMessage(qr239Body)); e != nil {
		t.Fatal(e)
	}
	if _, e := p.HandleResult(ctx, "pending", &wire.ExecResult{Type: 239, ErrorCode: 0}); e != nil {
		t.Fatal(e)
	}
	var e error
	q, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", false)
	if e != nil {
		t.Fatal(e)
	}
	q, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", true)
	if e != nil {
		t.Fatal(e)
	}
	s.QueryRetention = q
	w.QueryRetention = q
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if r.attempts() != 0 {
		t.Fatal("re-enabled extension replayed callback")
	}
	rows, e := db.QueuedForTarget(ctx, "qr-device", 10)
	if e != nil || len(rows) != 0 {
		t.Fatal("old queued command became dispatchable", rows, e)
	}
	if ok, e := s.HandleQueryResult(ctx, "qr-device", "not-started", json.RawMessage(qr239Body)); e == nil || ok {
		t.Fatal("late revoked body admitted")
	}
}
func TestQuery239NoTypeZeroCannotFallBackOrEnroll(t *testing.T) {
	s, db, ctx, _, _, r, _ := qr239Fixture(t)
	if _, e := db.Exec(ctx, `DELETE FROM openapi_callbacks WHERE type=0`); e != nil {
		t.Fatal(e)
	}
	bindRobotCallback(t, db, "qr-robot", 11, r.srv.URL+"/callback")
	e := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "no-type-zero", Target: "qr-device", CommandType: 239, Payload: `{}`, State: "queued", CreatedAt: time.Now()})
	if e == nil {
		t.Fatal("fallback receiver accepted")
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM commands WHERE command_id='no-type-zero'`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal("failed enrollment left executable command", e)
	}
	if ok, e := s.HandleQueryResult(ctx, "wrong-device", "no-type-zero", json.RawMessage(qr239Body)); e == nil || ok {
		t.Fatal("wrong device accepted")
	}
}

func TestQuery239OppositeActualReceiptClearsBodyInSameTransaction(t *testing.T) {
	s, db, ctx, _, p, _, _ := qr239Fixture(t)
	insertQR239(t, db, ctx, "conflicting")
	if _, e := s.HandleQueryResult(ctx, "qr-device", "conflicting", json.RawMessage(qr239Body)); e != nil {
		t.Fatal(e)
	}
	if _, e := p.HandleResult(ctx, "conflicting", &wire.ExecResult{Type: 239, ErrorCode: 0, TimeCost: 12}); e != nil {
		t.Fatal(e)
	}
	if _, e := p.HandleResult(ctx, "conflicting", &wire.ExecResult{Type: 239, ErrorCode: 201104, TimeCost: 13}); e != nil {
		t.Fatal(e)
	}
	rows, e := db.QueryDump(ctx, `SELECT body,data_state,delivery_state FROM query_retention_v1 WHERE command_id='conflicting'`)
	if e != nil || len(rows) != 1 || rows[0][0] != "" || rows[0][1] != "terminal_conflict" || rows[0][2] != "suppressed" {
		t.Fatal("raw committed conflict body", rows, e)
	}
}
