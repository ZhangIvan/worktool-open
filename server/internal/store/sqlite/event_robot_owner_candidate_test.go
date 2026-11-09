package sqlite

import (
	"context"
	"errors"
	"path/filepath"
	"reflect"
	"testing"
	"time"
)

func TestEventRobotOwnerCandidateIsolation(t *testing.T) {
	ctx := context.Background()
	db, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	now := time.Unix(1000, 0)
	if err := db.UpsertDevice(ctx, Device{DeviceID: "synthetic-device", RobotID: "synthetic-a", PairedAt: now}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := db.RememberInboundEvent(ctx, "synthetic-device", "legacy", "old-digest", "", now); err != nil {
		t.Fatal(err)
	}
	if err := db.InitEventRobotOwnerCandidate(ctx); err != nil {
		t.Fatal(err)
	}
	put := func(id, digest string) (bool, bool) {
		t.Helper()
		dup, conflict, err := db.RememberInboundEventWithRobotOwnerCandidate(ctx, "synthetic-device", id, digest, "", now)
		if err != nil {
			t.Fatal(err)
		}
		return dup, conflict
	}
	binding := func(robot any) {
		t.Helper()
		if _, err := db.Exec(ctx, `UPDATE devices SET robot_id=? WHERE device_id='synthetic-device'`, robot); err != nil {
			t.Fatal(err)
		}
	}
	owner := func(id, want string, known bool) {
		t.Helper()
		got, k, err := db.EventRobotOwnerCandidate(ctx, "synthetic-device", id)
		if err != nil || got != want || k != known {
			t.Fatalf("owner %s: %q %v %v", id, got, k, err)
		}
	}
	put("a-event", "a-digest")
	binding("synthetic-b")
	put("b-event", "b-digest")
	if d, c := put("a-event", "a-digest"); !d || c {
		t.Fatal("same event must be duplicate")
	}
	if d, c := put("a-event", "altered"); !d || !c {
		t.Fatal("changed digest must conflict")
	}
	if d, c := put("legacy", "old-digest"); !d || c {
		t.Fatal("legacy duplicate")
	}
	if d, c := put("legacy", "altered"); !d || !c {
		t.Fatal("legacy conflict")
	}
	owner("legacy", "", false)
	owner("a-event", "synthetic-a", true)
	owner("b-event", "synthetic-b", true)
	binding(nil)
	put("unbound", "unbound-digest")
	owner("unbound", "", true)
	binding("synthetic-c")
	for robot, want := range map[string]string{"synthetic-a": "a-event", "synthetic-b": "b-event", "synthetic-c": ""} {
		events, err := db.ListRobotEventsCandidate(ctx, robot)
		if err != nil {
			t.Fatal(err)
		}
		if want == "" && len(events) != 0 {
			t.Fatalf("new binding inherited history: %+v", events)
		}
		if want != "" && (len(events) != 1 || events[0].EventID != want) {
			t.Fatalf("wrong history for %s: %+v", robot, events)
		}
	}
	// Device deletion cannot retarget an immutable history snapshot.
	if _, err := db.Exec(ctx, `DELETE FROM devices WHERE device_id='synthetic-device'`); err != nil {
		t.Fatal(err)
	}
	owner("a-event", "synthetic-a", true)
	if _, _, err := db.RememberInboundEventWithRobotOwnerCandidate(ctx, "synthetic-device", "missing", "digest", "", now); err != ErrEventOwnerCandidate {
		t.Fatal(err)
	}
}

func TestEventRobotOwnerCandidateAtomicFailure(t *testing.T) {
	ctx := context.Background()
	db, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	now := time.Unix(1000, 0)
	if err := db.UpsertDevice(ctx, Device{DeviceID: "synthetic-device", RobotID: "synthetic-a", PairedAt: now}); err != nil {
		t.Fatal(err)
	}
	// Explicit initialization is required, and absent schema cannot leave an event.
	if _, _, err := db.RememberInboundEventWithRobotOwnerCandidate(ctx, "synthetic-device", "not-installed", "digest", "", now); err == nil {
		t.Fatal("expected missing candidate schema")
	}
	if err := db.InitEventRobotOwnerCandidate(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `CREATE TRIGGER synthetic_owner_failure BEFORE INSERT ON inbound_event_robot_owner_candidate BEGIN SELECT RAISE(ABORT,'synthetic failure'); END`); err != nil {
		t.Fatal(err)
	}
	if _, _, err := db.RememberInboundEventWithRobotOwnerCandidate(ctx, "synthetic-device", "rollback", "digest", "", now); err == nil {
		t.Fatal("expected injected failure")
	}
	rows, err := db.QueryDump(ctx, `SELECT COUNT(*) FROM inbound_events`)
	if err != nil || rows[0][0] != "0" {
		t.Fatalf("partial event survived: %v %v", rows, err)
	}
	if _, err := db.Exec(ctx, `DROP TRIGGER synthetic_owner_failure`); err != nil {
		t.Fatal(err)
	}
	for _, reserved := range []string{ReservedAdminScopeRobotID, ReservedApproverScopeRobotID} {
		if _, err := db.Exec(ctx, `UPDATE devices SET robot_id=?`, reserved); err != nil {
			t.Fatal(err)
		}
		if _, _, err := db.RememberInboundEventWithRobotOwnerCandidate(ctx, "synthetic-device", "reserved", "digest", "", now); err != ErrEventOwnerCandidate {
			t.Fatal(err)
		}
		if _, err := db.ListRobotEventsCandidate(ctx, reserved); err != ErrEventOwnerCandidate {
			t.Fatal(err)
		}
	}
	if _, err := db.ListRobotEventsCandidate(ctx, ""); err != ErrEventOwnerCandidate {
		t.Fatal(err)
	}
}

// A separate connection holds the writer lock while the candidate starts.
// The eventual snapshot must reflect the binding that committed first.
func TestEventRobotOwnerCandidateWriterOrder(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	path := filepath.Join(t.TempDir(), "synthetic.db")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	other, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer other.Close()
	now := time.Unix(1000, 0)
	if err := db.UpsertDevice(ctx, Device{DeviceID: "synthetic-device", RobotID: "synthetic-before", PairedAt: now}); err != nil {
		t.Fatal(err)
	}
	if err := db.InitEventRobotOwnerCandidate(ctx); err != nil {
		t.Fatal(err)
	}
	tx, err := other.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, `UPDATE devices SET robot_id='synthetic-after' WHERE device_id='synthetic-device'`); err != nil {
		t.Fatal(err)
	}
	// Fail synchronously while the competing writer remains uncommitted.
	// A zero busy timeout bounds this negative case without scheduling assumptions.
	if _, err := db.Exec(ctx, `PRAGMA busy_timeout=0`); err != nil {
		t.Fatal(err)
	}
	dup, conflict, blocked := db.RememberInboundEventWithRobotOwnerCandidate(ctx, "synthetic-device", "concurrent", "digest", "", now)
	if blocked == nil || dup || conflict {
		t.Fatalf("candidate did not fail under held writer lock: %v", blocked)
	}
	var sqliteCode interface{ Code() int }
	if !errors.As(blocked, &sqliteCode) || sqliteCode.Code() != 5 {
		t.Fatalf("expected SQLITE_BUSY, got %v", blocked)
	}
	var count int
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM inbound_events WHERE event_id='concurrent'`).Scan(&count); err != nil || count != 0 {
		t.Fatalf("blocked write leaked: %d %v", count, err)
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}
	if _, _, err := db.RememberInboundEventWithRobotOwnerCandidate(ctx, "synthetic-device", "concurrent", "digest", "", now); err != nil {
		t.Fatal(err)
	}
	robot, known, err := db.EventRobotOwnerCandidate(ctx, "synthetic-device", "concurrent")
	if err != nil || !known || robot != "synthetic-after" {
		t.Fatalf("wrong serialization: %q %v %v", robot, known, err)
	}
}

func TestEventRobotOwnerCandidateSchemaDrift(t *testing.T) {
	for _, scenario := range []string{"missing_constraints", "rewrite_trigger", "extra_index"} {
		t.Run(scenario, func(t *testing.T) {
			ctx := context.Background()
			db, err := OpenMem()
			if err != nil {
				t.Fatal(err)
			}
			defer db.Close()
			if scenario == "missing_constraints" {
				if _, err := db.Exec(ctx, `CREATE TABLE inbound_event_robot_owner_candidate(device_id TEXT NOT NULL,event_id TEXT NOT NULL,robot_id TEXT)`); err != nil {
					t.Fatal(err)
				}
				if _, err := db.Exec(ctx, `INSERT INTO inbound_event_robot_owner_candidate VALUES('synthetic-device','same-event','synthetic-a'),('synthetic-device','same-event','synthetic-b')`); err != nil {
					t.Fatal(err)
				}
			} else {
				if err := db.InitEventRobotOwnerCandidate(ctx); err != nil {
					t.Fatal(err)
				}
				ddl := `CREATE TRIGGER rewrite_owner AFTER INSERT ON inbound_event_robot_owner_candidate BEGIN UPDATE inbound_event_robot_owner_candidate SET robot_id='synthetic-stolen' WHERE device_id=NEW.device_id AND event_id=NEW.event_id; END`
				if scenario == "extra_index" {
					ddl = `CREATE UNIQUE INDEX unexpected_owner_unique ON inbound_event_robot_owner_candidate(robot_id)`
				}
				if _, err := db.Exec(ctx, ddl); err != nil {
					t.Fatal(err)
				}
			}
			before, err := db.QueryDump(ctx, `SELECT type,name,COALESCE(sql,'') FROM sqlite_schema WHERE tbl_name='inbound_event_robot_owner_candidate' ORDER BY type,name`)
			if err != nil {
				t.Fatal(err)
			}
			if err := db.InitEventRobotOwnerCandidate(ctx); err == nil {
				t.Fatal("incompatible existing schema was accepted")
			}
			after, err := db.QueryDump(ctx, `SELECT type,name,COALESCE(sql,'') FROM sqlite_schema WHERE tbl_name='inbound_event_robot_owner_candidate' ORDER BY type,name`)
			if err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(before, after) {
				t.Fatal("init modified incompatible schema")
			}
		})
	}
}

func TestEventRobotOwnerCandidateDeferredCommit(t *testing.T) {
	ctx := context.Background()
	db, err := Open(filepath.Join(t.TempDir(), "synthetic.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	rows, err := db.QueryDump(ctx, `PRAGMA foreign_keys`)
	if err != nil || rows[0][0] != "1" {
		t.Fatalf("foreign_keys not enabled: %v %v", rows, err)
	}
	if err := db.InitEventRobotOwnerCandidate(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `INSERT INTO inbound_event_robot_owner_candidate VALUES('missing','missing','synthetic-a')`); err == nil {
		t.Fatal("orphan owner accepted")
	}
	now := time.Unix(1000, 0)
	if err := db.UpsertDevice(ctx, Device{DeviceID: "synthetic-device", RobotID: "synthetic-a", PairedAt: now}); err != nil {
		t.Fatal(err)
	}
	// Post-init fault injection only; this trigger is deliberately incompatible
	// with Init and is never part of the candidate schema.
	for _, ddl := range []string{
		`CREATE TABLE synthetic_parent(id INTEGER PRIMARY KEY)`,
		`CREATE TABLE synthetic_deferred(id INTEGER REFERENCES synthetic_parent(id) DEFERRABLE INITIALLY DEFERRED)`,
		`CREATE TRIGGER synthetic_commit_failure AFTER INSERT ON inbound_event_robot_owner_candidate BEGIN INSERT INTO synthetic_deferred VALUES(1); END`,
	} {
		if _, err := db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	dup, conflict, err := db.RememberInboundEventWithRobotOwnerCandidate(ctx, "synthetic-device", "commit-fails", "digest", "", now)
	if err == nil || dup || conflict {
		t.Fatalf("expected deferred commit failure: %v", err)
	}
	for _, table := range []string{"inbound_events", "inbound_event_robot_owner_candidate", "synthetic_deferred"} {
		rows, err := db.QueryDump(ctx, `SELECT COUNT(*) FROM `+table)
		if err != nil || rows[0][0] != "0" {
			t.Fatalf("partial commit %s: %v %v", table, rows, err)
		}
	}
}
