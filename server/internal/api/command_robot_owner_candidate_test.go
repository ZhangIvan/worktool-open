package api

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
)

// Direct handlers + real scheduler/SQLite; no pairing, session, network, proof,
// callback delivery, signer, device, or production configuration is exercised.
func commandOwnerAPI(t *testing.T, enabled bool) *Server {
	t.Helper()
	db, err := sqlite.OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	if enabled {
		if err = db.EnableImmutableRobotOwnershipCandidate(context.Background()); err != nil {
			t.Fatal(err)
		}
	}
	m := statemachine.Default()
	svc := scheduler.New(db, m)
	s := NewServer(db, nil, svc, m, nil)
	if enabled {
		registerOwnerRegressionIdentities(t, db, "synthetic-device", time.Unix(100, 0), "synthetic-a", "synthetic-b")
	} else if err = db.UpsertDevice(context.Background(), sqlite.Device{DeviceID: "synthetic-device", RobotID: "synthetic-a", PairedAt: time.Unix(100, 0)}); err != nil {
		t.Fatal(err)
	}
	for _, robot := range []string{"synthetic-a", "synthetic-b"} {
		if err = db.InsertAPIToken(context.Background(), sha256Hex(robot), robot, "synthetic-tenant", time.UnixMilli(0)); err != nil {
			t.Fatal(err)
		}
	}
	return s
}
func ownerRequest(t *testing.T, s *Server, h http.HandlerFunc, method, robot, id, body, key string) (int, map[string]any) {
	t.Helper()
	r := httptest.NewRequest(method, "http://synthetic.invalid/", strings.NewReader(body))
	r.SetPathValue("robotId", robot)
	r.SetPathValue("commandId", id)
	r.Header.Set("Authorization", "Bearer "+robot)
	r.Header.Set("Idempotency-Key", key)
	w := httptest.NewRecorder()
	h(w, r)
	var env map[string]any
	if err := json.Unmarshal(w.Body.Bytes(), &env); err != nil {
		t.Fatalf("response %s: %v", w.Body.String(), err)
	}
	return w.Code, env
}

func TestImmutableCommandAPIAdmissionAndHistoryCandidate(t *testing.T) {
	s := commandOwnerAPI(t, true)
	ctx := context.Background()
	status, env := ownerRequest(t, s, s.HandleOpenAPICommand, "POST", "synthetic-a", "", `{"type":506,"OwnerScope":{"robotID":"synthetic-b"},"robotId":"synthetic-b"}`, "key-a")
	if status != 200 {
		t.Fatalf("submit %d %v", status, env)
	}
	id := env["data"].(map[string]any)["commandId"].(string)
	if owner, known, err := s.DB.CommandRobotOwnerCandidate(ctx, id); err != nil || !known || owner != "synthetic-a" {
		t.Fatalf("payload changed owner %s %v %v", owner, known, err)
	}
	// Add result data without running any result/session/crypto chain.
	if _, err := s.DB.Exec(ctx, `UPDATE commands SET state='succeeded',terminal_state='succeeded' WHERE command_id=?`, id); err != nil {
		t.Fatal(err)
	}
	if err := s.DB.EnqueueOutbox(ctx, nil, "exec_result", id, json.RawMessage(`{"errorCode":0,"successList":["synthetic-corp"]}`), time.Now()); err != nil {
		t.Fatal(err)
	}
	if _, err := s.DB.Exec(ctx, `UPDATE devices SET robot_id='synthetic-b' WHERE device_id='synthetic-device'`); err != nil {
		t.Fatal(err)
	}
	for _, robot := range []string{"synthetic-a", "synthetic-b"} {
		want := 200
		if robot == "synthetic-b" {
			want = 404
		}
		status, env = ownerRequest(t, s, s.HandleOpenAPIResult, "GET", robot, id, "", "")
		if status != want {
			t.Fatalf("%s result %d %v", robot, status, env)
		}
		for _, handler := range []http.HandlerFunc{s.HandleOpenAPIHistoryCommands, s.HandleOpenAPIHistoryResults, s.HandleOpenAPIHistoryCallbacks} {
			status, env = ownerRequest(t, s, handler, "GET", robot, "", "", "")
			if status != 200 {
				t.Fatalf("history %d %v", status, env)
			}
			total := env["data"].(map[string]any)["total"].(float64)
			expected := float64(1)
			if robot == "synthetic-b" {
				expected = 0
			}
			if total != expected {
				t.Fatalf("%s history %v", robot, env)
			}
		}
		status, env = ownerRequest(t, s, s.HandleOpenAPIRobotCorps, "GET", robot, "", "", "")
		if status != 200 || env["data"].(map[string]any)["snapshot"] != (robot == "synthetic-a") {
			t.Fatalf("snapshot %s %d %v", robot, status, env)
		}
	}
	// Recorded ownership allows the old owner's idempotent read after rebinding.
	status, env = ownerRequest(t, s, s.HandleOpenAPICommand, "POST", "synthetic-a", "", `{"type":506,"OwnerScope":{"robotID":"synthetic-b"},"robotId":"synthetic-b"}`, "key-a")
	if status != 200 || env["data"].(map[string]any)["commandId"] != id {
		t.Fatalf("replay %d %v", status, env)
	}
	// Legacy history never inherits from the new device binding.
	if err := s.DB.InsertCommand(ctx, nil, sqlite.Command{CommandID: "synthetic-legacy", Target: "synthetic-device", CommandType: 506, Payload: `{"type":506}`, State: "queued", RiskClass: "L0", CreatedAt: time.Now()}); err != nil {
		t.Fatal(err)
	}
	status, env = ownerRequest(t, s, s.HandleOpenAPIResult, "GET", "synthetic-b", "synthetic-legacy", "", "")
	if status != 404 {
		t.Fatalf("legacy inherited %d %v", status, env)
	}
	// Tenant is an exact captured constraint, not a wildcard or registry.
	if _, err := s.DB.Exec(ctx, `UPDATE api_tokens SET tenant='different' WHERE robot_id='synthetic-a'`); err != nil {
		t.Fatal(err)
	}
	status, env = ownerRequest(t, s, s.HandleOpenAPIResult, "GET", "synthetic-a", id, "", "")
	if status != 404 {
		t.Fatalf("tenant inherited %d %v", status, env)
	}
}

