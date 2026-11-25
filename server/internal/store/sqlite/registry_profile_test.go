package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func profileExec(t *testing.T, db *sql.DB, q string, args ...any) {
	t.Helper()
	if _, e := db.Exec(q, args...); e != nil {
		t.Fatal(q, e)
	}
}
func profileRaw(t *testing.T, path string) *sql.DB {
	t.Helper()
	d, e := sql.Open("sqlite", path+"?_pragma=foreign_keys(0)&_pragma=busy_timeout(100)")
	if e != nil {
		t.Fatal(e)
	}
	d.SetMaxOpenConns(1)
	t.Cleanup(func() { d.Close() })
	return d
}
func profileDenied(t *testing.T, e error) {
	t.Helper()
	if e == nil || !strings.Contains(e.Error(), "registry profile write denied") {
		t.Fatalf("wanted semantic RAISE denial, got %v", e)
	}
}
func profileNew(t *testing.T) (*ControlledRegistry, string) {
	t.Helper()
	p := filepath.Join(t.TempDir(), "synthetic.db")
	s, e := CreateControlledRegistry(context.Background(), p)
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { s.Close() })
	return s, p
}

func TestRegistryProfileLifecycle(t *testing.T) {
	ctx := context.Background()
	s, p := profileNew(t)
	if _, e := CreateControlledRegistry(ctx, p); e == nil {
		t.Fatal("adopted existing file")
	}
	if e := s.register(ctx, "no-credential", "stable"); !errors.Is(e, ErrAdminMutationUnauthorized) {
		t.Fatal(e)
	}
	r, e := OpenControlledRegistry(ctx, p)
	if e != nil {
		t.Fatal(e)
	}
	r.Close()
	for _, dsn := range []string{p, p + "?_pragma=foreign_keys(0)", p + "?_pragma=user_version(0)", p + "?_pragma=journal_mode(WAL)"} {
		if d, e := Open(dsn); e == nil {
			d.Close()
			t.Fatal("OFF open admitted", dsn)
		}
	}
	raw := profileRaw(t, p)
	var uv int
	if e = raw.QueryRow("PRAGMA user_version").Scan(&uv); e != nil || uv != Version {
		t.Fatalf("preflight applied caller pragmas %d %v", uv, e)
	}
	for _, path := range []string{p + "?cache=shared", p + "#fragment", ":memory:", "file:" + p} {
		if _, e = OpenControlledRegistry(ctx, path); e == nil {
			t.Fatal("accepted DSN", path)
		}
	}
	empty := filepath.Join(t.TempDir(), "empty.db")
	if e = os.WriteFile(empty, nil, 0600); e != nil {
		t.Fatal(e)
	}
	if _, e = CreateControlledRegistry(ctx, empty); e == nil {
		t.Fatal("adopted empty existing file")
	}
	if _, e = OpenControlledRegistry(ctx, empty); e == nil {
		t.Fatal("accepted missing marker")
	}
}

// Mechanism fixture only: constructs compatible legacy schema and opens actual
// OFF DB methods before installing fences. Production Create never adopts it.
func profileOldFixture(t *testing.T) (*ControlledRegistry, *DB, *sql.Stmt, string) {
	t.Helper()
	ctx := context.Background()
	p := filepath.Join(t.TempDir(), "legacy-mechanism.db")
	old := profileRaw(t, p)
	profileExec(t, old, schema)
	profileExec(t, old, `INSERT INTO devices(device_id,robot_id,paired_at,updated_at) VALUES('D','A',1,1)`)
	profileExec(t, old, `INSERT INTO commands(command_id,target,command_type,payload,state,created_at) VALUES('C','D',1,'{}','LOCAL_SENT',1)`)
	profileExec(t, old, `INSERT INTO api_tokens(token_hash,robot_id,created_ms) VALUES('synthetic-admin','admin',1),('synthetic-B','B',1)`)
	stmt, e := old.Prepare(`UPDATE devices SET robot_id='B' WHERE device_id='D'`)
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { stmt.Close() })
	s, e := connect(p)
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { s.Close() })
	e = s.transaction(ctx, func(c *sql.Conn) error {
		all := objects()
		for _, q := range all[1:5] {
			if _, e := c.ExecContext(ctx, q); e != nil {
				return e
			}
		}
		if _, e := c.ExecContext(ctx, `INSERT INTO registry_profile VALUES(1,?,?,?)`, Profile, Version, manifest()); e != nil {
			return e
		}
		if _, e := c.ExecContext(ctx, `INSERT INTO schema_migrations VALUES(?,1)`, Version); e != nil {
			return e
		}
		for _, q := range all[5:] {
			if _, e := c.ExecContext(ctx, q); e != nil {
				return e
			}
		}
		if _, e := c.ExecContext(ctx, "PRAGMA application_id=1465143857; PRAGMA user_version=6001"); e != nil {
			return e
		}
		return verify(ctx, c)
	})
	if e != nil {
		t.Fatal(e)
	}
	return s, &DB{sql: old}, stmt, p
}

