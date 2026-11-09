package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const testControlledBearer = "synthetic-fixed-admin-not-a-user-credential"

func controlledFixture(t *testing.T, state, callback string) (*ControlledAdminRegistry, *sql.DB) {
	t.Helper()
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "synthetic.db")
	// Synthetic-only installation before fences. There is deliberately no production seed API.
	old, e := sql.Open("sqlite", path)
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { old.Close() })
	for _, q := range controlledAdminTables() {
		if _, e = old.Exec(q); e != nil {
			t.Fatal(e)
		}
	}
	qs := []string{
		`INSERT INTO devices(device_id,device_name,paired_at,updated_at) VALUES('D','synthetic',1,1),('OTHER','synthetic',1,1)`,
		`INSERT INTO robot_registry_candidate VALUES('A',1),('B',1)`,
		`INSERT INTO commands(command_id,target,command_type,payload,state,created_at,terminal_state,terminal_at) VALUES('C','D',1,'{"recipientDelivery":"UNKNOWN","localEvidence":"LOCAL_SENT"}','` + state + `',1,'` + state + `',1)`,
		`INSERT INTO command_robot_owner_candidate VALUES('C','A','test','D')`,
		`INSERT INTO inbound_events VALUES('D','E','digest','',1)`,
		`INSERT INTO inbound_event_robot_owner_candidate VALUES('D','E','A')`,
		`INSERT INTO outbox(id,kind,command_id,payload,status,created_at,updated_at) VALUES(1,'exec_result','C','{}','` + callback + `',1,1)`,
		`INSERT INTO event_outbox_owner_candidate VALUES(1,'D','E')`,
	}
	for _, q := range qs {
		if _, e = old.Exec(q); e != nil {
			t.Fatal(e)
		}
	}
	if _, e = old.Exec(`INSERT INTO api_tokens(token_hash,robot_id,created_ms) VALUES(?,'admin',1),(?,'approver',1),(?,'robot',1),(?,'admin',1)`, controlledAdminHash(testControlledBearer), controlledAdminHash("synthetic-approver"), controlledAdminHash("synthetic-robot"), controlledAdminHash("synthetic-revoked")); e != nil {
		t.Fatal(e)
	}
	if _, e = old.Exec(`UPDATE api_tokens SET status='revoked' WHERE token_hash=?`, controlledAdminHash("synthetic-revoked")); e != nil {
		t.Fatal(e)
	}
	if _, e = old.Exec(`INSERT INTO registry_profile VALUES(1,?,?,?)`, controlledAdminProfile, ControlledAdminVersion, controlledAdminManifest()); e != nil {
		t.Fatal(e)
	}
	if _, e = old.Exec(`INSERT INTO schema_migrations VALUES(6002,1)`); e != nil {
		t.Fatal(e)
	}
	for _, q := range controlledAdminObjects()[len(controlledAdminTables()):] {
		if _, e = old.Exec(q); e != nil {
			t.Fatal(e)
		}
	}
	if _, e = old.Exec(fmt.Sprintf(`PRAGMA application_id=%d; PRAGMA user_version=6002`, ApplicationID)); e != nil {
		t.Fatal(e)
	}
	s, e := OpenControlledAdminRegistry(ctx, path)
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { s.Close() })
	return s, old
}
func TestControlledAdminFreshNoBootstrap(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "fresh.db")
	s, e := CreateControlledAdminRegistry(ctx, path)
	if e != nil {
		t.Fatal(e)
	}
	defer s.Close()
	if e = s.CheckAdminConfigured(ctx); !errors.Is(e, ErrAdminMutationUnauthorized) {
		t.Fatal(e)
	}
	if e = s.AuthenticateAdmin(ctx, testControlledBearer); !errors.Is(e, ErrAdminMutationUnauthorized) {
		t.Fatal(e)
	}
	if e = s.Register(ctx, testControlledBearer, "A", time.Now()); !errors.Is(e, ErrAdminMutationUnauthorized) {
		t.Fatal(e)
	}
	if _, e = CreateControlledAdminRegistry(ctx, path); e == nil {
		t.Fatal("adopted existing")
	}
	if _, e = Open(path); e == nil {
		t.Fatal("ordinary open accepted profile")
	}
	v1 := filepath.Join(t.TempDir(), "v1.db")
	legacy, e := CreateControlledRegistry(ctx, v1)
	if e != nil {
		t.Fatal(e)
	}
	legacy.Close()
	if _, e = OpenControlledAdminRegistry(ctx, v1); e == nil {
		t.Fatal("6001 accepted")
	}
	legacy, e = OpenControlledRegistry(ctx, v1)
	if e != nil {
		t.Fatal("6001 changed", e)
	}
	legacy.Close()
}
func TestControlledAdminBearerAndRegistry(t *testing.T) {
	s, old := controlledFixture(t, "succeeded", "delivered")
	ctx := context.Background()
	if e := s.CheckAdminConfigured(ctx); e != nil {
		t.Fatal(e)
	}
	for _, raw := range []string{"", "admin", controlledAdminHash(testControlledBearer), "synthetic-approver", "synthetic-robot", "synthetic-revoked"} {
		if e := s.Register(ctx, raw, "NEW", time.UnixMilli(9)); !errors.Is(e, ErrAdminMutationUnauthorized) {
			t.Fatalf("raw=%q err=%v", raw, e)
		}
	}
	if e := s.Register(ctx, testControlledBearer, "NEW", time.UnixMilli(9)); e != nil {
		t.Fatal(e)
	}
	if e := s.Register(ctx, testControlledBearer, "NEW", time.UnixMilli(10)); !errors.Is(e, ErrRobotAlreadyRegistered) {
		t.Fatal(e)
	}
	items, e := s.List(ctx, testControlledBearer)
	if e != nil || len(items) != 3 {
		t.Fatal(items, e)
	}
	devices, e := s.Devices(ctx, testControlledBearer)
	if e != nil || len(devices) != 2 || devices[0].DeviceID != "D" {
		t.Fatal(devices, e)
	}
	var n int
	if e = old.QueryRow(`SELECT count(*) FROM registry_admission`).Scan(&n); e != nil || n != 0 {
		t.Fatal(n, e)
	}
	if e = old.QueryRow(`SELECT count(*) FROM audit_log WHERE kind='admin_robot_registered' AND subject='NEW' AND at=9`).Scan(&n); e != nil || n != 1 {
		t.Fatal(n, e)
	}
}
func TestControlledAdminBindingQuiescenceAndOwners(t *testing.T) {
	for _, tc := range []struct {
		state, callback string
		blocked         bool
	}{{"execution_unknown", "delivered", true}, {"queued", "delivered", true}, {"succeeded", "pending", true}, {"succeeded", "unknown", true}, {"succeeded", "delivered", false}, {"failed", "dead", false}} {
		t.Run(tc.state+tc.callback, func(t *testing.T) {
			s, old := controlledFixture(t, tc.state, tc.callback)
			ctx := context.Background()
			changed, e := controlledBindCurrent(t, s, ctx, testControlledBearer, "B", "D", false, time.UnixMilli(20))
			if tc.blocked {
				if changed || !errors.Is(e, ErrRobotBindingBlocked) {
					t.Fatal(changed, e)
				}
				return
			}
			if !changed || e != nil {
				t.Fatal(changed, e)
			}
			changed, e = controlledBindCurrent(t, s, ctx, testControlledBearer, "B", "", true, time.UnixMilli(21))
			if !changed || e != nil {
				t.Fatal(changed, e)
			}
			changed, e = controlledBindCurrent(t, s, ctx, testControlledBearer, "A", "D", false, time.UnixMilli(22))
			if !changed || e != nil {
				t.Fatal(changed, e)
			}
			var owner string
			for _, q := range []string{`SELECT robot_id FROM command_robot_owner_candidate WHERE command_id='C'`, `SELECT robot_id FROM inbound_event_robot_owner_candidate WHERE event_id='E'`} {
				if e = old.QueryRow(q).Scan(&owner); e != nil || owner != "A" {
					t.Fatal(owner, e)
				}
			}
		})
	}
}
func TestControlledAdminScopedAdmission(t *testing.T) {
	s, old := controlledFixture(t, "succeeded", "delivered")
	ctx := context.Background()
	e := s.storage.transaction(ctx, func(c *sql.Conn) error {
		return controlledAdminGrant(ctx, c, controlledAdminHash(testControlledBearer), "bind", "B", "D", time.UnixMilli(40), func() error {
			for _, q := range []string{
				`UPDATE devices SET robot_id='B',updated_at=40 WHERE device_id='OTHER'`,
				`UPDATE devices SET robot_id='B',updated_at=40,token_version=2 WHERE device_id='D'`,
				`UPDATE devices SET robot_id='B',updated_at=40,status='paused' WHERE device_id='D'`,
				`UPDATE api_tokens SET status='revoked' WHERE robot_id='admin'`,
				`UPDATE command_robot_owner_candidate SET robot_id='B' WHERE command_id='C'`,
				`UPDATE inbound_event_robot_owner_candidate SET robot_id='B' WHERE event_id='E'`,
				`UPDATE outbox SET status='delivered' WHERE id=1`,
				`UPDATE commands SET state='failed' WHERE command_id='C'`,
				`INSERT INTO audit_log(kind,subject,detail,at) VALUES('admin_robot_bound','B','deviceId=OTHER',40)`,
				`INSERT INTO robot_registry_candidate VALUES('FORGED',40)`,
			} {
				if _, e := c.ExecContext(ctx, q); e == nil || !strings.Contains(e.Error(), "registry profile write denied") {
					return fmt.Errorf("not exact denial for %s: %v", q, e)
				}
			}
			return nil
		})
	})
	if e != nil {
		t.Fatal(e)
	}
	if _, e = old.Exec(`UPDATE devices SET robot_id='B' WHERE device_id='D'`); e == nil || !strings.Contains(e.Error(), "registry profile write denied") {
		t.Fatal(e)
	}
	// Successful reads remain possible for old handles: this is not read isolation.
	var n int
	if e = old.QueryRow(`SELECT count(*) FROM commands WHERE command_id='C'`).Scan(&n); e != nil || n != 1 {
		t.Fatal(n, e)
	}
}
func TestControlledAdminRollbackAndManifest(t *testing.T) {
	s, old := controlledFixture(t, "succeeded", "delivered")
	ctx := context.Background()
	sentinel := errors.New("synthetic failure")
	e := s.storage.transaction(ctx, func(c *sql.Conn) error {
		return controlledAdminGrant(ctx, c, controlledAdminHash(testControlledBearer), "register", "ROLLBACK", "", time.UnixMilli(50), func() error {
			if e := registerRobot(ctx, c, "ROLLBACK", time.UnixMilli(50)); e != nil {
				return e
			}
			return sentinel
		})
	})
	if !errors.Is(e, sentinel) {
		t.Fatal(e)
	}
	var n int
	if e = old.QueryRow(`SELECT (SELECT count(*) FROM registry_admission)+(SELECT count(*) FROM robot_registry_candidate WHERE robot_id='ROLLBACK')+(SELECT count(*) FROM audit_log WHERE subject='ROLLBACK')`).Scan(&n); e != nil || n != 0 {
		t.Fatal(n, e)
	}
	if _, e = old.Exec(`CREATE TABLE unexpected(x)`); e != nil {
		t.Fatal(e)
	}
	if e = s.AuthenticateAdmin(ctx, testControlledBearer); e == nil {
		t.Fatal("manifest tamper allowed")
	}
}

