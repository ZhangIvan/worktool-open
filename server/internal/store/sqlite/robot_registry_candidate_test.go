package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"path/filepath"
	"testing"
	"time"
)

var registryNow = time.Unix(1000, 0)

func registryFixture(t *testing.T) (*DB, string) {
	t.Helper()
	db, e := Open(filepath.Join(t.TempDir(), "registry.db"))
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { db.Close() })
	ctx := context.Background()
	if e = db.InsertAPIToken(ctx, "admin-hash", ReservedAdminScopeRobotID, "default", registryNow); e != nil {
		t.Fatal(e)
	}
	if e = db.EnableImmutableRobotOwnershipCandidate(ctx); e != nil {
		t.Fatal(e)
	}
	for _, r := range []string{"robot-a", "robot-b"} {
		if e = db.RegisterRobotCandidate(ctx, "admin-hash", r, registryNow); e != nil {
			t.Fatal(e)
		}
	}
	for _, d := range []string{"device-a", "device-b"} {
		if e = db.UpsertDevice(ctx, Device{DeviceID: d, Status: "active", PairedAt: registryNow}); e != nil {
			t.Fatal(e)
		}
	}
	if _, e = db.ChangeRobotBindingCandidate(ctx, "admin-hash", "robot-a", "device-a", false, registryNow); e != nil {
		t.Fatal(e)
	}
	return db, "admin-hash"
}
func regExec(t *testing.T, db *DB, q string, args ...any) {
	t.Helper()
	if _, e := db.Exec(context.Background(), q, args...); e != nil {
		t.Fatal(e)
	}
}
func TestRobotRegistryExplicitIdentity(t *testing.T) {
	db, admin := registryFixture(t)
	ctx := context.Background()
	if e := db.InsertAPIToken(ctx, "bad", "unregistered", "tenant", registryNow); !errors.Is(e, ErrRobotNotRegistered) {
		t.Fatal(e)
	}
	if e := db.InsertAPIToken(ctx, "a", "robot-a", "tenant-one", registryNow); e != nil {
		t.Fatal(e)
	}
	if e := db.InsertAPIToken(ctx, "b", "robot-a", "tenant-two", registryNow); e != nil {
		t.Fatal("registry must not invent tenant policy", e)
	}
	for _, id := range []string{"admin", "approver", "../bad", " ", "a/b"} {
		if e := db.RegisterRobotCandidate(ctx, admin, id, registryNow); !errors.Is(e, ErrRobotRegistryInput) {
			t.Fatal(id, e)
		}
	}
	if e := db.RegisterRobotCandidate(ctx, admin, "robot-a", registryNow); !errors.Is(e, ErrRobotAlreadyRegistered) {
		t.Fatal(e)
	}
	regExec(t, db, `INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms) VALUES('legacy','legacy','default','active',1)`)
	if e := db.RegisterRobotCandidate(ctx, admin, "legacy", registryNow); !errors.Is(e, ErrRobotBindingConflict) {
		t.Fatal(e)
	}
	if e := db.RegisterRobotCandidate(ctx, "revoked", "robot-c", registryNow); !errors.Is(e, ErrAdminMutationUnauthorized) {
		t.Fatal(e)
	}
	items, e := db.ListRegisteredRobotsCandidate(ctx, admin)
	if e != nil || len(items) != 2 || items[0].DeviceID != "device-a" {
		t.Fatal(items, e)
	}
}
func TestRobotRegistryBindingStates(t *testing.T) {
	for _, state := range []string{"created", "queued", "dispatched", "acked", "running", "execution_unknown", "UNKNOWN", "future-state"} {
		t.Run(state, func(t *testing.T) {
			db, admin := registryFixture(t)
			regExec(t, db, `INSERT INTO commands(command_id,target,command_type,payload,state,created_at,terminal_state,terminal_at) VALUES('cmd','device-a',506,'{}',?,1,?,2)`, state, state)
			if changed, e := db.ChangeRobotBindingCandidate(context.Background(), admin, "robot-a", "", true, registryNow); changed || !errors.Is(e, ErrRobotBindingBlocked) {
				t.Fatal(changed, e)
			}
		})
	}
}
func TestRobotRegistryCallbackStates(t *testing.T) {
	for _, status := range []string{"pending", "inflight", "in_flight", "future"} {
		t.Run(status, func(t *testing.T) {
			db, admin := registryFixture(t)
			regExec(t, db, `INSERT INTO outbox(command_id,kind,payload,status,created_at,updated_at) VALUES('device-a','event_callback','{}',?,1,1)`, status)
			if _, e := db.ChangeRobotBindingCandidate(context.Background(), admin, "robot-a", "", true, registryNow); !errors.Is(e, ErrRobotBindingBlocked) {
				t.Fatal(e)
			}
		})
	}
}