func TestRegistryProfilePreopenedOFFWritersAndReadLimit(t *testing.T) {
	ctx := context.Background()
	s, old, stmt, p := profileOldFixture(t)
	profileDenied(t, old.UpsertDevice(ctx, Device{DeviceID: "D", RobotID: "B"}))
	_, e := old.DeleteDevice(ctx, "D")
	profileDenied(t, e)
	profileDenied(t, old.TouchAPIToken(ctx, "synthetic-B", time.Now()))
	_, e = stmt.Exec()
	profileDenied(t, e)
	for _, q := range []string{
		`UPDATE devices SET robot_id=NULL WHERE device_id='D'`,
		`INSERT OR REPLACE INTO devices(device_id,paired_at,updated_at) VALUES('D',1,1)`,
		`INSERT OR IGNORE INTO devices(device_id,paired_at,updated_at) VALUES('D',1,1)`,
		`INSERT INTO devices(device_id,paired_at,updated_at) VALUES('D',1,1) ON CONFLICT(device_id) DO UPDATE SET robot_id='B'`,
		`UPDATE commands SET state='FAILED' WHERE command_id='C'`,
		`INSERT INTO outbox(kind,payload,created_at,updated_at) VALUES('exec_result','{}',1,1)`,
		`INSERT INTO inbound_events VALUES('D','E','digest','',1)`,
		`INSERT INTO audit_log(kind,at) VALUES('legacy',1)`,
		`INSERT INTO robot_registry_candidate VALUES('legacy',1)`,
		`UPDATE schema_migrations SET version=5`,
	} {
		_, e = old.Exec(ctx, q)
		profileDenied(t, e)
	}
	tx, e := old.Tx(ctx)
	if e != nil {
		t.Fatal(e)
	}
	_, e = tx.Exec(`DELETE FROM commands WHERE command_id='C'`)
	profileDenied(t, e)
	tx.Rollback()
	_, e = old.QueryDump(ctx, `UPDATE devices SET robot_id='B' WHERE device_id='D' RETURNING device_id`)
	profileDenied(t, e)
	// Exact legacy target-only SQL remains readable, despite token touch denial.
	rows, e := old.QueryDump(ctx, `SELECT command_id,payload FROM commands WHERE target='D'`)
	if e != nil || len(rows) != 1 {
		t.Fatalf("expected documented read exposure %v %v", rows, e)
	}
	t.Log("RED LIMIT: preopened OFF SELECT still reads target D history; DML fence is not identity/read isolation")
	if e = s.register(ctx, "synthetic-admin", "registered"); e != nil {
		t.Fatal(e)
	}
	if e = s.register(ctx, "synthetic-B", "denied"); !errors.Is(e, ErrAdminMutationUnauthorized) {
		t.Fatal(e)
	}
	if e = s.register(ctx, "synthetic-admin", "A"); !errors.Is(e, ErrRobotBindingConflict) {
		t.Fatal(e)
	}
	r, e := OpenControlledRegistry(ctx, p)
	if e != nil {
		t.Fatal(e)
	}
	r.Close()
}

