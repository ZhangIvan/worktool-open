package sqlite

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"errors"
	"fmt"
	"math"
	"os"
	"strings"
	"sync"
	"time"
)

const ControlledAdminVersion = 6002
const controlledAdminProfile = "registry-admin-binding-v2"

// No credential bootstrap or pairing writer exists in this profile.
// Existing old readers must be isolated operationally before serving it.
type ControlledAdminRegistry struct {
	storage   *ControlledRegistry
	lifecycle bool
}

func (s *ControlledAdminRegistry) verifyProfile(ctx context.Context, c *sql.Conn) error {
	if s.lifecycle {
		return verifyControlledAdminLifecycle(ctx, c)
	}
	return verifyControlledAdmin(ctx, c)
}

type ControlledDevice struct {
	DeviceID      string `json:"deviceId"`
	RobotID       string `json:"robotId"`
	DeviceName    string `json:"deviceName"`
	Status        string `json:"status"`
	PairedAt      int64  `json:"pairedAtMs"`
	TokenVersion  int64  `json:"tokenVersion"`
	Epoch         int64  `json:"epoch"`
	UpdatedAtMs   int64  `json:"updatedAtMs"`
	LastSessionMs int64  `json:"lastSessionMs"`
}

func controlledAdminTables() []string {
	return []string{schema, robotRegistrySchema, commandRobotOwnerCandidateSchema, eventRobotOwnerCandidateSchema, eventOutboxOwnerSchema,
		`CREATE TABLE registry_profile (id INTEGER PRIMARY KEY CHECK(id=1), profile TEXT NOT NULL, version INTEGER NOT NULL, manifest TEXT NOT NULL)`,
		`CREATE TABLE registry_empty_parent (id INTEGER PRIMARY KEY)`,
		`CREATE TABLE registry_admission (id INTEGER PRIMARY KEY CHECK(id=1), parent INTEGER NOT NULL DEFAULT 1 CHECK(parent=1) REFERENCES registry_empty_parent(id) DEFERRABLE INITIALLY DEFERRED, op TEXT NOT NULL CHECK(op IN ('register','bind','unbind')), robot TEXT NOT NULL, device TEXT NOT NULL, admin_hash TEXT NOT NULL, at INTEGER NOT NULL)`}
}
func controlledAdminObjects() []string {
	out := controlledAdminTables()
	grant := `EXISTS (SELECT 1 FROM registry_admission a JOIN api_tokens t ON t.token_hash=a.admin_hash WHERE a.id=1 AND a.parent=1 AND t.robot_id='admin' AND t.status='active' AND `
	for _, table := range []string{"schema_migrations", "devices", "pairing_codes", "device_sessions", "commands", "command_events", "idempotency_keys", "tombstones", "outbox", "audit_log", "inbound_events", "approvals", "recipient_whitelist", "allowed_file_domains", "api_tokens", "cron_jobs", "robot_registry_candidate", "command_robot_owner_candidate", "inbound_event_robot_owner_candidate", "event_outbox_owner_candidate", "registry_profile", "registry_empty_parent"} {
		for _, op := range []string{"INSERT", "UPDATE", "DELETE"} {
			condition := "1"
			if table == "robot_registry_candidate" && op == "INSERT" {
				condition = "NOT " + grant + `a.op='register' AND NEW.robot_id=a.robot AND NEW.created_ms=a.at) OR EXISTS(SELECT 1 FROM robot_registry_candidate prior WHERE prior.robot_id=NEW.robot_id OR prior.rowid=NEW.rowid)`
			}
			if table == "audit_log" && op == "INSERT" {
				condition = "NOT " + grant + `NEW.subject=a.robot AND NEW.at=a.at AND ((a.op='register' AND NEW.kind='admin_robot_registered' AND NEW.detail='explicit stable identity registered') OR (a.op IN ('bind','unbind') AND NEW.kind=CASE a.op WHEN 'bind' THEN 'admin_robot_bound' ELSE 'admin_robot_unbound' END AND NEW.detail='deviceId='||a.device))) OR EXISTS(SELECT 1 FROM audit_log prior WHERE prior.id=NEW.id)`
			}
			if table == "devices" && op == "UPDATE" {
				condition = "NOT " + grant + `a.op IN ('bind','unbind') AND OLD.device_id=a.device AND NEW.device_id=OLD.device_id AND NEW.rowid IS OLD.rowid AND NEW.updated_at=a.at AND ((a.op='bind' AND NEW.robot_id=a.robot AND (OLD.robot_id IS NULL OR OLD.robot_id='')) OR (a.op='unbind' AND OLD.robot_id=a.robot AND NEW.robot_id IS NULL))`
				for _, col := range []string{"device_name", "ed25519_public_key", "device_x25519_public", "token_hash", "token_version", "status", "epoch", "paired_at"} {
					condition += " AND NEW." + col + " IS OLD." + col
				}
				condition += ") OR EXISTS(SELECT 1 FROM devices occupied WHERE NEW.robot_id IS NOT NULL AND occupied.robot_id=NEW.robot_id AND occupied.rowid IS NOT OLD.rowid)"
			}
			out = append(out, fmt.Sprintf("CREATE TRIGGER fence_%s_%s BEFORE %s ON %s WHEN %s BEGIN SELECT RAISE(ABORT, 'registry profile write denied'); END", table, strings.ToLower(op), op, table, condition))
		}
	}
	out = append(out, `CREATE TRIGGER fence_admission_insert BEFORE INSERT ON registry_admission WHEN (SELECT foreign_keys FROM pragma_foreign_keys)!=1 OR NOT EXISTS(SELECT 1 FROM api_tokens WHERE token_hash=NEW.admin_hash AND robot_id='admin' AND status='active') BEGIN SELECT RAISE(ABORT, 'registry admission denied'); END`)
	return append(out, `CREATE TRIGGER fence_admission_update BEFORE UPDATE ON registry_admission BEGIN SELECT RAISE(ABORT, 'admission update denied'); END`)
}
func controlledAdminManifest() string {
	return fmt.Sprintf("%x", sha256.Sum256([]byte(strings.Join(controlledAdminObjects(), "\n"))))
}