func TestRobotRegistrySafeRebindKeepsHistory(t *testing.T) {
	db, admin := registryFixture(t)
	ctx := context.Background()
	regExec(t, db, `INSERT INTO commands(command_id,target,command_type,payload,state,created_at,terminal_state,terminal_at) VALUES('cmd','device-a',506,'{}','succeeded',1,'succeeded',2)`)
	regExec(t, db, `INSERT INTO command_robot_owner_candidate VALUES('cmd','robot-a','tenant-original','device-a')`)
	regExec(t, db, `INSERT INTO outbox(command_id,kind,payload,status,created_at,updated_at) VALUES('cmd','exec_result','{}','delivered',1,1)`)
	if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-b", "device-a", false, registryNow); !errors.Is(e, ErrRobotBindingConflict) {
		t.Fatal(e)
	}
	if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); e != nil {
		t.Fatal(e)
	}
	if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-b", "device-a", false, registryNow); e != nil {
		t.Fatal(e)
	}
	robot, known, e := db.CommandRobotOwnerCandidate(ctx, "cmd")
	if e != nil || !known || robot != "robot-a" {
		t.Fatal(robot, e)
	}
	if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "device-b", false, registryNow); e != nil {
		t.Fatal(e)
	}
}
func TestRobotRegistryUnbindBypassBlocked(t *testing.T) {
	db, admin := registryFixture(t)
	ctx := context.Background()
	if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); e != nil {
		t.Fatal(e)
	}
	regExec(t, db, `INSERT INTO commands(command_id,target,command_type,payload,state,created_at) VALUES('legacy','device-a',506,'{}','execution_unknown',1)`)
	if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-b", "device-a", false, registryNow); !errors.Is(e, ErrRobotBindingBlocked) {
		t.Fatal(e)
	}
}
func TestRobotRegistryAuditRollbackAndDrift(t *testing.T) {
	db, admin := registryFixture(t)
	ctx := context.Background()
	regExec(t, db, `CREATE TRIGGER reject_registry_audit BEFORE INSERT ON audit_log WHEN NEW.kind='admin_robot_unbound' BEGIN SELECT RAISE(ABORT,'synthetic'); END`)
	if changed, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); e == nil || changed {
		t.Fatal(changed, e)
	}
	d, _, _ := db.GetDevice(ctx, "device-a")
	if d.RobotID != "robot-a" {
		t.Fatal(d.RobotID)
	}
	regExec(t, db, `CREATE TRIGGER drift_registry AFTER INSERT ON robot_registry_candidate BEGIN SELECT 1; END`)
	if _, e := db.ListRegisteredRobotsCandidate(ctx, admin); e == nil {
		t.Fatal("schema drift accepted")
	}
}
func TestRobotRegistryDefaultOff(t *testing.T) {
	db, e := OpenMem()
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	ctx := context.Background()
	if db.ImmutableRobotOwnershipEnabled() {
		t.Fatal("default on")
	}
	if e = db.RegisterRobotCandidate(ctx, "admin", "robot", registryNow); !errors.Is(e, ErrRobotRegistryDisabled) {
		t.Fatal(e)
	}
	if e = db.InsertAPIToken(ctx, "legacy", "legacy", "tenant", registryNow); e != nil {
		t.Fatal(e)
	}
	rows, e := db.QueryDump(ctx, `SELECT COUNT(*) FROM sqlite_schema WHERE name='robot_registry_candidate'`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal(rows, e)
	}
}
func TestRobotRegistryAdmissionAndEventGuards(t *testing.T) {
	db, admin := registryFixture(t)
	ctx := context.Background()
	if e := db.InsertAPIToken(ctx, "business", "robot-a", "tenant", registryNow); e != nil {
		t.Fatal(e)
	}
	scope := AuthenticatedCommandAdmissionScope(APIToken{TokenHash: "business", RobotID: "robot-a", Tenant: "tenant"})
	cmd := Command{CommandID: "cmd", Target: "device-a", CommandType: 506, Payload: "{}", State: "created", CreatedAt: registryNow}
	if e := db.withTx(ctx, func(tx *sql.Tx) error { return db.InsertCommandWithRobotOwnerCandidate(ctx, tx, cmd, scope) }); e != nil {
		t.Fatal(e)
	}
	if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); !errors.Is(e, ErrRobotBindingBlocked) {
		t.Fatal(e)
	}
	if _, _, e := db.AdmitEventCallbacksCandidate(ctx, "device-a", "event", "digest", registryNow, []EventCallbackCandidate{{Kind: "event_callback", Payload: json.RawMessage(`{}`)}}); e != nil {
		t.Fatal(e)
	}
	regExec(t, db, `UPDATE devices SET robot_id='unregistered' WHERE device_id='device-b'`)
	if _, _, e := db.AdmitEventCallbacksCandidate(ctx, "device-b", "event", "digest", registryNow, nil); !errors.Is(e, ErrRobotNotRegistered) {
		t.Fatal(e)
	}
}
func TestRobotRegistryWriterFence(t *testing.T) {
	db, admin := registryFixture(t)
	ctx := context.Background()
	var path string
	rows, e := db.QueryDump(ctx, `PRAGMA database_list`)
	if e != nil {
		t.Fatal(e)
	}
	path = rows[0][2]
	other, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	defer other.Close()
	if e = other.EnableImmutableRobotOwnershipCandidate(ctx); e != nil {
		t.Fatal(e)
	}
	regExec(t, db, `PRAGMA busy_timeout=0`)
	if e = other.InsertAPIToken(ctx, "business", "robot-a", "tenant", registryNow); e != nil {
		t.Fatal(e)
	}
	tx, e := other.Tx(ctx)
	if e != nil {
		t.Fatal(e)
	}
	defer tx.Rollback()
	scope := AuthenticatedCommandAdmissionScope(APIToken{TokenHash: "business", RobotID: "robot-a", Tenant: "tenant"})
	cmd := Command{CommandID: "cmd", Target: "device-a", CommandType: 506, Payload: "{}", State: "created", CreatedAt: registryNow}
	if e = other.InsertCommandWithRobotOwnerCandidate(ctx, tx, cmd, scope); e != nil {
		t.Fatal(e)
	}
	if changed, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); e == nil || changed {
		t.Fatal("binding crossed writer", e)
	}
	if e = tx.Commit(); e != nil {
		t.Fatal(e)
	}
	if _, e = db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); !errors.Is(e, ErrRobotBindingBlocked) {
		t.Fatal(e)
	}
}