func TestRegistryProfileDeferredCleanupAndSavepoints(t *testing.T) {
	ctx := context.Background()
	s, p := profileNew(t)
	e := s.transaction(ctx, func(c *sql.Conn) error {
		_, e := c.ExecContext(ctx, `INSERT INTO registry_admission VALUES(1,1); INSERT INTO robot_registry_candidate VALUES('uncommitted',1)`)
		return e
	})
	if e == nil || !strings.Contains(e.Error(), "FOREIGN KEY") {
		t.Fatalf("omitted cleanup must fail COMMIT: %v", e)
	}
	raw := profileRaw(t, p)
	var n int
	if e = raw.QueryRow(`SELECT (SELECT count(*) FROM registry_admission)+(SELECT count(*) FROM robot_registry_candidate)`).Scan(&n); e != nil || n != 0 {
		t.Fatalf("failed commit persisted %d %v", n, e)
	}
	e = s.transaction(ctx, func(c *sql.Conn) error {
		_, e := c.ExecContext(ctx, `INSERT INTO registry_admission VALUES(1,1); SAVEPOINT inner_write; INSERT INTO robot_registry_candidate VALUES('rolled-back',1); ROLLBACK TO inner_write; RELEASE inner_write; DELETE FROM registry_admission`)
		return e
	})
	if e != nil {
		t.Fatal(e)
	}
	// Each operation replaces its physical connection and must reenable FK.
	for i := 0; i < 3; i++ {
		if e = s.transaction(ctx, func(c *sql.Conn) error { return verify(ctx, c) }); e != nil {
			t.Fatal(e)
		}
	}
	e = s.transaction(ctx, func(c *sql.Conn) error {
		_, e := c.ExecContext(ctx, `INSERT INTO registry_admission VALUES(1,1); UPDATE schema_migrations SET version=5`)
		return e
	})
	profileDenied(t, e)
	e = s.transaction(ctx, func(c *sql.Conn) error {
		_, e := c.ExecContext(ctx, `INSERT INTO registry_empty_parent VALUES(1)`)
		return e
	})
	profileDenied(t, e)
}

func TestRegistryProfileTamperFailClosed(t *testing.T) {
	for _, q := range []string{
		`CREATE TABLE unexpected(x)`,
		`CREATE TRIGGER unexpected AFTER INSERT ON robot_registry_candidate BEGIN SELECT 1; END`,
		`DROP TRIGGER fence_devices_insert`,
		`PRAGMA user_version=0`,
		`PRAGMA application_id=0`,
		`DROP TRIGGER fence_registry_profile_update; UPDATE registry_profile SET profile='other'`,
		`DROP TRIGGER fence_admission_insert; INSERT INTO registry_admission VALUES(1,1); CREATE TRIGGER fence_admission_insert BEFORE INSERT ON registry_admission WHEN (SELECT foreign_keys FROM pragma_foreign_keys) != 1 BEGIN SELECT RAISE(ABORT, 'registry admission requires foreign_keys'); END`,
	} {
		// 子测试名不得直接用 SQL 全文：t.TempDir() 以测试名作目录名，超过文件系统 255 字节
		// 上限即 ENAMETOOLONG（Linux 含 CI ubuntu 必败；2026-11-25 按 CI 口径 `go test -race`
		// 实证，此前被误记为「Linux 下不稳定」）。取首个分号前的语句前缀作名（≤64 字节）。
		name := q
		if len(name) > 64 {
			if i := strings.IndexByte(name, ';'); i > 0 && i <= 64 {
				name = name[:i]
			} else {
				name = name[:64]
			}
		}
		t.Run(name, func(t *testing.T) {
			_, p := profileNew(t)
			raw := profileRaw(t, p)
			profileExec(t, raw, q)
			if s, e := OpenControlledRegistry(context.Background(), p); e == nil {
				s.Close()
				t.Fatal("accepted tamper")
			}
			if s, e := Open(p); e == nil {
				s.Close()
				t.Fatal("OFF accepted tamper")
			}
		})
	}
}