func TestControlledAdminRecheckAfterRevocation(t *testing.T) {
	s, raw := controlledFixture(t, "succeeded", "delivered")
	ctx := context.Background()
	if e := s.AuthenticateAdmin(ctx, testControlledBearer); e != nil {
		t.Fatal(e)
	}
	// Test-only external authority change; no production credential writer is exposed.
	var trigger string
	if e := raw.QueryRow(`SELECT sql FROM sqlite_master WHERE name='fence_api_tokens_update'`).Scan(&trigger); e != nil {
		t.Fatal(e)
	}
	tx, e := raw.Begin()
	if e != nil {
		t.Fatal(e)
	}
	defer tx.Rollback()
	for _, q := range []string{`DROP TRIGGER fence_api_tokens_update`, `UPDATE api_tokens SET status='revoked' WHERE robot_id='admin'`, trigger} {
		if _, e = tx.Exec(q); e != nil {
			t.Fatal(e)
		}
	}
	if e = tx.Commit(); e != nil {
		t.Fatal(e)
	}
	if e = s.Register(ctx, testControlledBearer, "NO_CACHED_AUTH", time.Now()); !errors.Is(e, ErrAdminMutationUnauthorized) {
		t.Fatal(e)
	}
	if _, e = s.List(ctx, testControlledBearer); !errors.Is(e, ErrAdminMutationUnauthorized) {
		t.Fatal(e)
	}
}
func TestControlledAdminForeignKeyAndContention(t *testing.T) {
	s, raw := controlledFixture(t, "succeeded", "delivered")
	ctx := context.Background()
	if _, e := raw.Exec(`INSERT INTO registry_admission(id,parent,op,robot,device,admin_hash,at) VALUES(1,1,'register','X','',?,1)`, controlledAdminHash(testControlledBearer)); e == nil || !strings.Contains(e.Error(), "registry admission denied") {
		t.Fatal(e)
	}
	e := s.storage.transaction(ctx, func(c *sql.Conn) error {
		return controlledAdminGrant(ctx, c, controlledAdminHash(testControlledBearer), "register", "LOCKED", "", time.UnixMilli(1), func() error {
			_, e := raw.Exec(`INSERT INTO robot_registry_candidate VALUES('BORROW',1)`)
			if e == nil || (!strings.Contains(e.Error(), "locked") && !strings.Contains(e.Error(), "busy")) {
				return fmt.Errorf("contender not busy: %v", e)
			}
			return nil
		})
	})
	if e != nil {
		t.Fatal(e)
	}
	if _, e = raw.Exec(`INSERT INTO robot_registry_candidate VALUES('AFTER',1)`); e == nil || !strings.Contains(e.Error(), "registry profile write denied") {
		t.Fatal(e)
	}
	// A missing cleanup cannot commit even if the intended write itself succeeded.
	e = s.storage.transaction(ctx, func(c *sql.Conn) error {
		if _, e := c.ExecContext(ctx, `INSERT INTO registry_admission(id,parent,op,robot,device,admin_hash,at) VALUES(1,1,'register','LEAK','',?,1)`, controlledAdminHash(testControlledBearer)); e != nil {
			return e
		}
		_, e := c.ExecContext(ctx, `INSERT INTO robot_registry_candidate VALUES('LEAK',1)`)
		return e
	})
	if e == nil || !strings.Contains(e.Error(), "FOREIGN KEY") {
		t.Fatal(e)
	}
	var n int
	if e = raw.QueryRow(`SELECT (SELECT count(*) FROM registry_admission)+(SELECT count(*) FROM robot_registry_candidate WHERE robot_id='LEAK')`).Scan(&n); e != nil || n != 0 {
		t.Fatal(n, e)
	}
	if e = s.Register(ctx, testControlledBearer, "REPLACED_CONNECTION", time.UnixMilli(2)); e != nil {
		t.Fatal(e)
	}
}
func TestControlledAdminCrashChild(t *testing.T) {
	path := os.Getenv("CONTROLLED_ADMIN_CRASH_PATH")
	if path == "" {
		return
	}
	stage := os.Getenv("CONTROLLED_ADMIN_CRASH_STAGE")
	ctx := context.Background()
	s, e := OpenControlledAdminRegistry(ctx, path)
	if e != nil {
		t.Fatal(e)
	}
	e = s.storage.transaction(ctx, func(c *sql.Conn) error {
		if _, e := c.ExecContext(ctx, `INSERT INTO registry_admission(id,parent,op,robot,device,admin_hash,at) VALUES(1,1,'register','CRASH','',?,1)`, controlledAdminHash(testControlledBearer)); e != nil {
			return e
		}
		if stage == "grant" {
			os.Exit(0)
		}
		if e := registerRobot(ctx, c, "CRASH", time.UnixMilli(1)); e != nil {
			return e
		}
		if stage == "write" {
			os.Exit(0)
		}
		if _, e := c.ExecContext(ctx, `DELETE FROM registry_admission`); e != nil {
			return e
		}
		if stage == "cleanup" {
			os.Exit(0)
		}
		return nil
	})
	if e != nil {
		t.Fatal(e)
	}
	os.Exit(0)
}
func TestControlledAdminCrashAdmission(t *testing.T) {
	for _, stage := range []string{"grant", "write", "cleanup", "commit"} {
		t.Run(stage, func(t *testing.T) {
			s, raw := controlledFixture(t, "succeeded", "delivered")
			var seq int
			var name, path string
			if e := raw.QueryRow(`PRAGMA database_list`).Scan(&seq, &name, &path); e != nil {
				t.Fatal(e)
			}
			s.Close()
			cmd := exec.Command(os.Args[0], "-test.run=^TestControlledAdminCrashChild$", "-test.v")
			cmd.Env = append(os.Environ(), "CONTROLLED_ADMIN_CRASH_PATH="+path, "CONTROLLED_ADMIN_CRASH_STAGE="+stage)
			out, e := cmd.CombinedOutput()
			if e != nil {
				t.Fatalf("child: %v %s", e, out)
			}
			t.Logf("stage=%s pid=%d exited=%v", stage, cmd.ProcessState.Pid(), cmd.ProcessState.Exited())
			reopened, e := OpenControlledAdminRegistry(context.Background(), path)
			if e != nil {
				t.Fatal(e)
			}
			defer reopened.Close()
			var n int
			if e = raw.QueryRow(`SELECT count(*) FROM robot_registry_candidate WHERE robot_id='CRASH'`).Scan(&n); e != nil {
				t.Fatal(e)
			}
			want := 0
			if stage == "commit" {
				want = 1
			}
			if n != want {
				t.Fatalf("stage=%s rows=%d", stage, n)
			}
		})
	}
}