func TestRobotRegistryKnownTerminalAndUnrelatedCallback(t *testing.T) {
	for _, state := range []string{"succeeded", "failed", "cancelled"} {
		t.Run(state, func(t *testing.T) {
			db, admin := registryFixture(t)
			ctx := context.Background()
			regExec(t, db, `INSERT INTO commands(command_id,target,command_type,payload,state,created_at,terminal_state,terminal_at) VALUES('cmd','device-a',203,'{}',?,1,?,2)`, state, state)
			regExec(t, db, `INSERT INTO command_robot_owner_candidate VALUES('cmd','robot-a','tenant','device-a')`)
			for _, status := range []string{"delivered", "dead", "skipped"} {
				regExec(t, db, `INSERT INTO outbox(command_id,kind,payload,status,created_at,updated_at) VALUES('cmd','exec_result','{}',?,1,1)`, status)
			}
			regExec(t, db, `INSERT INTO commands(command_id,target,command_type,payload,state,created_at) VALUES('other','device-b',506,'{}','queued',1)`)
			regExec(t, db, `INSERT INTO outbox(command_id,kind,payload,status,created_at,updated_at) VALUES('other','exec_result','{}','pending',1,1)`)
			if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); e != nil {
				t.Fatal(e)
			}
		})
	}
}