func TestRegistryProfileTwoHandles(t *testing.T) {
	ctx := context.Background()
	s, p := profileNew(t)
	other, e := OpenControlledRegistry(ctx, p)
	if e != nil {
		t.Fatal(e)
	}
	defer other.Close()
	raw := profileRaw(t, p)
	e = s.transaction(ctx, func(c *sql.Conn) error {
		if _, e := c.ExecContext(ctx, `INSERT INTO registry_admission VALUES(1,1)`); e != nil {
			return e
		}
		_, e := raw.Exec(`INSERT INTO robot_registry_candidate VALUES('borrow',1)`)
		if e == nil {
			t.Fatal("borrowed uncommitted admission")
		}
		t.Logf("contention only, NOT semantic denial: %v", e)
		_, e = c.ExecContext(ctx, `DELETE FROM registry_admission`)
		return e
	})
	if e != nil {
		t.Fatal(e)
	}
	_, e = raw.Exec(`INSERT INTO robot_registry_candidate VALUES('after',1)`)
	profileDenied(t, e)
	if e = other.transaction(ctx, func(c *sql.Conn) error { return verify(ctx, c) }); e != nil {
		t.Fatal(e)
	}
}

func TestRegistryProfileOldReadUpgradeAndSharedCache(t *testing.T) {
	ctx := context.Background()
	s, old, _, p := profileOldFixture(t)
	tx, e := old.sql.Begin()
	if e != nil {
		t.Fatal(e)
	}
	var n int
	if e = tx.QueryRow(`SELECT count(*) FROM commands WHERE target='D'`).Scan(&n); e != nil || n != 1 {
		t.Fatal(n, e)
	}
	_, e = tx.Exec(`UPDATE devices SET robot_id='B' WHERE device_id='D'`)
	profileDenied(t, e)
	tx.Rollback()
	// A physical connection opened with shared-cache/read_uncommitted can still
	// SELECT committed history. This is a recorded red boundary, not isolation.
	dsn, e := pathDSN(p)
	if e != nil {
		t.Fatal(e)
	}
	shared, e := sql.Open("sqlite", dsn+"?cache=shared&_pragma=read_uncommitted(1)&_pragma=foreign_keys(0)")
	if e != nil {
		t.Fatal(e)
	}
	defer shared.Close()
	shared.SetMaxOpenConns(1)
	if e = shared.QueryRow(`SELECT count(*) FROM commands WHERE target='D'`).Scan(&n); e != nil || n != 1 {
		t.Fatal(n, e)
	}
	_, e = shared.Exec(`UPDATE devices SET robot_id='B' WHERE device_id='D'`)
	profileDenied(t, e)
	if e = s.register(ctx, "synthetic-admin", "after-read"); e != nil {
		t.Fatal(e)
	}
	// No-op row operations do not execute row triggers and are not refusal evidence.
	res, e := old.sql.Exec(`DELETE FROM devices WHERE device_id='nonexistent'`)
	if e != nil {
		t.Fatal(e)
	}
	affected, e := res.RowsAffected()
	if e != nil || affected != 0 {
		t.Fatal(affected, e)
	}
	t.Log("No-op DELETE affects zero rows; not a semantic rejection. Shared-cache SELECT remains readable.")
}

func TestRegistryProfileForeignKeyOffConnectionRejected(t *testing.T) {
	_, p := profileNew(t)
	raw := profileRaw(t, p)
	_, direct := raw.Exec(`INSERT INTO registry_admission VALUES(1,1)`)
	if direct == nil || !strings.Contains(direct.Error(), "registry admission requires foreign_keys") {
		t.Fatalf("FK OFF direct admission not rejected: %v", direct)
	}
	var count int
	if e := raw.QueryRow(`SELECT count(*) FROM registry_admission`).Scan(&count); e != nil || count != 0 {
		t.Fatal(count, e)
	}
	_, direct = raw.Exec(`INSERT INTO robot_registry_candidate VALUES('forged',1)`)
	profileDenied(t, direct)
	// Deliberately broken internal assembly must fail before BEGIN/admission.
	broken := &ControlledRegistry{db: raw}
	e := broken.transaction(context.Background(), func(*sql.Conn) error { t.Fatal("FK OFF reached transaction body"); return nil })
	if e == nil || !strings.Contains(e.Error(), "foreign_keys") {
		t.Fatal(e)
	}
}

