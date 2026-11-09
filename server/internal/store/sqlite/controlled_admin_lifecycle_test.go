package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const lifecycleOld = "wt_admin_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
const lifecycleNew = "wt_admin_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

func lifecycleFixture(t *testing.T) (*ControlledAdminRegistry, string) {
	t.Helper()
	p := filepath.Join(t.TempDir(), "synthetic-lifecycle.db")
	if e := BootstrapControlledAdminLifecycle(context.Background(), p, controlledAdminHash(lifecycleOld)); e != nil {
		t.Fatal(e)
	}
	s, e := OpenControlledAdminLifecycle(context.Background(), p)
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { s.Close() })
	return s, p
}
func TestAdminLifecycleAtomicRotation(t *testing.T) {
	s, p := lifecycleFixture(t)
	ctx := context.Background()
	if old, e := OpenControlledAdminRegistry(ctx, p); e == nil {
		old.Close()
		t.Fatal("6002 adopted6003")
	}
	if e := s.RotateAdminCredential(ctx, lifecycleOld, lifecycleNew, time.UnixMilli(17)); e != nil {
		t.Fatal(e)
	}
	if e := s.AuthenticateAdmin(ctx, lifecycleNew); e != nil {
		t.Fatal(e)
	}
	for _, e := range []error{s.AuthenticateAdmin(ctx, lifecycleOld), s.Register(ctx, lifecycleOld, "stale", time.Now()), s.RotateAdminCredential(ctx, lifecycleOld, lifecycleNew, time.Now())} {
		if !errors.Is(e, ErrAdminMutationUnauthorized) {
			t.Fatal(e)
		}
	}
	if e := s.RotateAdminCredential(ctx, lifecycleNew, lifecycleOld, time.Now()); e != ErrAdminLifecycleConflict {
		t.Fatal(e)
	}
	if e := s.Register(ctx, lifecycleNew, "successor-owned", time.Now()); e != nil {
		t.Fatal(e)
	}
	if e := s.storage.transaction(ctx, func(c *sql.Conn) error {
		var active, revoked, audits int
		if e := c.QueryRowContext(ctx, `SELECT count(*) FROM api_tokens WHERE status='active'`).Scan(&active); e != nil {
			return e
		}
		if e := c.QueryRowContext(ctx, `SELECT count(*) FROM api_tokens WHERE status='revoked'`).Scan(&revoked); e != nil {
			return e
		}
		if e := c.QueryRowContext(ctx, `SELECT count(*) FROM audit_log WHERE kind='admin_credential_rotated' AND detail='predecessor revoked; successor activated'`).Scan(&audits); e != nil {
			return e
		}
		if active != 1 || revoked != 1 || audits != 1 {
			t.Fatalf("counts %d %d %d", active, revoked, audits)
		}
		return nil
	}); e != nil {
		t.Fatal(e)
	}
	reopened, e := OpenControlledAdminLifecycle(ctx, p)
	if e != nil {
		t.Fatal(e)
	}
	defer reopened.Close()
	if e = reopened.AuthenticateAdmin(ctx, lifecycleNew); e != nil {
		t.Fatal(e)
	}
}
func TestAdminLifecycleRejectInvalidAndOldProfile(t *testing.T) {
	s, _ := lifecycleFixture(t)
	ctx := context.Background()
	for _, raw := range []string{"", "short", lifecycleOld, strings.Repeat("x", 4097), strings.Repeat("x", 40) + " "} {
		if e := s.RotateAdminCredential(ctx, lifecycleOld, raw, time.Now()); e != ErrAdminLifecycleInput {
			t.Fatal(e)
		}
	}
	old, _ := controlledFixture(t, "SENT", "pending")
	if e := old.RotateAdminCredential(ctx, testControlledBearer, lifecycleNew, time.Now()); e != ErrAdminMutationUnauthorized {
		t.Fatal(e)
	}
	if e := s.AuthenticateAdmin(ctx, lifecycleOld); e != nil {
		t.Fatal(e)
	}
}
func TestAdminLifecycleFences(t *testing.T) {
	s, _ := lifecycleFixture(t)
	ctx := context.Background()
	for _, query := range []string{
		`UPDATE api_tokens SET status='revoked'`,
		`DELETE FROM api_tokens`,
		`INSERT INTO api_tokens(token_hash,robot_id,created_ms) VALUES('forged','admin',1)`,
		`UPDATE audit_log SET detail='forged'`,
		`DELETE FROM audit_log`,
		`INSERT INTO audit_log(kind,subject,detail,at) VALUES('admin_credential_rotated','admin','predecessor revoked; successor activated',1)`,
	} {
		if e := s.storage.transaction(ctx, func(c *sql.Conn) error { _, e := c.ExecContext(ctx, query); return e }); e == nil {
			t.Fatal("fence allowed", query)
		}
	}
	// Admission cannot disappear before full state+audit, or survive COMMIT.
	for _, finish := range []string{`DELETE FROM admin_lifecycle_admission`, ``} {
		e := s.storage.transaction(ctx, func(c *sql.Conn) error {
			if _, e := c.ExecContext(ctx, `INSERT INTO admin_lifecycle_admission(id,parent,old_hash,new_hash,audit_id,at) VALUES(1,1,?,?,2,1)`, controlledAdminHash(lifecycleOld), controlledAdminHash(lifecycleNew)); e != nil {
				return e
			}
			if finish != "" {
				_, e := c.ExecContext(ctx, finish)
				return e
			}
			return nil
		})
		if e == nil {
			t.Fatal("partial admission committed")
		}
	}
	if e := s.AuthenticateAdmin(ctx, lifecycleOld); e != nil {
		t.Fatal(e)
	}
}
func TestAdminLifecycleRollbackOnAuditIDExhaustion(t *testing.T) {
	s, _ := lifecycleFixture(t)
	ctx := context.Background()
	// sqlite_sequence is not an authority grant. Exhaustion must fail closed.
	if _, e := s.storage.db.Exec(`UPDATE sqlite_sequence SET seq=9223372036854775807 WHERE name='audit_log'`); e != nil {
		t.Fatal(e)
	}
	if e := s.RotateAdminCredential(ctx, lifecycleOld, lifecycleNew, time.Now()); e != ErrAdminLifecycleUncertain {
		t.Fatal(e)
	}
	if e := s.AuthenticateAdmin(ctx, lifecycleOld); e != nil {
		t.Fatal(e)
	}
	if e := s.AuthenticateAdmin(ctx, lifecycleNew); e != ErrAdminMutationUnauthorized {
		t.Fatal(e)
	}
}
func TestAdminLifecycleTwoHandlesStaleRequest(t *testing.T) {
	s, p := lifecycleFixture(t)
	ctx := context.Background()
	second, e := OpenControlledAdminLifecycle(ctx, p)
	if e != nil {
		t.Fatal(e)
	}
	defer second.Close()
	if e = second.AuthenticateAdmin(ctx, lifecycleOld); e != nil {
		t.Fatal(e)
	}
	if e = s.RotateAdminCredential(ctx, lifecycleOld, lifecycleNew, time.Now()); e != nil {
		t.Fatal(e)
	}
	if e = second.RotateAdminCredential(ctx, lifecycleOld, "wt_admin_cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc", time.Now()); e != ErrAdminMutationUnauthorized {
		t.Fatal(e)
	}
	if e = second.AuthenticateAdmin(ctx, lifecycleNew); e != nil {
		t.Fatal(e)
	}
}