func TestRobotRegistryDeviceWriterGuard(t *testing.T) {
	db, admin := registryFixture(t)
	ctx := context.Background()
	if e := db.UpsertDevice(ctx, Device{DeviceID: "new-device", RobotID: "robot-b", Ed25519PublicKey: "key", PairedAt: registryNow}); !errors.Is(e, ErrRobotBindingConflict) {
		t.Fatal(e)
	}
	d, _, e := db.GetDevice(ctx, "device-a")
	if e != nil {
		t.Fatal(e)
	}
	stale := d
	if e = db.UpsertDevice(ctx, d); e != nil {
		t.Fatal("same binding must remain compatible", e)
	}
	d.RobotID = ""
	if e = db.UpsertDevice(ctx, d); e != nil {
		t.Fatal(e)
	}
	current, _, e := db.GetDevice(ctx, "device-a")
	if e != nil || current.RobotID != "robot-a" {
		t.Fatal(current, e)
	}
	d.RobotID = "robot-b"
	if e = db.UpsertDevice(ctx, d); !errors.Is(e, ErrRobotBindingConflict) {
		t.Fatal(e)
	}
	if _, e = db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); e != nil {
		t.Fatal(e)
	}
	if e = db.UpsertDevice(ctx, stale); !errors.Is(e, ErrRobotBindingConflict) {
		t.Fatal("stale snapshot restored binding", e)
	}
	if _, e = db.ChangeRobotBindingCandidate(ctx, admin, "robot-b", "device-a", false, registryNow); e != nil {
		t.Fatal(e)
	}
	if e = db.UpsertDevice(ctx, stale); !errors.Is(e, ErrRobotBindingConflict) {
		t.Fatal("stale snapshot replaced binding", e)
	}
	stale.Ed25519PublicKey = "changed-key"
	stale.RobotID = "robot-a"
	if e = db.UpsertDevice(ctx, stale); e != nil {
		t.Fatal("original key-change clear must remain", e)
	}
	current, _, e = db.GetDevice(ctx, "device-a")
	if e != nil || current.RobotID != "" || current.Ed25519PublicKey != "changed-key" {
		t.Fatal(current, e)
	}
}
func TestRobotRegistryDeviceWriterDefaultOff(t *testing.T) {
	db, e := OpenMem()
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	ctx := context.Background()
	d := Device{DeviceID: "device", RobotID: "robot-a", Ed25519PublicKey: "key", PairedAt: registryNow}
	if e = db.UpsertDevice(ctx, d); e != nil {
		t.Fatal(e)
	}
	d.RobotID = "robot-b"
	if e = db.UpsertDevice(ctx, d); e != nil {
		t.Fatal(e)
	}
	current, _, e := db.GetDevice(ctx, "device")
	if e != nil || current.RobotID != "robot-b" {
		t.Fatal(current, e)
	}
	d.Ed25519PublicKey = "new-key"
	if e = db.UpsertDevice(ctx, d); e != nil {
		t.Fatal(e)
	}
	current, _, e = db.GetDevice(ctx, "device")
	if e != nil || current.RobotID != "" {
		t.Fatal(current, e)
	}
}
func TestRobotRegistryDeviceWriterFence(t *testing.T) {
	db, admin := registryFixture(t)
	ctx := context.Background()
	rows, e := db.QueryDump(ctx, `PRAGMA database_list`)
	if e != nil {
		t.Fatal(e)
	}
	other, e := Open(rows[0][2])
	if e != nil {
		t.Fatal(e)
	}
	defer other.Close()
	if e = other.EnableImmutableRobotOwnershipCandidate(ctx); e != nil {
		t.Fatal(e)
	}
	regExec(t, db, `PRAGMA busy_timeout=0`)
	d, _, e := other.GetDevice(ctx, "device-a")
	if e != nil {
		t.Fatal(e)
	}
	tx, e := other.Tx(ctx)
	if e != nil {
		t.Fatal(e)
	}
	defer tx.Rollback()
	if e = other.upsertDevice(ctx, tx, d); e != nil {
		t.Fatal(e)
	}
	if changed, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); e == nil || changed {
		t.Fatal("binding crossed Upsert writer", e)
	}
	if e = tx.Commit(); e != nil {
		t.Fatal(e)
	}
	if _, e = db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); e != nil {
		t.Fatal(e)
	}
	if e = other.UpsertDevice(ctx, d); !errors.Is(e, ErrRobotBindingConflict) {
		t.Fatal("stale snapshot restored binding", e)
	}
}