func TestRegistryProfileCancellationRollback(t *testing.T) {
	s, p := profileNew(t)
	ctx, cancel := context.WithCancel(context.Background())
	e := s.transaction(ctx, func(c *sql.Conn) error {
		if _, e := c.ExecContext(ctx, `INSERT INTO registry_admission VALUES(1,1); INSERT INTO robot_registry_candidate VALUES('cancelled',1); DELETE FROM registry_admission`); e != nil {
			return e
		}
		cancel()
		return nil
	})
	if e == nil {
		t.Fatal("cancelled commit unexpectedly succeeded")
	}
	r, e := OpenControlledRegistry(context.Background(), p)
	if e != nil {
		t.Fatal(e)
	}
	r.Close()
	raw := profileRaw(t, p)
	var n int
	if e = raw.QueryRow(`SELECT count(*) FROM robot_registry_candidate`).Scan(&n); e != nil || n != 0 {
		t.Fatal(n, e)
	}
}

func TestRegistryProfileCrashHelper(t *testing.T) {
	p := os.Getenv("WT_SYNTHETIC_PROFILE_CRASH_PATH")
	if p == "" {
		return
	}
	d, e := sql.Open("sqlite", p+"?_pragma=foreign_keys(1)")
	if e != nil {
		os.Exit(80)
	}
	d.SetMaxOpenConns(1)
	steps := []string{`BEGIN IMMEDIATE; INSERT INTO registry_admission VALUES(1,1)`, `INSERT INTO robot_registry_candidate VALUES('crash',1)`, `DELETE FROM registry_admission`, `COMMIT`}
	stage := os.Getenv("WT_SYNTHETIC_PROFILE_CRASH_STAGE")
	for i, q := range steps {
		if _, e = d.Exec(q); e != nil {
			os.Exit(81)
		}
		if stage == []string{"admission", "dml", "cleanup", "committed"}[i] {
			os.Exit(73)
		}
	}
	os.Exit(82)
}

func TestRegistryProfileRivalHelper(t *testing.T) {
	p := os.Getenv("WT_SYNTHETIC_PROFILE_RIVAL_PATH")
	if p == "" {
		return
	}
	d, e := sql.Open("sqlite", p+"?_pragma=foreign_keys(0)&_pragma=busy_timeout(100)")
	if e != nil {
		os.Exit(80)
	}
	_, e = d.Exec(`INSERT INTO robot_registry_candidate VALUES('rival',1)`)
	if e != nil && strings.Contains(e.Error(), "registry profile write denied") {
		os.Exit(75)
	}
	if e != nil && strings.Contains(e.Error(), "SQLITE_BUSY") {
		os.Exit(74)
	}
	os.Exit(81)
}

func TestRegistryProfileInitHelper(t *testing.T) {
	p := os.Getenv("WT_SYNTHETIC_PROFILE_INIT_PATH")
	if p == "" {
		return
	}
	s, e := CreateControlledRegistry(context.Background(), p)
	if errors.Is(e, os.ErrExist) {
		os.Exit(77)
	}
	if e != nil {
		os.Exit(81)
	}
	if e = s.Close(); e != nil {
		os.Exit(82)
	}
	os.Exit(76)
}
func TestRegistryProfileTwoProcessInitialization(t *testing.T) {
	p := filepath.Join(t.TempDir(), "init-competition.db")
	var children []*exec.Cmd
	for i := 0; i < 2; i++ {
		cmd := exec.Command(os.Args[0], "-test.run=^TestRegistryProfileInitHelper$")
		cmd.Env = append(os.Environ(), "WT_SYNTHETIC_PROFILE_INIT_PATH="+p)
		if e := cmd.Start(); e != nil {
			for _, started := range children {
				started.Wait()
			}
			t.Fatal(e)
		}
		children = append(children, cmd)
	}
	counts := map[int]int{}
	for _, cmd := range children {
		e := cmd.Wait()
		var result *exec.ExitError
		if !errors.As(e, &result) {
			t.Fatalf("unexpected child outcome: %v", e)
		}
		counts[result.ExitCode()]++
		t.Logf("init child PID=%d exited=%v code=%d", cmd.Process.Pid, cmd.ProcessState.Exited(), result.ExitCode())
	}
	if counts[76] != 1 || counts[77] != 1 {
		t.Fatal("expected one creator, one O_EXCL refusal", counts)
	}
	s, e := OpenControlledRegistry(context.Background(), p)
	if e != nil {
		t.Fatal(e)
	}
	s.Close()
}