func TestControlledAdminSharedCoreRequiresAuditRow(t *testing.T) {
	db, admin := registryFixture(t)
	regExec(t, db, `CREATE TRIGGER ignore_registry_audit BEFORE INSERT ON audit_log BEGIN SELECT RAISE(IGNORE); END`)
	if e := db.RegisterRobotCandidate(context.Background(), admin, "AUDIT_REQUIRED", registryNow); e == nil {
		t.Fatal("shared core accepted registration without audit row")
	}
	var n int
	if e := db.sql.QueryRow(`SELECT count(*) FROM robot_registry_candidate WHERE robot_id='AUDIT_REQUIRED'`).Scan(&n); e != nil || n != 0 {
		t.Fatal(n, e)
	}
}

// Hidden SQLite row identity must remain unchanged under a binding-only grant.
// These are internal scoped-admission probes, not an HTTP exploit scenario.
func TestControlledAdminBindingRowIDImmutable(t *testing.T) {
	for _, alias := range []string{"rowid", "oid", "_rowid_"} {
		t.Run(alias, func(t *testing.T) {
			s, raw := controlledFixture(t, "succeeded", "delivered")
			var before int64
			if e := raw.QueryRow(`SELECT rowid FROM devices WHERE device_id='D'`).Scan(&before); e != nil {
				t.Fatal(e)
			}
			ctx := context.Background()
			e := s.storage.transaction(ctx, func(c *sql.Conn) error {
				return controlledAdminGrant(ctx, c, controlledAdminHash(testControlledBearer), "bind", "B", "D", time.UnixMilli(40), func() error {
					_, e := c.ExecContext(ctx, fmt.Sprintf("UPDATE devices SET %s=%s+1000,robot_id='B',updated_at=40 WHERE device_id='D'", alias, alias))
					if e == nil || !strings.Contains(e.Error(), "registry profile write denied") {
						return fmt.Errorf("hidden row identity write not fenced (%s): %v", alias, e)
					}
					return nil
				})
			})
			if e != nil {
				t.Fatal(e)
			}
			var after int64
			var robot string
			if e = raw.QueryRow(`SELECT rowid,COALESCE(robot_id,'') FROM devices WHERE device_id='D'`).Scan(&after, &robot); e != nil || after != before || robot != "" {
				t.Fatal(after, before, robot, e)
			}
			changed, e := controlledBindCurrent(t, s, ctx, testControlledBearer, "B", "D", false, time.UnixMilli(41))
			if !changed || e != nil {
				t.Fatal("ordinary binding regressed", changed, e)
			}
			if e = raw.QueryRow(`SELECT rowid FROM devices WHERE device_id='D'`).Scan(&after); e != nil || after != before {
				t.Fatal(after, before, e)
			}
		})
	}
}

