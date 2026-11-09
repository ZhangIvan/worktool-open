package sqlite

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"
)

const ControlledAdminLifecycleVersion = 6003
const controlledLifecycleProfile = "registry-admin-lifecycle-v1"

var (
	ErrAdminLifecycleInput     = errors.New("invalid successor credential")
	ErrAdminLifecycleConflict  = errors.New("successor credential has already been used")
	ErrAdminLifecycleUncertain = errors.New("credential change outcome unconfirmed; authenticate successor then predecessor; do not blindly retry")
)

// BootstrapControlledAdminLifecycle creates only a new dedicated file. It never
// migrates/adopts 6002. Real credentials require separate action-time permission.
func BootstrapControlledAdminLifecycle(ctx context.Context, path, hash string) error {
	return bootstrapControlledAdminProfile(ctx, path, hash, nil, true)
}
func OpenControlledAdminLifecycle(ctx context.Context, path string) (*ControlledAdminRegistry, error) {
	s, e := connect(path)
	if e != nil {
		return nil, e
	}
	if e = s.transaction(ctx, func(c *sql.Conn) error { return verifyControlledAdminLifecycle(ctx, c) }); e != nil {
		s.Close()
		return nil, e
	}
	return &ControlledAdminRegistry{storage: s, lifecycle: true}, nil
}

func controlledLifecycleObjects() []string {
	base := controlledAdminObjects()
	n := len(controlledAdminTables())
	out := append([]string{}, base[:n]...)
	out = append(out, `CREATE TABLE admin_lifecycle_admission (id INTEGER PRIMARY KEY CHECK(id=1), parent INTEGER NOT NULL DEFAULT 1 CHECK(parent=1) REFERENCES registry_empty_parent(id) DEFERRABLE INITIALLY DEFERRED, old_hash TEXT NOT NULL, new_hash TEXT NOT NULL, audit_id INTEGER NOT NULL, at INTEGER NOT NULL)`)
	grant := `EXISTS(SELECT 1 FROM admin_lifecycle_admission a WHERE a.id=1 AND a.parent=1 AND `
	audit := `EXISTS(SELECT 1 FROM audit_log l WHERE l.id=a.audit_id AND l.kind='admin_credential_rotated' AND l.subject='admin' AND l.detail='predecessor revoked; successor activated' AND l.at=a.at)`
	for _, q := range base[n:] {
		switch {
		case strings.HasPrefix(q, "CREATE TRIGGER fence_admission_insert "):
			q = strings.Replace(q, " WHEN ", " WHEN EXISTS(SELECT 1 FROM admin_lifecycle_admission) OR ", 1)
		case strings.HasPrefix(q, "CREATE TRIGGER fence_api_tokens_insert "):
			q = `CREATE TRIGGER fence_api_tokens_insert BEFORE INSERT ON api_tokens WHEN NOT ` + grant + `NEW.token_hash=a.new_hash AND NEW.robot_id='admin' AND NEW.tenant='default' AND NEW.status='active' AND NEW.created_ms=a.at AND NEW.last_used_ms IS NULL AND NOT EXISTS(SELECT 1 FROM api_tokens WHERE token_hash=NEW.token_hash OR rowid=NEW.rowid) AND (SELECT count(*) FROM api_tokens WHERE robot_id='admin' AND status='active')=1 AND EXISTS(SELECT 1 FROM api_tokens WHERE token_hash=a.old_hash AND robot_id='admin' AND status='active') AND ` + audit + `) BEGIN SELECT RAISE(ABORT,'lifecycle insert denied'); END`
		case strings.HasPrefix(q, "CREATE TRIGGER fence_api_tokens_update "):
			q = `CREATE TRIGGER fence_api_tokens_update BEFORE UPDATE ON api_tokens WHEN NOT ` + grant + `OLD.token_hash=a.old_hash AND OLD.robot_id='admin' AND OLD.status='active' AND NEW.status='revoked' AND NEW.token_hash IS OLD.token_hash AND NEW.rowid IS OLD.rowid AND NEW.robot_id IS OLD.robot_id AND NEW.tenant IS OLD.tenant AND NEW.created_ms IS OLD.created_ms AND NEW.last_used_ms IS OLD.last_used_ms AND (SELECT count(*) FROM api_tokens WHERE robot_id='admin' AND status='active')=2 AND EXISTS(SELECT 1 FROM api_tokens WHERE token_hash=a.new_hash AND robot_id='admin' AND status='active') AND ` + audit + `) BEGIN SELECT RAISE(ABORT,'lifecycle revoke denied'); END`
		case strings.HasPrefix(q, "CREATE TRIGGER fence_audit_log_insert "):
			// Keep the entire old guard, adding a single exact lifecycle audit append.
			old := strings.TrimSuffix(strings.TrimPrefix(q, "CREATE TRIGGER fence_audit_log_insert BEFORE INSERT ON audit_log WHEN "), " BEGIN SELECT RAISE(ABORT, 'registry profile write denied'); END")
			q = `CREATE TRIGGER fence_audit_log_insert BEFORE INSERT ON audit_log WHEN (` + old + `) AND NOT ` + grant + `NEW.id=a.audit_id AND NEW.kind='admin_credential_rotated' AND NEW.subject='admin' AND NEW.detail='predecessor revoked; successor activated' AND NEW.at=a.at AND NOT EXISTS(SELECT 1 FROM audit_log WHERE id=NEW.id) AND EXISTS(SELECT 1 FROM api_tokens WHERE token_hash=a.old_hash AND robot_id='admin' AND status='active')) BEGIN SELECT RAISE(ABORT,'lifecycle audit denied'); END`
		}
		out = append(out, q)
	}
	out = append(out, `CREATE TRIGGER fence_lifecycle_insert BEFORE INSERT ON admin_lifecycle_admission WHEN (SELECT foreign_keys FROM pragma_foreign_keys)!=1 OR EXISTS(SELECT 1 FROM admin_lifecycle_admission) OR NEW.old_hash=NEW.new_hash OR length(NEW.new_hash)!=64 OR NEW.new_hash GLOB '*[^0-9a-f]*' OR EXISTS(SELECT 1 FROM registry_admission) OR EXISTS(SELECT 1 FROM api_tokens WHERE token_hash=NEW.new_hash) OR (SELECT count(*) FROM api_tokens WHERE robot_id='admin' AND status='active')!=1 OR NOT EXISTS(SELECT 1 FROM api_tokens WHERE token_hash=NEW.old_hash AND robot_id='admin' AND status='active') OR EXISTS(SELECT 1 FROM audit_log WHERE id=NEW.audit_id) BEGIN SELECT RAISE(ABORT,'lifecycle admission denied'); END`,
		`CREATE TRIGGER fence_lifecycle_update BEFORE UPDATE ON admin_lifecycle_admission BEGIN SELECT RAISE(ABORT,'lifecycle admission immutable'); END`,
		`CREATE TRIGGER fence_lifecycle_delete BEFORE DELETE ON admin_lifecycle_admission WHEN NOT EXISTS(SELECT 1 FROM api_tokens WHERE token_hash=OLD.old_hash AND robot_id='admin' AND status='revoked') OR NOT EXISTS(SELECT 1 FROM api_tokens WHERE token_hash=OLD.new_hash AND robot_id='admin' AND status='active') OR (SELECT count(*) FROM api_tokens WHERE robot_id='admin' AND status='active')!=1 OR NOT EXISTS(SELECT 1 FROM audit_log WHERE id=OLD.audit_id AND kind='admin_credential_rotated' AND subject='admin' AND detail='predecessor revoked; successor activated' AND at=OLD.at) BEGIN SELECT RAISE(ABORT,'incomplete lifecycle change'); END`)
	return out
}
func controlledLifecycleManifest() string {
	return fmt.Sprintf("%x", sha256.Sum256([]byte(strings.Join(controlledLifecycleObjects(), "\n"))))
}