func TestImmutableCommandDefaultOffAndUnsupportedCandidate(t *testing.T) {
	for _, enabled := range []bool{false, true} {
		t.Run(map[bool]string{false: "default-off", true: "opt-in"}[enabled], func(t *testing.T) {
			s := commandOwnerAPI(t, enabled)
			ctx := context.Background()
			// Internal/cron/compat submissions have no verified owner in this candidate.
			res, err := s.Pipeline.Submit(ctx, scheduler.SubmitRequest{Target: "synthetic-device", CommandType: 506, Payload: `{"type":506}`, RiskClass: "L0"})
			if enabled {
				if err == nil {
					t.Fatal("unproven admission accepted")
				}
			} else if err != nil || res.CommandID == "" {
				t.Fatalf("default changed %v", err)
			}
			// An active token alone never establishes a device/robot entity.
			if _, err = s.DB.Exec(ctx, `UPDATE devices SET robot_id=NULL`); err != nil {
				t.Fatal(err)
			}
			status, env := ownerRequest(t, s, s.HandleOpenAPICommand, "POST", "synthetic-a", "", `{"type":506}`, "unbound")
			if enabled && status != 403 {
				t.Fatalf("unbound %d %v", status, env)
			}
			if !enabled && status != 200 {
				t.Fatalf("legacy v1 fallback changed %d %v", status, env)
			}
		})
	}
}

// Explicit synthetic identity setup for the opt-in regression fixtures. Uses
// current registration/binding store paths, not registry SQL or credential inference.
// Later raw SQL rebinding in these tests is deliberate adversarial history
// mutation, not a claim that busy Admin rebinding is permitted.
func registerOwnerRegressionIdentities(t *testing.T, db *sqlite.DB, deviceID string, at time.Time, robots ...string) {
	t.Helper()
	ctx := context.Background()
	adminHash := "synthetic-owner-regression-admin"
	if err := db.InsertAPIToken(ctx, adminHash, sqlite.ReservedAdminScopeRobotID, "default", at); err != nil {
		t.Fatal(err)
	}
	for _, robot := range robots {
		if err := db.RegisterRobotCandidate(ctx, adminHash, robot, at); err != nil {
			t.Fatal(err)
		}
	}
	if err := db.UpsertDevice(ctx, sqlite.Device{DeviceID: deviceID, Status: "active", PairedAt: at}); err != nil {
		t.Fatal(err)
	}
	if _, err := db.ChangeRobotBindingCandidate(ctx, adminHash, robots[0], deviceID, false, at); err != nil {
		t.Fatal(err)
	}
}