func TestControlledAdminAppendConflictForms(t *testing.T) {
	for _, recursive := range []int{0, 1} {
		t.Run(fmt.Sprint(recursive), func(t *testing.T) {
			s, raw := controlledFixture(t, "succeeded", "delivered")
			ctx := context.Background()
			if e := s.Register(ctx, testControlledBearer, "ORIGINAL", time.UnixMilli(555)); e != nil {
				t.Fatal(e)
			}
			var registryID, auditID int64
			if e := raw.QueryRow(`SELECT rowid FROM robot_registry_candidate WHERE robot_id='A'`).Scan(&registryID); e != nil {
				t.Fatal(e)
			}
			if e := raw.QueryRow(`SELECT id FROM audit_log WHERE subject='ORIGINAL'`).Scan(&auditID); e != nil {
				t.Fatal(e)
			}
			e := s.storage.transaction(ctx, func(c *sql.Conn) error {
				if _, e := c.ExecContext(ctx, fmt.Sprintf("PRAGMA recursive_triggers=%d", recursive)); e != nil {
					return e
				}
				var actual int
				if e := c.QueryRowContext(ctx, `PRAGMA recursive_triggers`).Scan(&actual); e != nil || actual != recursive {
					return fmt.Errorf("pragma mismatch %d: %v", actual, e)
				}
				check := func(q, robot string) error {
					return controlledAdminGrant(ctx, c, controlledAdminHash(testControlledBearer), "register", robot, "", time.UnixMilli(777), func() error {
						_, got := c.ExecContext(ctx, q)
						if got == nil || !strings.Contains(got.Error(), "registry profile write denied") {
							return fmt.Errorf("conflict write not exact denial: %s: %v", q, got)
						}
						var created int64
						var subject string
						if e := c.QueryRowContext(ctx, `SELECT created_ms FROM robot_registry_candidate WHERE rowid=? AND robot_id='A'`, registryID).Scan(&created); e != nil || created != 1 {
							return fmt.Errorf("registry history changed %d %v", created, e)
						}
						var kind, detail string
						var at int64
						if e := c.QueryRowContext(ctx, `SELECT subject,kind,detail,at FROM audit_log WHERE id=?`, auditID).Scan(&subject, &kind, &detail, &at); e != nil || subject != "ORIGINAL" || kind != "admin_robot_registered" || detail != "explicit stable identity registered" || at != 555 {
							return fmt.Errorf("audit history changed subject=%q kind=%q detail=%q at=%d error=%v", subject, kind, detail, at, e)
						}
						return nil
					})
				}
				for _, form := range []string{"OR REPLACE", "OR IGNORE", "UPSERT", "REPLACE"} {
					makeSQL := func(table, cols, values, key, update string) string {
						if form == "UPSERT" {
							return fmt.Sprintf("INSERT INTO %s(%s) VALUES(%s) ON CONFLICT(%s) DO UPDATE SET %s", table, cols, values, key, update)
						}
						if form == "REPLACE" {
							return fmt.Sprintf("REPLACE INTO %s(%s) VALUES(%s)", table, cols, values)
						}
						return fmt.Sprintf("INSERT %s INTO %s(%s) VALUES(%s)", form, table, cols, values)
					}
					if e := check(makeSQL("robot_registry_candidate", "robot_id,created_ms", "'A',777", "robot_id", "created_ms=777"), "A"); e != nil {
						return e
					}
					for _, alias := range []string{"rowid", "oid", "_rowid_"} {
						if e := check(makeSQL("robot_registry_candidate", alias+",robot_id,created_ms", fmt.Sprintf("%d,'REPLACEMENT',777", registryID), alias, "robot_id='REPLACEMENT',created_ms=777"), "REPLACEMENT"); e != nil {
							return e
						}
					}
					for _, alias := range []string{"id", "rowid", "oid", "_rowid_"} {
						if e := check(makeSQL("audit_log", alias+",kind,subject,detail,at", fmt.Sprintf("%d,'admin_robot_registered','REPLACEMENT','explicit stable identity registered',777", auditID), alias, "subject='REPLACEMENT',at=777"), "REPLACEMENT"); e != nil {
							return e
						}
					}
				}
				return nil
			})
			if e != nil {
				t.Fatal(e)
			}
			if e = s.Register(ctx, testControlledBearer, "AFTER_CONFLICTS", time.UnixMilli(778)); e != nil {
				t.Fatal(e)
			}
		})
	}
}