func TestAdminLifecycleRejectHeaderUnsafeSuccessor(t *testing.T) {
	for _, raw := range []string{strings.Repeat("x", 32) + "\x00", strings.Repeat("x", 32) + "\x7f", strings.Repeat("x", 32) + "汉", strings.Repeat("x", 32) + "\x01"} {
		t.Run(fmt.Sprintf("last-%x", []byte(raw[32:])), func(t *testing.T) {
			s, _ := lifecycleFixture(t)
			if e := s.RotateAdminCredential(context.Background(), lifecycleOld, raw, time.Now()); e != ErrAdminLifecycleInput {
				t.Fatalf("unsafe successor accepted or wrong error: %v", e)
			}
		})
	}
}
func TestAdminLifecycleRejectAdmissionReplace(t *testing.T) {
	s, _ := lifecycleFixture(t)
	ctx := context.Background()
	rollback := errors.New("intentional synthetic rollback")
	e := s.storage.transaction(ctx, func(c *sql.Conn) error {
		query := `INSERT INTO admin_lifecycle_admission(id,parent,old_hash,new_hash,audit_id,at) VALUES(1,1,?,?,2,1)`
		if _, e := c.ExecContext(ctx, query, controlledAdminHash(lifecycleOld), controlledAdminHash(lifecycleNew)); e != nil {
			return e
		}
		if _, e := c.ExecContext(ctx, strings.Replace(query, "INSERT INTO", "INSERT OR REPLACE INTO", 1), controlledAdminHash(lifecycleOld), controlledAdminHash(lifecycleNew)); e == nil {
			t.Error("existing lifecycle grant replaced")
		}
		return rollback
	})
	if !errors.Is(e, rollback) {
		t.Fatal(e)
	}
}