var controlledLifecycleReference struct {
	sync.Once
	schema []string
	err    error
}

func verifyControlledAdminLifecycle(ctx context.Context, c *sql.Conn) error {
	controlledLifecycleReference.Do(func() {
		d, e := sql.Open("sqlite", ":memory:")
		if e != nil {
			controlledLifecycleReference.err = e
			return
		}
		defer d.Close()
		d.SetMaxOpenConns(1)
		for _, q := range controlledLifecycleObjects() {
			if _, e = d.Exec(q); e != nil {
				controlledLifecycleReference.err = e
				return
			}
		}
		conn, e := d.Conn(context.Background())
		if e != nil {
			controlledLifecycleReference.err = e
			return
		}
		defer conn.Close()
		controlledLifecycleReference.schema, controlledLifecycleReference.err = schemaSnapshot(context.Background(), conn)
	})
	if controlledLifecycleReference.err != nil {
		return controlledLifecycleReference.err
	}
	got, e := schemaSnapshot(ctx, c)
	if e != nil {
		return e
	}
	want := controlledLifecycleReference.schema
	if len(got) != len(want) {
		return errors.New("lifecycle schema mismatch")
	}
	for i := range want {
		if got[i] != want[i] {
			return errors.New("lifecycle schema mismatch")
		}
	}
	var p, m string
	var v, app, uv, n int
	if e = c.QueryRowContext(ctx, `SELECT profile,version,manifest FROM registry_profile WHERE id=1`).Scan(&p, &v, &m); e != nil {
		return e
	}
	if p != controlledLifecycleProfile || v != ControlledAdminLifecycleVersion || m != controlledLifecycleManifest() {
		return errors.New("lifecycle profile mismatch; no migration")
	}
	if e = c.QueryRowContext(ctx, `SELECT count(*) FROM schema_migrations WHERE version=6003 AND (SELECT count(*) FROM schema_migrations)=1`).Scan(&n); e != nil || n != 1 {
		return errors.New("lifecycle marker mismatch")
	}
	if e = c.QueryRowContext(ctx, `SELECT (SELECT count(*) FROM registry_admission)+(SELECT count(*) FROM admin_lifecycle_admission)+(SELECT count(*) FROM registry_empty_parent)`).Scan(&n); e != nil || n != 0 {
		return errors.New("lifecycle admission residue")
	}
	if e = c.QueryRowContext(ctx, `SELECT count(*) FROM api_tokens WHERE robot_id='admin' AND status='active'`).Scan(&n); e != nil || n != 1 {
		return errors.New("lifecycle requires exactly one active Admin")
	}
	if e = c.QueryRowContext(ctx, `PRAGMA application_id`).Scan(&app); e != nil {
		return e
	}
	if e = c.QueryRowContext(ctx, `PRAGMA user_version`).Scan(&uv); e != nil {
		return e
	}
	if app != ApplicationID || uv != ControlledAdminLifecycleVersion {
		return errors.New("lifecycle header mismatch")
	}
	return nil
}

