package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"testing"
	"time"
)

func commandOwnerFixture(t *testing.T) (*DB, *CommandAdmissionScope, Command) {
	t.Helper()
	db, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	ctx := context.Background()
	if db.ImmutableRobotOwnershipEnabled() {
		t.Fatal("must default off")
	}
	if err = db.EnableImmutableRobotOwnershipCandidate(ctx); err != nil {
		t.Fatal(err)
	}
	// Current opt-in fixture uses explicit Admin registration and guarded binding.
	// Later raw SQL mutations remain deliberate adversarial provenance tests.
	adminHash := "synthetic-owner-regression-admin"
	at := time.Unix(100, 0)
	if err = db.InsertAPIToken(ctx, adminHash, ReservedAdminScopeRobotID, "default", at); err != nil {
		t.Fatal(err)
	}
	for _, robot := range []string{"synthetic-a", "synthetic-b"} {
		if err = db.RegisterRobotCandidate(ctx, adminHash, robot, at); err != nil {
			t.Fatal(err)
		}
	}
	if err = db.UpsertDevice(ctx, Device{DeviceID: "synthetic-device", Status: "active", PairedAt: at}); err != nil {
		t.Fatal(err)
	}
	if _, err = db.ChangeRobotBindingCandidate(ctx, adminHash, "synthetic-a", "synthetic-device", false, at); err != nil {
		t.Fatal(err)
	}
	token := APIToken{TokenHash: "synthetic-token-hash", RobotID: "synthetic-a", Tenant: "", Status: "active"}
	if err = db.InsertAPIToken(ctx, token.TokenHash, token.RobotID, token.Tenant, time.UnixMilli(0)); err != nil {
		t.Fatal(err)
	}
	return db, AuthenticatedCommandAdmissionScope(token), Command{CommandID: "synthetic-command", Target: "synthetic-device", CommandType: 506, Payload: `{"type":506}`, State: "created", RiskClass: "L0", CreatedAt: time.Unix(100, 0)}
}

func TestCommandRobotOwnerCandidateAtomicAndImmutable(t *testing.T) {
	db, scope, cmd := commandOwnerFixture(t)
	ctx := context.Background()
	if err := db.withTx(ctx, func(tx *sql.Tx) error { return db.InsertCommandWithRobotOwnerCandidate(ctx, tx, cmd, scope) }); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `UPDATE devices SET robot_id='synthetic-b' WHERE device_id=?`, cmd.Target); err != nil {
		t.Fatal(err)
	}
	owner, known, err := db.CommandRobotOwnerCandidate(ctx, cmd.CommandID)
	if err != nil || !known || owner != "synthetic-a" {
		t.Fatalf("owner %s %v %v", owner, known, err)
	}
	if err = db.ValidateCommandReplayOwner(ctx, nil, cmd.CommandID, scope); err != nil {
		t.Fatal(err)
	}
	// Duplicate ID may not overwrite owner even when caller has a newly valid binding.
	if _, err = db.Exec(ctx, `UPDATE api_tokens SET robot_id='synthetic-b'`); err != nil {
		t.Fatal(err)
	}
	other := AuthenticatedCommandAdmissionScope(APIToken{TokenHash: "synthetic-token-hash", RobotID: "synthetic-b", Tenant: ""})
	if err = db.withTx(ctx, func(tx *sql.Tx) error { return db.InsertCommandWithRobotOwnerCandidate(ctx, tx, cmd, other) }); err == nil {
		t.Fatal("duplicate accepted")
	}
	if err = db.ValidateCommandReplayOwner(ctx, nil, cmd.CommandID, other); !errors.Is(err, ErrCommandRobotOwnerCandidate) {
		t.Fatalf("cross-owner replay %v", err)
	}
	owner, known, err = db.CommandRobotOwnerCandidate(ctx, cmd.CommandID)
	if err != nil || !known || owner != "synthetic-a" {
		t.Fatal("owner mutated")
	}
}

func TestCommandRobotOwnerCandidateRollbackAndFailClosed(t *testing.T) {
	for _, failure := range []string{"binding", "revoked", "nil-scope", "nil-tx", "owner-write", "legacy", "tenant", "v1"} {
		t.Run(failure, func(t *testing.T) {
			db, scope, cmd := commandOwnerFixture(t)
			ctx := context.Background()
			switch failure {
			case "binding":
				db.Exec(ctx, `UPDATE devices SET robot_id='synthetic-b'`)
			case "revoked":
				db.Exec(ctx, `UPDATE api_tokens SET status='revoked'`)
			case "nil-scope":
				scope = nil
			case "tenant":
				scope.tenant = "not-empty"
			case "v1":
				cmd.Target = "v1:synthetic-a"
			case "owner-write":
				if _, err := db.Exec(ctx, `CREATE TRIGGER synthetic_owner_abort BEFORE INSERT ON command_robot_owner_candidate BEGIN SELECT RAISE(ABORT,'synthetic owner failure'); END`); err != nil {
					t.Fatal(err)
				}
			case "legacy":
				if err := db.InsertCommand(ctx, nil, cmd); err != nil {
					t.Fatal(err)
				}
			}
			var err error
			if failure == "nil-tx" {
				err = db.InsertCommandWithRobotOwnerCandidate(ctx, nil, cmd, scope)
			} else {
				err = db.withTx(ctx, func(tx *sql.Tx) error { return db.InsertCommandWithRobotOwnerCandidate(ctx, tx, cmd, scope) })
			}
			if err == nil {
				t.Fatal("must reject")
			}
			if _, known, e := db.CommandRobotOwnerCandidate(ctx, cmd.CommandID); e != nil || known {
				t.Fatalf("owner leaked %v %v", known, e)
			}
			_, exists, e := db.GetCommand(ctx, cmd.CommandID)
			if e != nil || exists != (failure == "legacy") {
				t.Fatalf("command rollback %v %v", exists, e)
			}
		})
	}
}

func TestCommandRobotOwnerCandidateSchemaAndOriginalDevice(t *testing.T) {
	db, scope, cmd := commandOwnerFixture(t)
	ctx := context.Background()
	if err := db.InitCommandRobotOwnerCandidate(ctx); err != nil {
		t.Fatal(err)
	}
	if err := db.withTx(ctx, func(tx *sql.Tx) error { return db.InsertCommandWithRobotOwnerCandidate(ctx, tx, cmd, scope) }); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `UPDATE commands SET target='synthetic-other' WHERE command_id=?`, cmd.CommandID); err != nil {
		t.Fatal(err)
	}
	if _, known, err := db.CommandRobotOwnerCandidate(ctx, cmd.CommandID); err != nil || known {
		t.Fatal("inconsistent target authorized")
	}
	if err := db.ValidateCommandReplayOwner(ctx, nil, cmd.CommandID, scope); !errors.Is(err, ErrCommandRobotOwnerCandidate) {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `CREATE INDEX synthetic_owner_extra ON command_robot_owner_candidate(robot_id)`); err != nil {
		t.Fatal(err)
	}
	if err := db.InitCommandRobotOwnerCandidate(ctx); !errors.Is(err, ErrCommandOwnerSchemaCandidate) {
		t.Fatalf("noncanonical schema %v", err)
	}
}