// Successful local execution and unknown recipient delivery are distinct.
func TestRobotRegistryTerminalRecipientUnknownNotExecutionUnknown(t *testing.T) {
	db, admin := registryFixture(t)
	ctx := context.Background()
	regExec(t, db, `INSERT INTO commands(command_id,target,command_type,payload,state,created_at,terminal_state,terminal_at) VALUES('cmd','device-a',203,'{}','succeeded',1,'succeeded',2)`)
	regExec(t, db, `INSERT INTO command_robot_owner_candidate VALUES('cmd','robot-a','tenant','device-a')`)
	if e := db.EnqueueOutbox(ctx, nil, "exec_result", "cmd", map[string]any{"type": "exec_result", "commandId": "cmd", "commandType": 203, "errorCode": 0, "finalState": "succeeded", "dryRun": false, "executionEvidence": "LOCAL_SENT", "recipientDelivery": "UNKNOWN"}, registryNow); e != nil {
		t.Fatal(e)
	}
	// Callback work, not recipient-delivery knowledge, still blocks this operation.
	if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); !errors.Is(e, ErrRobotBindingBlocked) {
		t.Fatal(e)
	}
	regExec(t, db, `UPDATE outbox SET status='delivered'`)
	if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); e != nil {
		t.Fatal(e)
	}
	if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-b", "device-a", false, registryNow); e != nil {
		t.Fatal(e)
	}
	robot, known, e := db.CommandRobotOwnerCandidate(ctx, "cmd")
	if e != nil || !known || robot != "robot-a" {
		t.Fatal(robot, e)
	}
	rows, e := db.QueryDump(ctx, `SELECT COUNT(*) FROM sqlite_schema WHERE name='robot_binding_unknown_candidate'`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal("must not create recipient-unknown marker", rows, e)
	}
}
func TestRobotRegistryCallbackStateIndependentOfPayload(t *testing.T) {
	for _, payload := range []string{`null`, `[]`, `bad-json`, `{"recipientDelivery":"UNKNOWN"}`, `{"executionEvidence":123}`, `{"rawMsg":"UNKNOWN","nested":{"recipientDelivery":"UNKNOWN"}}`} {
		t.Run(payload, func(t *testing.T) {
			db, admin := registryFixture(t)
			ctx := context.Background()
			regExec(t, db, `INSERT INTO outbox(command_id,kind,payload,status,created_at,updated_at) VALUES('device-a','event_callback',?,'delivered',1,1)`, payload)
			if _, e := db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); e != nil {
				t.Fatal("terminal callback payload is not execution state", e)
			}
		})
	}
}
func TestRobotRegistryExecutionUnknownSurvivesOutboxRetention(t *testing.T) {
	db, admin := registryFixture(t)
	ctx := context.Background()
	regExec(t, db, `INSERT INTO commands(command_id,target,command_type,payload,state,created_at) VALUES('cmd','device-a',203,'{}','execution_unknown',1)`)
	regExec(t, db, `INSERT INTO command_robot_owner_candidate VALUES('cmd','robot-a','tenant','device-a')`)
	regExec(t, db, `INSERT INTO outbox(command_id,kind,payload,status,created_at,updated_at) VALUES('cmd','exec_result','{}','delivered',1,1)`)
	if _, _, _, e := db.CleanupOutboxRetention(ctx, registryNow, time.Second, time.Second); e != nil {
		t.Fatal(e)
	}
	rows, e := db.QueryDump(ctx, `SELECT COUNT(*) FROM outbox`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal(rows, e)
	}
	if _, e = db.ChangeRobotBindingCandidate(ctx, admin, "robot-a", "", true, registryNow); !errors.Is(e, ErrRobotBindingBlocked) {
		t.Fatal(e)
	}
	c, ok, e := db.GetCommand(ctx, "cmd")
	if e != nil || !ok || c.State != "execution_unknown" {
		t.Fatal(c, e)
	}
}