func TestControlledAdminExplicitAppendBoundaries(t *testing.T) {
	for _, tc := range []struct {
		name, setup string
		seed        bool
		ok          bool
	}{
		{"missing-fresh", "", false, true},
		{"missing-after-append", `DELETE FROM sqlite_sequence WHERE name='audit_log'`, true, false},
		{"negative-sequence", `INSERT INTO sqlite_sequence(name,seq) VALUES('audit_log',-1)`, false, false},
		{"text-sequence", `INSERT INTO sqlite_sequence(name,seq) VALUES('audit_log','invalid')`, false, false},
		{"fractional-sequence", `INSERT INTO sqlite_sequence(name,seq) VALUES('audit_log',1.5)`, false, false},
		{"duplicate-sequence", `INSERT INTO sqlite_sequence(name,seq) VALUES('audit_log',3),('audit_log',4)`, false, false},
		{"maximum-sequence", `INSERT INTO sqlite_sequence(name,seq) VALUES('audit_log',9223372036854775807)`, false, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, raw := controlledFixture(t, "succeeded", "delivered")
			ctx := context.Background()
			if tc.seed {
				if e := s.Register(ctx, testControlledBearer, "PRIOR", time.UnixMilli(1)); e != nil {
					t.Fatal(e)
				}
			}
			if tc.setup != "" {
				if _, e := raw.Exec(tc.setup); e != nil {
					t.Fatal(e)
				}
			}
			e := s.Register(ctx, testControlledBearer, "SEQUENCE_PROBE", time.UnixMilli(2))
			if tc.ok && e != nil {
				t.Fatal(e)
			}
			if !tc.ok && e == nil {
				t.Fatal("abnormal sequence accepted")
			}
			var n int
			if e = raw.QueryRow(`SELECT (SELECT count(*) FROM registry_admission)+(SELECT count(*) FROM robot_registry_candidate WHERE robot_id='SEQUENCE_PROBE')+(SELECT count(*) FROM audit_log WHERE subject='SEQUENCE_PROBE')`).Scan(&n); e != nil {
				t.Fatal(e)
			}
			want := 0
			if tc.ok {
				want = 2
			}
			if n != want {
				t.Fatal(n, want)
			}
		})
	}

	t.Run("negative-zero-and-sequence", func(t *testing.T) {
		s, raw := controlledFixture(t, "succeeded", "delivered")
		ctx := context.Background()
		for _, id := range []int64{-1, 0} {
			robot := fmt.Sprintf("EDGE%d", id)
			e := s.storage.transaction(ctx, func(c *sql.Conn) error {
				return controlledAdminGrant(ctx, c, controlledAdminHash(testControlledBearer), "register", robot, "", time.UnixMilli(1), func() error {
					if _, e := c.ExecContext(ctx, `INSERT INTO robot_registry_candidate(rowid,robot_id,created_ms) VALUES(?,?,1)`, id, robot); e != nil {
						return e
					}
					_, e := c.ExecContext(ctx, `INSERT INTO audit_log(id,kind,subject,detail,at) VALUES(?,'admin_robot_registered',?,'explicit stable identity registered',1)`, id, robot)
					return e
				})
			})
			if e != nil {
				t.Fatal(e)
			}
		}
		if _, e := raw.Exec(`UPDATE sqlite_sequence SET seq=100 WHERE name='audit_log'`); e != nil {
			t.Fatal(e)
		}
		if e := s.Register(ctx, testControlledBearer, "NORMAL_AFTER_EDGES", time.UnixMilli(2)); e != nil {
			t.Fatal(e)
		}
		var id int64
		if e := raw.QueryRow(`SELECT id FROM audit_log WHERE subject='NORMAL_AFTER_EDGES'`).Scan(&id); e != nil || id != 101 {
			t.Fatal(id, e)
		}
		changed, e := controlledBindCurrent(t, s, ctx, testControlledBearer, "B", "D", false, time.UnixMilli(3))
		if e != nil || !changed {
			t.Fatal(changed, e)
		}
		var count int
		if e = raw.QueryRow(`SELECT count(*) FROM audit_log WHERE id IN (-1,0)`).Scan(&count); e != nil || count != 2 {
			t.Fatal(count, e)
		}
	})
	for _, table := range []string{"registry", "audit"} {
		t.Run(table+"-exhaustion", func(t *testing.T) {
			s, raw := controlledFixture(t, "succeeded", "delivered")
			ctx := context.Background()
			e := s.storage.transaction(ctx, func(c *sql.Conn) error {
				return controlledAdminGrant(ctx, c, controlledAdminHash(testControlledBearer), "register", "MAXIMUM", "", time.UnixMilli(1), func() error {
					if table == "registry" {
						_, e := c.ExecContext(ctx, `INSERT INTO robot_registry_candidate(rowid,robot_id,created_ms) VALUES(?,'MAXIMUM',1)`, int64(math.MaxInt64))
						return e
					}
					_, e := c.ExecContext(ctx, `INSERT INTO audit_log(id,kind,subject,detail,at) VALUES(?,'admin_robot_registered','MAXIMUM','explicit stable identity registered',1)`, int64(math.MaxInt64))
					return e
				})
			})
			if e != nil {
				t.Fatal(e)
			}
			if e = s.Register(ctx, testControlledBearer, "MUST_ROLLBACK", time.UnixMilli(2)); !errors.Is(e, ErrRobotBindingBlocked) {
				t.Fatal(e)
			}
			var n int
			if e = raw.QueryRow(`SELECT (SELECT count(*) FROM registry_admission)+(SELECT count(*) FROM robot_registry_candidate WHERE robot_id='MUST_ROLLBACK')+(SELECT count(*) FROM audit_log WHERE subject='MUST_ROLLBACK')`).Scan(&n); e != nil || n != 0 {
				t.Fatal(n, e)
			}
		})
	}
}

