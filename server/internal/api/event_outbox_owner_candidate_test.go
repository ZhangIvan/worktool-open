package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestImmutableEventIntegrationCandidate(t *testing.T) {
	ctx := context.Background()
	s, db := newEventsServer(t)
	now := time.Unix(1000, 0)
	s.Now = func() time.Time { return now }
	if db.ImmutableRobotOwnershipEnabled() {
		t.Fatal("default must be off")
	}
	if err := db.InitEventOutboxOwnerCandidate(ctx); err != nil {
		t.Fatal(err)
	}
	if err := db.EnableImmutableRobotOwnershipCandidate(ctx); err != nil {
		t.Fatal(err)
	}
	registerOwnerRegressionIdentities(t, db, "synthetic-device", now, "robot-a", "robot-b", "robot-c")
	event := json.RawMessage(`[{"type":105,"friendName":"synthetic"}]`)
	admit := func(id, digest string) (bool, bool, error) {
		return s.HandleAdmittedEventCandidate(ctx, "synthetic-device", id, digest, "", event)
	}
	if d, c, e := admit("a", "digest-a"); d || c || e != nil {
		t.Fatalf("first %v %v %v", d, c, e)
	}
	if _, e := db.Exec(ctx, `UPDATE devices SET robot_id='robot-b' WHERE device_id='synthetic-device'`); e != nil {
		t.Fatal(e)
	}
	if d, c, e := admit("a", "digest-a"); !d || c || e != nil {
		t.Fatalf("duplicate %v %v %v", d, c, e)
	}
	if d, c, e := admit("a", "changed"); !d || !c || e != nil {
		t.Fatalf("conflict %v %v %v", d, c, e)
	}
	if _, _, e := admit("b", "digest-b"); e != nil {
		t.Fatal(e)
	}
	rows, e := db.DueOutbox(ctx, now, 10)
	if e != nil || len(rows) != 2 {
		t.Fatalf("outbox %#v %v", rows, e)
	}
	bindRobotCallback(t, db, "robot-a", 11, "http://localhost/a")
	bindRobotCallback(t, db, "robot-b", 11, "http://localhost/b")
	worker, e := NewOutboxWorker(db, OutboxConfig{}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	for i, want := range []string{"http://localhost/a", "http://localhost/b"} {
		got, e := worker.callbackURLFor(ctx, rows[i])
		if e != nil || got != want {
			t.Fatalf("route %s %v", got, e)
		}
	}
	if _, e := worker.callbackURLFor(ctx, sqlite.OutboxItem{ID: 999, Kind: outboxKindEventCallback, CommandID: "synthetic-device"}); e == nil {
		t.Fatal("legacy routing inherited")
	}
	if _, _, e := s.HandleAdmittedEventCandidate(ctx, "synthetic-device", "associated", "digest", "old-command", event); e == nil {
		t.Fatal("associated event accepted")
	}
	if _, _, e := s.HandleAdmittedEventCandidate(ctx, "synthetic-device", "d2", "digest", "", json.RawMessage(`[{"type":503}]`)); e == nil {
		t.Fatal("D2 silently changed")
	}
	for _, robot := range []string{"robot-a", "robot-b", "robot-c"} {
		r := httptest.NewRequest("GET", "/?page=1&size=1", nil)
		w := httptest.NewRecorder()
		s.handleImmutableEventHistory(w, r, robot)
		if w.Code != 200 {
			t.Fatal(w.Body.String())
		}
		var out map[string]any
		if e := json.Unmarshal(w.Body.Bytes(), &out); e != nil {
			t.Fatal(e)
		}
		body := w.Body.String()
		if robot == "robot-a" && (!strings.Contains(body, "digest-a") || strings.Contains(body, "digest-b")) {
			t.Fatal(body)
		}
		if robot == "robot-b" && (!strings.Contains(body, "digest-b") || strings.Contains(body, "digest-a")) {
			t.Fatal(body)
		}
		if robot == "robot-c" && strings.Contains(body, "digest-") {
			t.Fatal(body)
		}
	}
	// Actual public handler still applies its authorization guard before owner history.
	denied := httptest.NewRecorder()
	req := httptest.NewRequest("GET", "/history/messages", nil)
	req.SetPathValue("robotId", "robot-a")
	s.HandleOpenAPIHistoryMessages(denied, req)
	if denied.Code == 200 {
		t.Fatal("history auth bypass")
	}
	// Pagination count and rows use the same immutable-owner restriction.
	req = httptest.NewRequest("GET", "/?page=2&size=1", nil)
	page := httptest.NewRecorder()
	s.handleImmutableEventHistory(page, req, "robot-a")
	var envelope struct {
		Data struct {
			Page struct {
				Total int               `json:"total"`
				List  []json.RawMessage `json:"list"`
			} `json:"page"`
		} `json:"data"`
	}
	if e := json.Unmarshal(page.Body.Bytes(), &envelope); e != nil {
		t.Fatal(e)
	}
	if envelope.Data.Page.Total != 1 || len(envelope.Data.Page.List) != 0 {
		t.Fatal(page.Body.String())
	}
	// Failure of exact provenance insertion rolls back event, owner and outbox.
	if _, e := db.Exec(ctx, `CREATE TRIGGER fail_event_source BEFORE INSERT ON event_outbox_owner_candidate BEGIN SELECT RAISE(ABORT,'synthetic failure'); END`); e != nil {
		t.Fatal(e)
	}
	if _, _, e := admit("rollback", "digest-r"); e == nil {
		t.Fatal("injected failure ignored")
	}
	dump, e := db.QueryDump(ctx, `SELECT COUNT(*) FROM inbound_events WHERE event_id='rollback'`)
	if e != nil || dump[0][0] != "0" {
		t.Fatalf("not rolled back %v %v", dump, e)
	}
	if e := db.InitEventOutboxOwnerCandidate(ctx); e == nil {
		t.Fatal("incompatible trigger accepted")
	}
}
func TestImmutableEventDisabledLegacyCandidate(t *testing.T) {
	s, db := newEventsServer(t)
	if db.ImmutableRobotOwnershipEnabled() {
		t.Fatal("default on")
	}
	ok, e := s.HandleDeviceEvent(context.Background(), "v1:synthetic", json.RawMessage(`{"type":105,"friendName":"synthetic"}`))
	if !ok || e != nil {
		t.Fatalf("legacy changed %v %v", ok, e)
	}
}

// No network or gateway/session execution: exercise real API validation and SQLite.
func TestImmutableEventStrictValidationCandidate(t *testing.T) {
	for _, enabled := range []bool{true, false} {
		name := "callbacks_off"
		if enabled {
			name = "callbacks_on"
		}
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			s, db := newEventsServer(t)
			if err := db.EnableImmutableRobotOwnershipCandidate(ctx); err != nil {
				t.Fatal(err)
			}
			registerOwnerRegressionIdentities(t, db, "synthetic-validation", time.Unix(1000, 0), "robot-a")
			setEventSwitches(t, db, enabled, false)
			bad := []string{
				`[{"type":105,"friendName":123}]`,
				`[{"type":105,"eventType":999,"friendName":"synthetic"}]`,
				`[{"type":101,"receiveMessageList":[]}]`,
				`[{"type":105}]`,
				`[{"type":102,"groupName":"synthetic","roomType":5}]`,
				`[]`,
				`[{"type":105,"friendName":"valid"},{"type":105,"friendName":123}]`,
			}
			for _, payload := range bad {
				d, c, err := s.HandleAdmittedEventCandidate(ctx, "synthetic-validation", "invalid", "digest", "", json.RawMessage(payload))
				if err == nil || d || c {
					t.Fatalf("accepted invalid %s: %v %v %v", payload, d, c, err)
				}
				for _, table := range []string{"inbound_events", "inbound_event_robot_owner_candidate", "outbox", "event_outbox_owner_candidate"} {
					rows, e := db.QueryDump(ctx, `SELECT COUNT(*) FROM `+table)
					if e != nil || len(rows) != 1 || rows[0][0] != "0" {
						t.Fatalf("invalid input left state %s: %v %v", table, rows, e)
					}
				}
			}
			_, _, err := s.HandleAdmittedEventCandidate(ctx, "synthetic-validation", "valid", "digest", "", json.RawMessage(`[{"type":105,"friendName":"synthetic"}]`))
			if err != nil {
				t.Fatal(err)
			}
			owner, known, err := db.EventRobotOwnerCandidate(ctx, "synthetic-validation", "valid")
			if err != nil || !known || owner != "robot-a" {
				t.Fatalf("valid event not persisted: %q %v %v", owner, known, err)
			}
			rows, err := db.QueryDump(ctx, `SELECT COUNT(*) FROM outbox`)
			want := "0"
			if enabled {
				want = "1"
			}
			if err != nil || rows[0][0] != want {
				t.Fatalf("callback switch: %v %v", rows, err)
			}
		})
	}
}