func TestAdminLifecycleConcurrentReplacement(t *testing.T) {
	s, p := lifecycleFixture(t)
	ctx := context.Background()
	other, e := OpenControlledAdminLifecycle(ctx, p)
	if e != nil {
		t.Fatal(e)
	}
	defer other.Close()
	ready := make(chan struct{}, 2)
	start := make(chan struct{})
	done := make(chan error, 2)
	next := []string{lifecycleNew, "wt_admin_" + strings.Repeat("c", 64)}
	for i, db := range []*ControlledAdminRegistry{s, other} {
		go func(db *ControlledAdminRegistry, successor string) {
			ready <- struct{}{}
			<-start
			done <- db.RotateAdminCredential(ctx, lifecycleOld, successor, time.UnixMilli(44))
		}(db, next[i])
	}
	<-ready
	<-ready
	close(start)
	results := []error{<-done, <-done}
	success, denied := 0, 0
	for _, e := range results {
		if e == nil {
			success++
		} else if e == ErrAdminMutationUnauthorized {
			denied++
		} else {
			t.Fatalf("unexpected competing result %v", e)
		}
	}
	if success != 1 || denied != 1 {
		t.Fatalf("success=%d denied=%d", success, denied)
	}
	active := 0
	for _, raw := range next {
		if s.AuthenticateAdmin(ctx, raw) == nil {
			active++
		}
	}
	if active != 1 {
		t.Fatal("not exactly one successor")
	}
	if e = s.AuthenticateAdmin(ctx, lifecycleOld); e != ErrAdminMutationUnauthorized {
		t.Fatal(e)
	}
}
func TestAdminLifecycleLostResponseReadOnlyResolution(t *testing.T) {
	s, p := lifecycleFixture(t)
	ctx := context.Background()
	// Simulate caller never observing the successful operation's return value.
	_ = s.RotateAdminCredential(ctx, lifecycleOld, lifecycleNew, time.UnixMilli(45))
	fresh, e := OpenControlledAdminLifecycle(ctx, p)
	if e != nil {
		t.Fatal(e)
	}
	defer fresh.Close()
	if e = fresh.AuthenticateAdmin(ctx, lifecycleNew); e != nil {
		t.Fatal(e)
	}
	if e = fresh.AuthenticateAdmin(ctx, lifecycleOld); e != ErrAdminMutationUnauthorized {
		t.Fatal(e)
	}
	var n int
	if e = s.storage.db.QueryRow(`SELECT count(*) FROM audit_log WHERE kind='admin_credential_rotated'`).Scan(&n); e != nil || n != 1 {
		t.Fatalf("read-only resolution duplicated changes: %d %v", n, e)
	}
}
func TestAdminLifecycleInjectedWriteFailureRollback(t *testing.T) {
	for _, target := range []struct{ name, event, table string }{{"audit", "INSERT", "audit_log"}, {"successor", "INSERT", "api_tokens"}, {"revoke", "UPDATE", "api_tokens"}, {"cleanup", "DELETE", "admin_lifecycle_admission"}} {
		for _, action := range []string{"IGNORE", "ABORT, 'synthetic-driver-detail-must-not-escape'"} {
			t.Run(target.name+action[:5], func(t *testing.T) {
				s, _ := lifecycleFixture(t)
				ctx := context.Background()
				// A test-only TEMP trigger on this explicitly retained physical connection
				// simulates driver-side failure/ignored writes without weakening main fences.
				s.storage.db.SetMaxIdleConns(1)
				q := `CREATE TEMP TRIGGER synthetic_fault BEFORE ` + target.event + ` ON main.` + target.table + ` BEGIN SELECT RAISE(` + action + `); END`
				if _, e := s.storage.db.Exec(q); e != nil {
					t.Fatal(e)
				}
				if e := s.RotateAdminCredential(ctx, lifecycleOld, lifecycleNew, time.Now()); e != ErrAdminLifecycleUncertain {
					t.Fatalf("unredacted/unexpected error %v", e)
				}
				if e := s.AuthenticateAdmin(ctx, lifecycleOld); e != nil {
					t.Fatal("old authority lost", e)
				}
				if e := s.AuthenticateAdmin(ctx, lifecycleNew); e != ErrAdminMutationUnauthorized {
					t.Fatal("successor acquired authority", e)
				}
				var count int
				if e := s.storage.db.QueryRow(`SELECT count(*) FROM audit_log WHERE kind='admin_credential_rotated'`).Scan(&count); e != nil || count != 0 {
					t.Fatalf("partial audit %d %v", count, e)
				}
			})
		}
	}
}
func TestAdminLifecycleTokenIdentityFences(t *testing.T) {
	s, _ := lifecycleFixture(t)
	ctx := context.Background()
	rollback := errors.New("intentional synthetic rollback")
	e := s.storage.transaction(ctx, func(c *sql.Conn) error {
		if _, e := c.ExecContext(ctx, `INSERT INTO admin_lifecycle_admission(id,parent,old_hash,new_hash,audit_id,at) VALUES(1,1,?,?,2,1)`, controlledAdminHash(lifecycleOld), controlledAdminHash(lifecycleNew)); e != nil {
			return e
		}
		// No audit: successor cannot be inserted and predecessor cannot be revoked.
		if _, e := c.ExecContext(ctx, `INSERT INTO api_tokens(rowid,token_hash,robot_id,created_ms) VALUES(2,?,'admin',1)`, controlledAdminHash(lifecycleNew)); e == nil {
			t.Error("unaudited insert")
		}
		if e := (controlledAdminSQL{c}).insertRegistryAudit(ctx, "admin_credential_rotated", "admin", "predecessor revoked; successor activated", time.UnixMilli(1)); e != nil {
			return e
		}
		for _, column := range []string{"rowid", "oid", "_rowid_"} {
			if _, e := c.ExecContext(ctx, `INSERT OR REPLACE INTO api_tokens(`+column+`,token_hash,robot_id,created_ms) VALUES(1,?,'admin',1)`, controlledAdminHash(lifecycleNew)); e == nil {
				t.Error("replace identity", column)
			}
		}
		if _, e := c.ExecContext(ctx, `INSERT INTO api_tokens(rowid,token_hash,robot_id,created_ms) VALUES(2,?,'admin',1)`, controlledAdminHash(lifecycleNew)); e != nil {
			return e
		}
		for _, change := range []string{"rowid=9", "oid=9", "_rowid_=9", "tenant='changed'", "created_ms=99", "last_used_ms=99", "robot_id='approver'"} {
			if _, e := c.ExecContext(ctx, `UPDATE api_tokens SET status='revoked',`+change+` WHERE token_hash=?`, controlledAdminHash(lifecycleOld)); e == nil {
				t.Error("changed token identity", change)
			}
		}
		return rollback
	})
	if !errors.Is(e, rollback) {
		t.Fatal(e)
	}
	if e = s.AuthenticateAdmin(ctx, lifecycleOld); e != nil {
		t.Fatal(e)
	}
}

func TestAdminLifecycleRejectCrossAdmission(t *testing.T) {
	s, _ := lifecycleFixture(t)
	ctx := context.Background()
	rollback := errors.New("intentional synthetic rollback")
	e := s.storage.transaction(ctx, func(c *sql.Conn) error {
		if _, e := c.ExecContext(ctx, `INSERT INTO admin_lifecycle_admission(id,parent,old_hash,new_hash,audit_id,at) VALUES(1,1,?,?,2,1)`, controlledAdminHash(lifecycleOld), controlledAdminHash(lifecycleNew)); e != nil {
			return e
		}
		if _, e := c.ExecContext(ctx, `INSERT INTO registry_admission(id,parent,op,robot,device,admin_hash,at) VALUES(1,1,'register','mixed','',?,1)`, controlledAdminHash(lifecycleOld)); e == nil {
			t.Error("registry grant admitted during credential rotation")
		}
		return rollback
	})
	if !errors.Is(e, rollback) {
		t.Fatal(e)
	}
}
