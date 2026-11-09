// Controlled registry initialization is an isolated registration-only profile.
// It does not adopt legacy databases, create credentials, pair devices, or serve traffic.
// DML fences are not a confidentiality boundary against other file readers or
// arbitrary SQL/DDL by a hostile file owner. Mixed-version serving is unsupported.
package sqlite

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"database/sql/driver"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	_ "modernc.org/sqlite"
)

const Version = 6001
const ApplicationID = 1465143857
const Profile = "registry-registration-only-v1"

type ControlledRegistry struct{ db *sql.DB }

// The legacy base schema is reused byte-for-byte. Unsupported business writes
// are denied even inside an admitted registry transaction.
func objects() []string {
	out := []string{schema, robotRegistrySchema,
		`CREATE TABLE registry_profile (id INTEGER PRIMARY KEY CHECK(id=1), profile TEXT NOT NULL, version INTEGER NOT NULL, manifest TEXT NOT NULL)`,
		`CREATE TABLE registry_empty_parent (id INTEGER PRIMARY KEY)`,
		`CREATE TABLE registry_admission (id INTEGER PRIMARY KEY CHECK(id=1), parent INTEGER NOT NULL DEFAULT 1 CHECK(parent=1) REFERENCES registry_empty_parent(id) DEFERRABLE INITIALLY DEFERRED)`,
	}
	for _, table := range []string{"schema_migrations", "devices", "pairing_codes", "device_sessions", "commands", "command_events", "idempotency_keys", "tombstones", "outbox", "audit_log", "inbound_events", "approvals", "recipient_whitelist", "allowed_file_domains", "api_tokens", "cron_jobs", "robot_registry_candidate", "registry_profile", "registry_empty_parent"} {
		for _, op := range []string{"INSERT", "UPDATE", "DELETE"} {
			condition := "1"
			if (table == "robot_registry_candidate" || table == "audit_log") && op == "INSERT" {
				condition = "NOT EXISTS (SELECT 1 FROM registry_admission WHERE id=1 AND parent=1)"
			}
			out = append(out, fmt.Sprintf("CREATE TRIGGER fence_%s_%s BEFORE %s ON %s WHEN %s BEGIN SELECT RAISE(ABORT, 'registry profile write denied'); END", table, strings.ToLower(op), op, table, condition))
		}
	}
	out = append(out, `CREATE TRIGGER fence_admission_insert BEFORE INSERT ON registry_admission WHEN (SELECT foreign_keys FROM pragma_foreign_keys) != 1 BEGIN SELECT RAISE(ABORT, 'registry admission requires foreign_keys'); END`)
	return append(out, `CREATE TRIGGER fence_admission_update BEFORE UPDATE ON registry_admission BEGIN SELECT RAISE(ABORT, 'admission update denied'); END`)
}
func manifest() string {
	return fmt.Sprintf("%x", sha256.Sum256([]byte(strings.Join(objects(), "\n"))))
}

var referenceOnce sync.Once
var referenceSchema []string
var referenceError error

func expectedSchema() ([]string, error) {
	referenceOnce.Do(func() {
		d, e := sql.Open("sqlite", ":memory:")
		if e != nil {
			referenceError = e
			return
		}
		defer d.Close()
		d.SetMaxOpenConns(1)
		for _, stmt := range objects() {
			if _, e = d.Exec(stmt); e != nil {
				referenceError = e
				return
			}
		}
		c, e := d.Conn(context.Background())
		if e != nil {
			referenceError = e
			return
		}
		defer c.Close()
		referenceSchema, referenceError = schemaSnapshot(context.Background(), c)
	})
	return referenceSchema, referenceError
}
func schemaSnapshot(ctx context.Context, c *sql.Conn) ([]string, error) {
	rows, e := c.QueryContext(ctx, `SELECT type,name,tbl_name,COALESCE(sql,'<implicit>') FROM sqlite_master ORDER BY type,name`)
	if e != nil {
		return nil, e
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var t, n, b, s string
		if e = rows.Scan(&t, &n, &b, &s); e != nil {
			return nil, e
		}
		out = append(out, strings.Join([]string{t, n, b, s}, "\x00"))
	}
	return out, rows.Err()
}

// Only absolute filesystem paths are accepted. No DSN pragmas, shared cache,
// memory DBs, URI options, or environment-controlled connection settings.
func pathDSN(path string) (string, error) {
	if !filepath.IsAbs(path) || strings.ContainsAny(path, "?\x00#") || strings.HasPrefix(path, "file:") {
		return "", errors.New("registry profile requires an absolute plain file path")
	}
	uriPath := filepath.ToSlash(path)
	if !strings.HasPrefix(uriPath, "/") {
		uriPath = "/" + uriPath
	}
	u := url.URL{Scheme: "file", Path: uriPath}
	return u.String(), nil
}