func TestControlledAdminDeviceConflictForms(t *testing.T) {
	t.Run("occupied-row-with-null-device-id", func(t *testing.T) {
		s, raw := controlledFixture(t, "succeeded", "delivered")
		ctx := context.Background()
		changed, e := controlledBindCurrent(t, s, ctx, testControlledBearer, "B", "OTHER", false, time.UnixMilli(10))
		if e != nil || !changed {
			t.Fatal(changed, e)
		}
		// Test-only malformed historical row, never a supported production writer.
		var trigger string
		if e = raw.QueryRow(`SELECT sql FROM sqlite_master WHERE name='fence_devices_update'`).Scan(&trigger); e != nil {
			t.Fatal(e)
		}
		tx, e := raw.Begin()
		if e != nil {
			t.Fatal(e)
		}
		defer tx.Rollback()
		for _, q := range []string{`DROP TRIGGER fence_devices_update`, `UPDATE devices SET device_id=NULL WHERE device_id='OTHER'`, trigger} {
			if _, e = tx.Exec(q); e != nil {
				t.Fatal(e)
			}
		}
		if e = tx.Commit(); e != nil {
			t.Fatal(e)
		}
		e = s.storage.transaction(ctx, func(c *sql.Conn) error {
			if _, e := c.ExecContext(ctx, `PRAGMA recursive_triggers=OFF`); e != nil {
				return e
			}
			return controlledAdminGrant(ctx, c, controlledAdminHash(testControlledBearer), "bind", "B", "D", time.UnixMilli(20), func() error {
				_, got := c.ExecContext(ctx, `UPDATE OR REPLACE devices SET robot_id='B',updated_at=20 WHERE device_id='D'`)
				if got == nil || !strings.Contains(got.Error(), "registry profile write denied") {
					return fmt.Errorf("null device identity conflict escaped: %v", got)
				}
				var n int
				if e := c.QueryRowContext(ctx, `SELECT count(*) FROM devices WHERE device_id IS NULL AND robot_id='B'`).Scan(&n); e != nil || n != 1 {
					return fmt.Errorf("other physical row changed: %d %v", n, e)
				}
				return nil
			})
		})
		if e != nil {
			t.Fatal(e)
		}
	})

	for _, recursive := range []int{0, 1} {
		t.Run(fmt.Sprint(recursive), func(t *testing.T) {
			s, raw := controlledFixture(t, "succeeded", "delivered")
			ctx := context.Background()
			changed, e := controlledBindCurrent(t, s, ctx, testControlledBearer, "B", "OTHER", false, time.UnixMilli(10))
			if e != nil || !changed {
				t.Fatal(changed, e)
			}
			// Normal public operation already rejects this; the regression concerns the
			// narrower SQL grant and must not be presented as a reachable HTTP exploit.
			if changed, e = controlledBindCurrent(t, s, ctx, testControlledBearer, "B", "D", false, time.UnixMilli(11)); changed || !errors.Is(e, ErrRobotBindingConflict) {
				t.Fatal(changed, e)
			}
			snapshot := func(c registrySQL) (string, error) {
				rows, e := c.QueryContext(ctx, `SELECT rowid,device_id,robot_id,device_name,ed25519_public_key,device_x25519_public,token_hash,token_version,status,epoch,paired_at,updated_at FROM devices ORDER BY device_id`)
				if e != nil {
					return "", e
				}
				defer rows.Close()
				var lines []string
				for rows.Next() {
					values := make([]any, 12)
					pointers := make([]any, 12)
					for i := range values {
						pointers[i] = &values[i]
					}
					if e = rows.Scan(pointers...); e != nil {
						return "", e
					}
					lines = append(lines, fmt.Sprintf("%#v", values))
				}
				return strings.Join(lines, "\n"), rows.Err()
			}
			before, e := snapshot(raw)
			if e != nil {
				t.Fatal(e)
			}
			e = s.storage.transaction(ctx, func(c *sql.Conn) error {
				if _, e := c.ExecContext(ctx, fmt.Sprintf("PRAGMA recursive_triggers=%d", recursive)); e != nil {
					return e
				}
				var actual int
				if e := c.QueryRowContext(ctx, `PRAGMA recursive_triggers`).Scan(&actual); e != nil || actual != recursive {
					return fmt.Errorf("recursive trigger setting %d: %v", actual, e)
				}
				return controlledAdminGrant(ctx, c, controlledAdminHash(testControlledBearer), "bind", "B", "D", time.UnixMilli(20), func() error {
					for _, form := range []string{"", "OR REPLACE", "OR IGNORE", "OR ABORT", "OR FAIL", "OR ROLLBACK", "UPSERT"} {
						q := fmt.Sprintf("UPDATE %s devices SET robot_id='B',updated_at=20 WHERE device_id='D'", form)
						if form == "UPSERT" {
							q = `INSERT INTO devices(device_id,robot_id,paired_at,updated_at) VALUES('D','B',1,20) ON CONFLICT(device_id) DO UPDATE SET robot_id='B',updated_at=20`
						}
						_, got := c.ExecContext(ctx, q)
						if got == nil || !strings.Contains(got.Error(), "registry profile write denied") {
							return fmt.Errorf("conflicting %s not exact denial: %v", form, got)
						}
						after, e := snapshot(c)
						if e != nil || after != before {
							return fmt.Errorf("device history changed under %s: %v", form, e)
						}
					}
					return nil
				})
			})
			if e != nil {
				t.Fatal(e)
			}
			after, e := snapshot(raw)
			if e != nil || after != before {
				t.Fatal("device snapshot changed", e)
			}
			// Same-device binding remains a no-op. Unbinding writes NULL, then the
			// released robot can bind to D without removing either existing device.
			if changed, e = controlledBindCurrent(t, s, ctx, testControlledBearer, "B", "OTHER", false, time.UnixMilli(21)); changed || e != nil {
				t.Fatal(changed, e)
			}
			if changed, e = controlledBindCurrent(t, s, ctx, testControlledBearer, "B", "", true, time.UnixMilli(22)); !changed || e != nil {
				t.Fatal(changed, e)
			}
			if changed, e = controlledBindCurrent(t, s, ctx, testControlledBearer, "B", "", true, time.UnixMilli(23)); changed || e != nil {
				t.Fatal(changed, e)
			}
			if changed, e = controlledBindCurrent(t, s, ctx, testControlledBearer, "B", "D", false, time.UnixMilli(24)); !changed || e != nil {
				t.Fatal(changed, e)
			}
			var count int
			if e = raw.QueryRow(`SELECT count(*) FROM devices WHERE device_id IN ('D','OTHER')`).Scan(&count); e != nil || count != 2 {
				t.Fatal(count, e)
			}
			if e = raw.QueryRow(`SELECT count(*) FROM devices WHERE device_id='OTHER' AND robot_id IS NULL`).Scan(&count); e != nil || count != 1 {
				t.Fatal(count, e)
			}
		})
	}
}
