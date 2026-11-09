package api

import (
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

// Independent synthetic review only: direct methods, no network or device session.
func TestReviewLegacyDisabledEventSemantics(t *testing.T) {
	s, db := newEventsServer(t)
	setEventSwitches(t, db, false, false)
	for _, body := range []string{`{"type":105,"friendName":"synthetic"}`, `{"type":105}`, `{"type":102,"groupName":"synthetic","roomType":9}`} {
		ok, err := s.HandleDeviceEvent(context.Background(), "synthetic", json.RawMessage(body))
		if ok || err != nil {
			t.Fatalf("legacy disabled changed: %v %v", ok, err)
		}
	}
	for _, table := range []string{"outbox", "audit_log"} {
		rows, err := db.QueryDump(context.Background(), `SELECT COUNT(*) FROM `+table)
		if err != nil || rows[0][0] != "0" {
			t.Fatalf("legacy side effect %s %v %v", table, rows, err)
		}
	}
}
func TestReviewActivationFailsClosed(t *testing.T) {
	db, err := sqlite.OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx := context.Background()
	if _, err = db.Exec(ctx, `CREATE TABLE event_outbox_owner_candidate (wrong TEXT)`); err != nil {
		t.Fatal(err)
	}
	if err = db.EnableImmutableRobotOwnershipCandidate(ctx); err == nil {
		t.Fatal("incompatible activation accepted")
	}
	if db.ImmutableRobotOwnershipEnabled() {
		t.Fatal("failed schema enabled mode")
	}
}
func TestReviewCommandScopeTenantMismatch(t *testing.T) {
	s := commandOwnerAPI(t, true)
	ctx := context.Background()
	token, ok, err := s.DB.GetAPIToken(ctx, sha256Hex("synthetic-a"))
	if err != nil || !ok {
		t.Fatal(err)
	}
	_, err = s.Pipeline.Submit(ctx, scheduler.SubmitRequest{OwnerScope: sqlite.AuthenticatedCommandAdmissionScope(token), Tenant: "different", Target: "synthetic-device", CommandType: 506, Payload: `{"type":506}`, RiskClass: "L0"})
	if err == nil {
		t.Fatal("mismatched request tenant admitted")
	}
	rows, err := s.DB.QueryDump(ctx, `SELECT COUNT(*) FROM commands`)
	if err != nil || rows[0][0] != "0" {
		t.Fatalf("command leaked %v %v", rows, err)
	}
}
func TestReviewQueuedDuplicateNoOwnerLeak(t *testing.T) {
	s := commandOwnerAPI(t, true)
	ctx := context.Background()
	status, env := ownerRequest(t, s, s.HandleOpenAPICommand, "POST", "synthetic-a", "", `{"type":506}`, "original")
	if status != 200 {
		t.Fatal(status, env)
	}
	id := env["data"].(map[string]any)["commandId"].(string)
	if _, err := s.DB.Exec(ctx, `UPDATE devices SET robot_id='synthetic-b' WHERE device_id='synthetic-device'`); err != nil {
		t.Fatal(err)
	}
	status, env = ownerRequest(t, s, s.HandleOpenAPICommand, "POST", "synthetic-b", "", `{"type":506}`, "new")
	raw, _ := json.Marshal(env)
	if status != 403 || strings.Contains(string(raw), id) {
		t.Fatalf("old owner disclosure %d %s", status, raw)
	}
}
func TestReviewCommandOutboxOriginalOwner(t *testing.T) {
	s := commandOwnerAPI(t, true)
	ctx := context.Background()
	status, env := ownerRequest(t, s, s.HandleOpenAPICommand, "POST", "synthetic-a", "", `{"type":506}`, "route")
	if status != 200 {
		t.Fatal(status, env)
	}
	id := env["data"].(map[string]any)["commandId"].(string)
	if err := s.ensureOpenAPISchema(ctx); err != nil {
		t.Fatal(err)
	}
	bindRobotCallback(t, s.DB, "synthetic-a", 1, "http://synthetic.invalid/a")
	bindRobotCallback(t, s.DB, "synthetic-b", 1, "http://synthetic.invalid/b")
	if _, err := s.DB.Exec(ctx, `UPDATE devices SET robot_id='synthetic-b' WHERE device_id='synthetic-device'`); err != nil {
		t.Fatal(err)
	}
	worker, err := NewOutboxWorker(s.DB, OutboxConfig{}, testLogger{t})
	if err != nil {
		t.Fatal(err)
	}
	url, err := worker.callbackURLFor(ctx, sqlite.OutboxItem{CommandID: id, Kind: "exec_result"})
	if err != nil || url != "http://synthetic.invalid/a" {
		t.Fatalf("route %q %v", url, err)
	}
	if err = s.DB.InsertCommand(ctx, nil, sqlite.Command{CommandID: "legacy-review", Target: "synthetic-device", CommandType: 506, Payload: `{"type":506}`, State: "queued", RiskClass: "L0", CreatedAt: time.Now()}); err != nil {
		t.Fatal(err)
	}
	if _, err = worker.callbackURLFor(ctx, sqlite.OutboxItem{CommandID: "legacy-review", Kind: "exec_result"}); err == nil {
		t.Fatal("legacy inherited route")
	}
}
func TestReviewPassiveValidationBoundary(t *testing.T) {
	for _, body := range []string{`[{"type":105,"friendName":123}]`, `[{"type":105,"eventType":999,"friendName":"synthetic"}]`, `[{"type":101,"receiveMessageList":[]}]`} {
		t.Run(body, func(t *testing.T) {
			s, db := newEventsServer(t)
			ctx := context.Background()
			if err := db.EnableImmutableRobotOwnershipCandidate(ctx); err != nil {
				t.Fatal(err)
			}
			registerOwnerRegressionIdentities(t, db, "review-device", time.Now(), "review-robot")
			_, _, err := s.HandleAdmittedEventCandidate(ctx, "review-device", "review-event", "review-digest", "", json.RawMessage(body))
			if err == nil {
				t.Fatal("invalid passive input accepted")
			}
			rows, e := db.QueryDump(ctx, `SELECT COUNT(*) FROM inbound_events`)
			if e != nil || rows[0][0] != "0" {
				t.Fatalf("invalid persistence %v %v", rows, e)
			}
		})
	}
}