// RotateAdminCredential requires possession of BOTH current and successor raw
// credentials before the transaction. There is never a server-generated secret,
// response secret, committed overlap, standalone last-admin revoke, or recovery.
// Revoked hashes remain permanently fenced, preventing resurrection/replay.
func (s *ControlledAdminRegistry) RotateAdminCredential(ctx context.Context, raw, successor string, at time.Time) error {
	if !s.lifecycle {
		return ErrAdminMutationUnauthorized
	}
	if !validLifecycleSuccessor(successor) || successor == raw {
		return ErrAdminLifecycleInput
	}
	oldHash, newHash := controlledAdminHash(raw), controlledAdminHash(successor)
	err := s.authorized(ctx, raw, func(c *sql.Conn, _ string) error {
		var n int
		if e := c.QueryRowContext(ctx, `SELECT count(*) FROM api_tokens WHERE token_hash=?`, newHash).Scan(&n); e != nil {
			return e
		}
		if n != 0 {
			return ErrAdminLifecycleConflict
		}
		adapter := controlledAdminSQL{c}
		id, e := adapter.nextAppendID(ctx, true)
		if e != nil {
			return e
		}
		if _, e = c.ExecContext(ctx, `INSERT INTO admin_lifecycle_admission(id,parent,old_hash,new_hash,audit_id,at) VALUES(1,1,?,?,?,?)`, oldHash, newHash, id, at.UnixMilli()); e != nil {
			return e
		}
		if e = adapter.insertRegistryAudit(ctx, "admin_credential_rotated", "admin", "predecessor revoked; successor activated", at); e != nil {
			return e
		}
		// Explicit rowid prevents REPLACE from deleting another row via an implicit ID.
		var row int64
		if e = c.QueryRowContext(ctx, `SELECT COALESCE(MAX(rowid),0) FROM api_tokens`).Scan(&row); e != nil {
			return e
		}
		if row == int64(^uint64(0)>>1) {
			return ErrAdminLifecycleUncertain
		}
		if _, e = c.ExecContext(ctx, `INSERT INTO api_tokens(rowid,token_hash,robot_id,tenant,status,created_ms) VALUES(?,?,'admin','default','active',?)`, row+1, newHash, at.UnixMilli()); e != nil {
			return e
		}
		result, e := c.ExecContext(ctx, `UPDATE api_tokens SET status='revoked' WHERE token_hash=? AND robot_id='admin' AND status='active'`, oldHash)
		if e = reliableOne(result, e); e != nil {
			return e
		}
		_, e = c.ExecContext(ctx, `DELETE FROM admin_lifecycle_admission WHERE id=1`)
		return e
	})
	// Preserve only known pre-write rejections. Every infrastructure/commit error
	// is conservatively unconfirmed and contains no underlying SQL/secret/path.
	if err == nil || err == ErrAdminMutationUnauthorized || err == ErrAdminLifecycleConflict {
		return err
	}
	return ErrAdminLifecycleUncertain
}

// Canonical HTTP-safe representation is not evidence of entropy. Operators must
// retain an independently generated, high-entropy successor before rotation.
func validLifecycleSuccessor(raw string) bool {
	if len(raw) != 73 || !strings.HasPrefix(raw, "wt_admin_") {
		return false
	}
	for _, ch := range raw[9:] {
		if !(ch >= '0' && ch <= '9') && !(ch >= 'a' && ch <= 'f') {
			return false
		}
	}
	return true
}