func TestRegistryProfileTwoProcesses(t *testing.T) {
	s, p := profileNew(t)
	rival := func(want int) {
		cmd := exec.Command(os.Args[0], "-test.run=^TestRegistryProfileRivalHelper$")
		cmd.Env = append(os.Environ(), "WT_SYNTHETIC_PROFILE_RIVAL_PATH="+p)
		e := cmd.Run()
		var result *exec.ExitError
		if !errors.As(e, &result) || result.ExitCode() != want {
			t.Fatalf("rival wanted %d got %v", want, e)
		}
		t.Logf("synthetic rival PID=%d exited=%v code=%d (74=contention only;75=RAISE rejection)", cmd.Process.Pid, cmd.ProcessState.Exited(), want)
	}
	e := s.transaction(context.Background(), func(c *sql.Conn) error {
		if _, e := c.ExecContext(context.Background(), `INSERT INTO registry_admission VALUES(1,1)`); e != nil {
			return e
		}
		rival(74)
		_, e := c.ExecContext(context.Background(), `DELETE FROM registry_admission`)
		return e
	})
	if e != nil {
		t.Fatal(e)
	}
	rival(75)
}

func TestRegistryProfileSamePhysicalRollbackProbe(t *testing.T) {
	_, p := profileNew(t)
	dsn, e := pathDSN(p)
	if e != nil {
		t.Fatal(e)
	}
	d, e := sql.Open("sqlite", dsn+"?mode=rw&_pragma=foreign_keys(1)")
	if e != nil {
		t.Fatal(e)
	}
	defer d.Close()
	c, e := d.Conn(context.Background())
	if e != nil {
		t.Fatal(e)
	}
	defer c.Close()
	if _, e = c.ExecContext(context.Background(), `BEGIN IMMEDIATE; INSERT INTO registry_admission VALUES(1,1)`); e != nil {
		t.Fatal(e)
	}
	if _, e = c.ExecContext(context.Background(), `COMMIT`); e == nil || !strings.Contains(e.Error(), "FOREIGN KEY") {
		t.Fatal(e)
	}
	if _, e = c.ExecContext(context.Background(), `ROLLBACK`); e != nil {
		t.Fatal(e)
	}
	if _, e = c.ExecContext(context.Background(), `BEGIN IMMEDIATE`); e != nil {
		t.Fatal(e)
	}
	if e = verify(context.Background(), c); e != nil {
		t.Fatal(e)
	}
	if _, e = c.ExecContext(context.Background(), `COMMIT`); e != nil {
		t.Fatal(e)
	}
	t.Log("Same physical connection recovers after explicit ROLLBACK; production still retires each operation connection")
}
func TestRegistryProfileCrashNodes(t *testing.T) {
	for _, stage := range []string{"admission", "dml", "cleanup", "committed"} {
		t.Run(stage, func(t *testing.T) {
			_, p := profileNew(t)
			cmd := exec.Command(os.Args[0], "-test.run=^TestRegistryProfileCrashHelper$")
			cmd.Env = append(os.Environ(), "WT_SYNTHETIC_PROFILE_CRASH_PATH="+p, "WT_SYNTHETIC_PROFILE_CRASH_STAGE="+stage)
			e := cmd.Run()
			if cmd.Process != nil {
				t.Logf("synthetic crash child PID=%d; exited=%v", cmd.Process.Pid, cmd.ProcessState != nil && cmd.ProcessState.Exited())
			}
			var exit *exec.ExitError
			if !errors.As(e, &exit) || exit.ExitCode() != 73 {
				t.Fatalf("child did not reach crash node: %v", e)
			}
			s, e := OpenControlledRegistry(context.Background(), p)
			if e != nil {
				t.Fatal(e)
			}
			s.Close()
			r := profileRaw(t, p)
			var n int
			if e = r.QueryRow(`SELECT count(*) FROM registry_admission`).Scan(&n); e != nil || n != 0 {
				t.Fatal(n, e)
			}
			if e = r.QueryRow(`SELECT count(*) FROM robot_registry_candidate`).Scan(&n); e != nil {
				t.Fatal(e)
			}
			want := 0
			if stage == "committed" {
				want = 1
			}
			if n != want {
				t.Fatalf("got %d want %d", n, want)
			}
		})
	}
}