var controlledAdminReference struct {
	sync.Once
	schema []string
	err    error
}

func controlledAdminExpected() ([]string, error) {
	controlledAdminReference.Do(func() {
		d, e := sql.Open("sqlite", ":memory:")
		if e != nil {
			controlledAdminReference.err = e
			return
		}
		defer d.Close()
		d.SetMaxOpenConns(1)
		for _, q := range controlledAdminObjects() {
			if _, e = d.Exec(q); e != nil {
				controlledAdminReference.err = e
				return
			}
		}
		c, e := d.Conn(context.Background())
		if e != nil {
			controlledAdminReference.err = e
			return
		}
		defer c.Close()
		controlledAdminReference.schema, controlledAdminReference.err = schemaSnapshot(context.Background(), c)
	})
	return controlledAdminReference.schema, controlledAdminReference.err
}
func verifyControlledAdmin(ctx context.Context, c *sql.Conn) error {
	want, e := controlledAdminExpected()
	if e != nil {
		return e
	}
	got, e := schemaSnapshot(ctx, c)
	if e != nil {
		return e
	}
	if len(want) != len(got) {
		return errors.New("controlled admin schema mismatch")
	}
	for i := range want {
		if want[i] != got[i] {
			return errors.New("controlled admin schema mismatch")
		}
	}
	var profile, manifest string
	var version, app, uv, n int
	if e = c.QueryRowContext(ctx, `SELECT profile,version,manifest FROM registry_profile WHERE id=1`).Scan(&profile, &version, &manifest); e != nil {
		return e
	}
	if profile != controlledAdminProfile || version != ControlledAdminVersion || manifest != controlledAdminManifest() {
		return errors.New("controlled admin profile mismatch; no migration supported")
	}
	if e = c.QueryRowContext(ctx, `SELECT count(*) FROM schema_migrations WHERE version=6002 AND (SELECT count(*) FROM schema_migrations)=1`).Scan(&n); e != nil || n != 1 {
		return errors.New("controlled admin migration marker mismatch")
	}
	if e = c.QueryRowContext(ctx, `SELECT (SELECT count(*) FROM registry_admission)+(SELECT count(*) FROM registry_empty_parent)`).Scan(&n); e != nil || n != 0 {
		return errors.New("controlled admin admission residue")
	}
	if e = c.QueryRowContext(ctx, `PRAGMA application_id`).Scan(&app); e != nil {
		return e
	}
	if e = c.QueryRowContext(ctx, `PRAGMA user_version`).Scan(&uv); e != nil {
		return e
	}
	if app != ApplicationID || uv != ControlledAdminVersion {
		return errors.New("controlled admin header mismatch")
	}
	return nil
}
func CreateControlledAdminRegistry(ctx context.Context, path string) (*ControlledAdminRegistry, error) {
	if _, e := pathDSN(path); e != nil {
		return nil, e
	}
	f, e := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
	if e != nil {
		return nil, e
	}
	if e = f.Close(); e != nil {
		return nil, e
	}
	s, e := connect(path)
	if e != nil {
		return nil, e
	}
	e = s.transaction(ctx, func(c *sql.Conn) error {
		var n int
		if e := c.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_master`).Scan(&n); e != nil {
			return e
		}
		if n != 0 {
			return errors.New("refuse existing schema")
		}
		all := controlledAdminObjects()
		for _, q := range all[:len(controlledAdminTables())] {
			if _, e := c.ExecContext(ctx, q); e != nil {
				return e
			}
		}
		if _, e := c.ExecContext(ctx, `INSERT INTO registry_profile VALUES(1,?,?,?)`, controlledAdminProfile, ControlledAdminVersion, controlledAdminManifest()); e != nil {
			return e
		}
		if _, e := c.ExecContext(ctx, `INSERT INTO schema_migrations VALUES(?,?)`, ControlledAdminVersion, time.Now().UnixMilli()); e != nil {
			return e
		}
		for _, q := range all[len(controlledAdminTables()):] {
			if _, e := c.ExecContext(ctx, q); e != nil {
				return e
			}
		}
		if _, e := c.ExecContext(ctx, fmt.Sprintf("PRAGMA application_id=%d", ApplicationID)); e != nil {
			return e
		}
		if _, e := c.ExecContext(ctx, `PRAGMA user_version=6002`); e != nil {
			return e
		}
		return verifyControlledAdmin(ctx, c)
	})
	if e != nil {
		s.Close()
		return nil, e
	}
	return &ControlledAdminRegistry{storage: s}, nil
}
func OpenControlledAdminRegistry(ctx context.Context, path string) (*ControlledAdminRegistry, error) {
	s, e := connect(path)
	if e != nil {
		return nil, e
	}
	e = s.transaction(ctx, func(c *sql.Conn) error { return verifyControlledAdmin(ctx, c) })
	if e != nil {
		s.Close()
		return nil, e
	}
	return &ControlledAdminRegistry{storage: s}, nil
}
func (s *ControlledAdminRegistry) Close() error { return s.storage.Close() }
func controlledAdminHash(raw string) string     { return fmt.Sprintf("%x", sha256.Sum256([]byte(raw))) }

// The existing token table has no expiry column. Its authority is active Admin scope,
// rechecked under the writer lock on every operation; no touch write grants access.
func (s *ControlledAdminRegistry) authorized(ctx context.Context, raw string, fn func(*sql.Conn, string) error) error {
	if strings.TrimSpace(raw) == "" {
		return ErrAdminMutationUnauthorized
	}
	hash := controlledAdminHash(raw)
	return s.storage.transaction(ctx, func(c *sql.Conn) error {
		if e := s.verifyProfile(ctx, c); e != nil {
			return e
		}
		var n int
		if e := c.QueryRowContext(ctx, `SELECT count(*) FROM api_tokens WHERE token_hash=? AND robot_id=? AND status='active'`, hash, ReservedAdminScopeRobotID).Scan(&n); e != nil {
			return e
		}
		if n != 1 {
			return ErrAdminMutationUnauthorized
		}
		if e := fn(c, hash); e != nil {
			return e
		}
		return s.verifyProfile(ctx, c)
	})
}
func (s *ControlledAdminRegistry) AuthenticateAdmin(ctx context.Context, raw string) error {
	return s.authorized(ctx, raw, func(*sql.Conn, string) error { return nil })
}
func controlledAdminGrant(ctx context.Context, c *sql.Conn, hash, op, robot, device string, at time.Time, fn func() error) error {
	if _, e := c.ExecContext(ctx, `INSERT INTO registry_admission(id,parent,op,robot,device,admin_hash,at) VALUES(1,1,?,?,?,?,?)`, op, robot, device, hash, at.UnixMilli()); e != nil {
		return e
	}
	if e := fn(); e != nil {
		return e
	}
	_, e := c.ExecContext(ctx, `DELETE FROM registry_admission WHERE id=1`)
	return e
}
func (s *ControlledAdminRegistry) Register(ctx context.Context, raw, robot string, at time.Time) error {
	if !ValidRegistryID(robot) {
		return ErrRobotRegistryInput
	}
	return s.authorized(ctx, raw, func(c *sql.Conn, hash string) error {
		return controlledAdminGrant(ctx, c, hash, "register", robot, "", at, func() error { return registerRobot(ctx, controlledAdminSQL{c}, robot, at) })
	})
}
func (s *ControlledAdminRegistry) List(ctx context.Context, raw string) (items []ControlledRegisteredRobot, err error) {
	items = []ControlledRegisteredRobot{}
	err = s.authorized(ctx, raw, func(c *sql.Conn, _ string) error {
		robots, e := listRegisteredRobots(ctx, c)
		if e != nil {
			return e
		}
		for _, robot := range robots {
			revision, e := controlledBindingRevision(ctx, c, robot.RobotID)
			if e != nil {
				return e
			}
			items = append(items, ControlledRegisteredRobot{RegisteredRobotCandidate: robot, BindingRevision: revision})
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return
}
func (s *ControlledAdminRegistry) Devices(ctx context.Context, raw string) (items []ControlledDevice, err error) {
	items = []ControlledDevice{}
	err = s.authorized(ctx, raw, func(c *sql.Conn, _ string) error {
		rows, e := c.QueryContext(ctx, `SELECT d.device_id,COALESCE(d.robot_id,''),d.device_name,d.status,d.paired_at,d.token_version,d.epoch,d.updated_at,COALESCE((SELECT MAX(COALESCE(opened_at,created_at)) FROM device_sessions WHERE device_id=d.device_id),0) FROM devices d ORDER BY d.device_id`)
		if e != nil {
			return e
		}
		defer rows.Close()
		for rows.Next() {
			var d ControlledDevice
			if e = rows.Scan(&d.DeviceID, &d.RobotID, &d.DeviceName, &d.Status, &d.PairedAt, &d.TokenVersion, &d.Epoch, &d.UpdatedAtMs, &d.LastSessionMs); e != nil {
				return e
			}
			items = append(items, d)
		}
		return rows.Err()
	})
	if err != nil {
		return nil, err
	}
	return
}

// CheckAdminConfigured prevents a credential-free profile from advertising a
// usable service. It never creates or imports credentials or changes authority.
func (s *ControlledAdminRegistry) CheckAdminConfigured(ctx context.Context) error {
	return s.storage.transaction(ctx, func(c *sql.Conn) error {
		if e := s.verifyProfile(ctx, c); e != nil {
			return e
		}
		var n int
		if e := c.QueryRowContext(ctx, `SELECT count(*) FROM api_tokens WHERE robot_id=? AND status='active' AND length(token_hash)=64 AND token_hash NOT GLOB '*[^0-9a-f]*'`, ReservedAdminScopeRobotID).Scan(&n); e != nil {
			return e
		}
		if n == 0 {
			return ErrAdminMutationUnauthorized
		}
		return nil
	})
}

// BEFORE INSERT NEW.rowid is unspecified when an INSERT omits row identity.
// Production controlled appends therefore always supply explicit fresh IDs.
// The guard's existing-key checks do not depend on any implicit -1 sentinel.
// This adapter is private and used only while holding BEGIN IMMEDIATE.
type controlledAdminSQL struct{ *sql.Conn }

func (c controlledAdminSQL) nextAppendID(ctx context.Context, audit bool) (int64, error) {
	var current sql.NullInt64
	query := `SELECT MAX(rowid) FROM robot_registry_candidate`
	if audit {
		query = `SELECT MAX(id) FROM audit_log`
	}
	if e := c.QueryRowContext(ctx, query).Scan(&current); e != nil {
		return 0, e
	}
	if audit {
		var count, valid int
		var seq sql.NullInt64
		if e := c.QueryRowContext(ctx, `SELECT COUNT(*),COUNT(CASE WHEN typeof(seq)='integer' AND seq>=0 THEN 1 END),MAX(seq) FROM sqlite_sequence WHERE name='audit_log'`).Scan(&count, &valid, &seq); e != nil {
			return 0, e
		}
		// Missing sequence is normal only before the first audit append. Corrupt,
		// duplicate or negative sequence state is refused, never repaired/adopted.
		if count > 1 || count != valid || (count == 0 && current.Valid) {
			return 0, ErrRobotBindingBlocked
		}
		if seq.Valid && (!current.Valid || seq.Int64 > current.Int64) {
			current = seq
		}
	}
	if current.Valid && current.Int64 == math.MaxInt64 {
		return 0, ErrRobotBindingBlocked
	}
	if !current.Valid || current.Int64 < 0 {
		return 1, nil
	}
	return current.Int64 + 1, nil
}

func (c controlledAdminSQL) insertRegistryRobot(ctx context.Context, robot string, at time.Time) error {
	id, e := c.nextAppendID(ctx, false)
	if e != nil {
		return e
	}
	result, e := c.ExecContext(ctx, `INSERT INTO robot_registry_candidate(rowid,robot_id,created_ms) VALUES(?,?,?)`, id, robot, at.UnixMilli())
	return reliableOne(result, e)
}
func (c controlledAdminSQL) insertRegistryAudit(ctx context.Context, kind, subject, detail string, at time.Time) error {
	id, e := c.nextAppendID(ctx, true)
	if e != nil {
		return e
	}
	result, e := c.ExecContext(ctx, `INSERT INTO audit_log(id,kind,subject,detail,at) VALUES(?,?,?,?,?)`, id, kind, subject, detail, at.UnixMilli())
	return reliableOne(result, e)
}