func connect(path string) (*ControlledRegistry, error) {
	dsn, err := pathDSN(path)
	if err != nil {
		return nil, err
	}
	db, err := sql.Open("sqlite", dsn+"?mode=rw&_pragma=foreign_keys(1)&_pragma=busy_timeout(1000)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(0) // No physical connection survives an operation.
	return &ControlledRegistry{db: db}, nil
}

// Create reserves a never-existing path with O_EXCL. Failed initialization leaves
// its reserved file in place for inspection; retry/adoption/automatic repair is forbidden.
func CreateControlledRegistry(ctx context.Context, path string) (*ControlledRegistry, error) {
	if _, err := pathDSN(path); err != nil {
		return nil, err
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
	if err != nil {
		return nil, fmt.Errorf("reserve new registry database: %w", err)
	}
	if err = f.Close(); err != nil {
		return nil, err
	}
	s, err := connect(path)
	if err != nil {
		return nil, err
	}
	err = s.transaction(ctx, func(c *sql.Conn) error {
		var n int
		if err := c.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_master`).Scan(&n); err != nil {
			return err
		}
		if n != 0 {
			return errors.New("refuse existing schema")
		}
		all := objects()
		// Tables and explicit index first; seed metadata before installing immutable fences.
		for _, stmt := range all[:5] {
			if _, err := c.ExecContext(ctx, stmt); err != nil {
				return err
			}
		}
		if _, err := c.ExecContext(ctx, `INSERT INTO registry_profile VALUES(1,?,?,?)`, Profile, Version, manifest()); err != nil {
			return err
		}
		if _, err := c.ExecContext(ctx, `INSERT INTO schema_migrations VALUES(?,?)`, Version, time.Now().UnixMilli()); err != nil {
			return err
		}
		for _, stmt := range all[5:] {
			if _, err := c.ExecContext(ctx, stmt); err != nil {
				return err
			}
		}
		if _, err := c.ExecContext(ctx, fmt.Sprintf("PRAGMA application_id=%d", ApplicationID)); err != nil {
			return err
		}
		if _, err := c.ExecContext(ctx, fmt.Sprintf("PRAGMA user_version=%d", Version)); err != nil {
			return err
		}
		return verify(ctx, c)
	})
	if err != nil {
		s.Close()
		return nil, err
	}
	return s, nil
}

// Open resumes only a complete, exactly matching profile. It never migrates.
func OpenControlledRegistry(ctx context.Context, path string) (*ControlledRegistry, error) {
	s, err := connect(path)
	if err != nil {
		return nil, err
	}
	err = s.transaction(ctx, func(c *sql.Conn) error { return verify(ctx, c) })
	if err != nil {
		s.Close()
		return nil, err
	}
	return s, nil
}
func (s *ControlledRegistry) Close() error { return s.db.Close() }

// transaction pins one physical connection through COMMIT and cleanup. Even an
// uncertain rollback retires that physical connection, rather than pooling it.
// Not exported: arbitrary Exec/Tx never receives admission.
func (s *ControlledRegistry) transaction(ctx context.Context, fn func(*sql.Conn) error) (err error) {
	c, err := s.db.Conn(ctx)
	if err != nil {
		return err
	}
	defer c.Close()
	discard := func() { _ = c.Raw(func(any) error { return driver.ErrBadConn }) }
	var fk int
	if err = c.QueryRowContext(ctx, "PRAGMA foreign_keys").Scan(&fk); err != nil || fk != 1 {
		discard()
		return errors.New("foreign_keys must be enabled on physical connection")
	}
	if _, err = c.ExecContext(ctx, "BEGIN IMMEDIATE"); err != nil {
		return err
	}
	committed := false
	defer func() {
		if !committed {
			cleanup, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			if _, e := c.ExecContext(cleanup, "ROLLBACK"); e != nil {
				err = errors.Join(err, fmt.Errorf("rollback cleanup: %w", e))
				discard()
			}
		}
	}()
	if err = fn(c); err != nil {
		return err
	}
	if _, err = c.ExecContext(ctx, "COMMIT"); err != nil {
		return err
	}
	committed = true
	return nil
}

func verify(ctx context.Context, c *sql.Conn) error {
	expected, err := expectedSchema()
	if err != nil {
		return err
	}
	actual, err := schemaSnapshot(ctx, c)
	if err != nil {
		return err
	}
	if len(actual) != len(expected) {
		return errors.New("registry schema manifest count mismatch")
	}
	for i := range actual {
		if actual[i] != expected[i] {
			return errors.New("registry schema manifest mismatch")
		}
	}
	var p, m string
	var v, n, app, uv int
	if err = c.QueryRowContext(ctx, `SELECT profile,version,manifest FROM registry_profile WHERE id=1`).Scan(&p, &v, &m); err != nil {
		return err
	}
	if p != Profile || v != Version || m != manifest() {
		return errors.New("registry profile mismatch")
	}
	if err = c.QueryRowContext(ctx, `SELECT count(*) FROM schema_migrations WHERE version=? AND (SELECT count(*) FROM schema_migrations)=1`, Version).Scan(&n); err != nil || n != 1 {
		return errors.New("registry migration marker mismatch")
	}
	if err = c.QueryRowContext(ctx, `SELECT (SELECT count(*) FROM registry_admission)+(SELECT count(*) FROM registry_empty_parent)`).Scan(&n); err != nil || n != 0 {
		return errors.New("registry admission residue")
	}
	if err = c.QueryRowContext(ctx, `PRAGMA application_id`).Scan(&app); err != nil {
		return err
	}
	if err = c.QueryRowContext(ctx, `PRAGMA user_version`).Scan(&uv); err != nil {
		return err
	}
	if app != ApplicationID || uv != Version {
		return errors.New("registry header mismatch")
	}
	return nil
}

// register is deliberately private and not exposed by the init/check command.
// A future Admin adapter must supply authenticated hash. No credentials are
// provisioned here, so a newly initialized profile cannot use this operation.
func (s *ControlledRegistry) register(ctx context.Context, adminHash, robot string) error {
	if !ValidRegistryID(robot) {
		return ErrRobotRegistryInput
	}
	return s.transaction(ctx, func(c *sql.Conn) error {
		if err := verify(ctx, c); err != nil {
			return err
		}
		var n int
		if err := c.QueryRowContext(ctx, `SELECT count(*) FROM api_tokens WHERE token_hash=? AND robot_id=? AND status='active'`, adminHash, ReservedAdminScopeRobotID).Scan(&n); err != nil {
			return err
		}
		if n != 1 {
			return ErrAdminMutationUnauthorized
		}
		// No historical adoption. All non-registry business writes are fenced.
		for _, q := range []string{`SELECT count(*) FROM devices WHERE robot_id=?`, `SELECT count(*) FROM api_tokens WHERE robot_id=?`, `SELECT count(*) FROM commands WHERE target=? OR target='v1:'||?`} {
			args := []any{robot}
			if strings.Contains(q, "OR target=") {
				args = append(args, robot)
			}
			if err := c.QueryRowContext(ctx, q, args...).Scan(&n); err != nil {
				return err
			}
			if n != 0 {
				return ErrRobotBindingConflict
			}
		}
		if _, err := c.ExecContext(ctx, `INSERT INTO registry_admission(id,parent) VALUES(1,1)`); err != nil {
			return err
		}
		if _, err := c.ExecContext(ctx, `INSERT INTO robot_registry_candidate(robot_id,created_ms) VALUES(?,?)`, robot, time.Now().UnixMilli()); err != nil {
			return err
		}
		if _, err := c.ExecContext(ctx, `INSERT INTO audit_log(kind,subject,detail,at) VALUES('admin_robot_registered',?,'explicit stable identity registered',?)`, robot, time.Now().UnixMilli()); err != nil {
			return err
		}
		if _, err := c.ExecContext(ctx, `DELETE FROM registry_admission WHERE id=1`); err != nil {
			return err
		}
		return verify(ctx, c)
	})
}

// RejectLegacyOpen is a no-pragmas preflight before ordinary sqlite.Open can
// migrate or apply caller DSN pragmas. It rejects every reserved profile object.
func RejectLegacyOpen(dsn string) error {
	base, query, _ := strings.Cut(dsn, "?")
	q, err := url.ParseQuery(query)
	if err != nil {
		return err
	}
	q.Del("_pragma")
	if base != ":memory:" && q.Get("mode") != "memory" {
		q.Set("mode", "ro")
	}
	probe := base + "?" + q.Encode()
	// A missing ordinary file remains eligible for legacy creation.
	if base != ":memory:" && q.Get("mode") != "memory" {
		path := base
		if strings.HasPrefix(base, "file:") {
			u, e := url.Parse(base)
			if e != nil {
				return e
			}
			path = u.Path
			if path == "" {
				path = u.Opaque
			}
			if len(path) > 3 && path[0] == '/' && path[2] == ':' {
				path = path[1:]
			}
		}
		if _, e := os.Stat(path); os.IsNotExist(e) {
			return nil
		} else if e != nil {
			return e
		}
	}
	db, err := sql.Open("sqlite", probe)
	if err != nil {
		return err
	}
	defer db.Close()
	var n, app, uv int
	if err = db.QueryRow(`SELECT count(*) FROM sqlite_master WHERE name GLOB 'registry_*' OR name GLOB 'fence_*'`).Scan(&n); err != nil {
		return err
	}
	if err = db.QueryRow(`PRAGMA application_id`).Scan(&app); err != nil {
		return err
	}
	if err = db.QueryRow(`PRAGMA user_version`).Scan(&uv); err != nil {
		return err
	}
	if n != 0 || app == ApplicationID || uv == Version {
		return errors.New("controlled registry profile cannot be opened in ordinary OFF mode")
	}
	return nil
}
