package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"regexp"
	"strings"
	"time"
)

var (
	ErrRobotRegistryDisabled  = errors.New("robot registry candidate disabled")
	ErrRobotRegistryInput     = errors.New("invalid robot registry input")
	ErrRobotNotRegistered     = errors.New("robot not explicitly registered")
	ErrRobotAlreadyRegistered = errors.New("robot already registered")
	ErrRobotBindingConflict   = errors.New("robot binding conflict")
	ErrRobotBindingBlocked    = errors.New("robot binding safety not established")
)
var registryID = regexp.MustCompile(`^[A-Za-z0-9_-]{1,128}$`)

func ValidRegistryID(id string) bool {
	return registryID.MatchString(id) && id != ReservedAdminScopeRobotID && id != ReservedApproverScopeRobotID
}

const robotRegistrySchema = `CREATE TABLE robot_registry_candidate (robot_id TEXT PRIMARY KEY NOT NULL, created_ms INTEGER NOT NULL)`

// Explicit isolated assembly only. No identity discovery, migration or backfill.
func (db *DB) initRobotRegistryCandidate(ctx context.Context) error {
	return db.withTx(ctx, func(tx *sql.Tx) error {
		if _, e := tx.ExecContext(ctx, strings.Replace(robotRegistrySchema, "CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ", 1)); e != nil {
			return e
		}
		return registrySchema(ctx, tx)
	})
}
func registrySchema(ctx context.Context, tx *sql.Tx) error {
	var ddl string
	if e := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE type='table' AND name='robot_registry_candidate'`).Scan(&ddl); e != nil {
		return e
	}
	norm := func(s string) string { return strings.ToLower(strings.Join(strings.Fields(s), " ")) }
	if norm(ddl) != norm(robotRegistrySchema) {
		return ErrRobotBindingBlocked
	}
	var n int
	if e := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM sqlite_schema WHERE tbl_name='robot_registry_candidate' AND NOT(type='table' OR (type='index' AND name='sqlite_autoindex_robot_registry_candidate_1' AND sql IS NULL))`).Scan(&n); e != nil {
		return e
	}
	if n != 0 {
		return ErrRobotBindingBlocked
	}
	return nil
}
func (db *DB) registeredRobotTx(ctx context.Context, tx *sql.Tx, robot string) error {
	return registeredRobot(ctx, tx, robot, func() error { return registrySchema(ctx, tx) })
}
func registeredRobot(ctx context.Context, tx registrySQL, robot string, check func() error) error {
	if e := check(); e != nil {
		return e
	}
	var stored string
	e := tx.QueryRowContext(ctx, `SELECT robot_id FROM robot_registry_candidate WHERE robot_id=?`, robot).Scan(&stored)
	if errors.Is(e, sql.ErrNoRows) {
		return ErrRobotNotRegistered
	}
	if e != nil {
		return e
	}
	if !ValidRegistryID(robot) {
		return ErrRobotNotRegistered
	}
	return nil
}

type RegisteredRobotCandidate struct {
	RobotID   string `json:"robotId"`
	DeviceID  string `json:"deviceId"`
	CreatedMs int64  `json:"createdMs"`
}

func (db *DB) ListRegisteredRobotsCandidate(ctx context.Context, adminHash string) (items []RegisteredRobotCandidate, err error) {
	items = []RegisteredRobotCandidate{}
	if !db.ImmutableRobotOwnershipEnabled() {
		return nil, ErrRobotRegistryDisabled
	}
	err = db.withAuthorizedAdminMutation(ctx, adminHash, func(tx *sql.Tx) error {
		if e := registrySchema(ctx, tx); e != nil {
			return e
		}
		items, err = listRegisteredRobots(ctx, tx)
		return err
	})
	if err != nil {
		return nil, err
	}
	return
}
func (db *DB) RegisterRobotCandidate(ctx context.Context, adminHash, robot string, now time.Time) error {
	if !db.ImmutableRobotOwnershipEnabled() {
		return ErrRobotRegistryDisabled
	}
	if !ValidRegistryID(robot) {
		return ErrRobotRegistryInput
	}
	return db.withAuthorizedAdminMutation(ctx, adminHash, func(tx *sql.Tx) error {
		if e := registrySchema(ctx, tx); e != nil {
			return e
		}
		return registerRobot(ctx, tx, robot, now)
	})
}

// One writer transaction fences command admission, event enqueue and admin changes.
// Empty robot selects the current identity for the existing device-unbind route.
func (db *DB) ChangeRobotBindingCandidate(ctx context.Context, adminHash, robot, device string, unbind bool, now time.Time) (changed bool, err error) {
	if !db.ImmutableRobotOwnershipEnabled() {
		return false, ErrRobotRegistryDisabled
	}
	if (robot != "" && !ValidRegistryID(robot)) || (!unbind && device == "") {
		return false, ErrRobotRegistryInput
	}
	err = db.withAuthorizedAdminMutation(ctx, adminHash, func(tx *sql.Tx) error {
		if e := registrySchema(ctx, tx); e != nil {
			return e
		}
		changed, err = changeRobotBinding(ctx, tx, robot, device, unbind, now, func() error { return registrySchema(ctx, tx) })
		return err
	})
	if err != nil {
		changed = false
	}
	return
}
func (db *DB) robotBindingQuiescent(ctx context.Context, tx registrySQL, robot, device string) error {
	var n int
	// Established terminal states are allowed; inconsistent/missing terminal evidence is not.
	q := `SELECT COUNT(*) FROM commands c LEFT JOIN command_robot_owner_candidate p ON p.command_id=c.command_id WHERE (c.target=? OR c.target=? OR c.target='v1:'||? OR p.robot_id=? OR p.device_id=?) AND (c.state NOT IN ('succeeded','failed','cancelled') OR COALESCE(c.terminal_state,'')<>c.state OR COALESCE(c.terminal_at,0)<=0)`
	if e := tx.QueryRowContext(ctx, q, device, robot, robot, robot, device).Scan(&n); e != nil {
		return e
	}
	if n != 0 {
		return ErrRobotBindingBlocked
	}
	// pending includes currently executing worker deliveries (no claim lease).
	// Dead/skipped callbacks are terminal; pending/in-flight and unknown states
	// remain blocked. Payload text and recipient-delivery knowledge are not
	// command execution state. Only attributable rows are considered.
	q = `SELECT COUNT(*) FROM outbox o LEFT JOIN commands c ON c.command_id=o.command_id LEFT JOIN command_robot_owner_candidate p ON p.command_id=c.command_id LEFT JOIN event_outbox_owner_candidate ep ON ep.outbox_id=o.id LEFT JOIN inbound_event_robot_owner_candidate er ON er.device_id=ep.device_id AND er.event_id=ep.event_id WHERE (c.target=? OR c.target=? OR c.target='v1:'||? OR p.robot_id=? OR p.device_id=? OR o.command_id=? OR ep.device_id=? OR er.robot_id=?) AND o.status NOT IN ('delivered','dead','skipped')`
	if e := tx.QueryRowContext(ctx, q, device, robot, robot, robot, device, device, device, robot).Scan(&n); e != nil {
		return e
	}
	if n != 0 {
		return ErrRobotBindingBlocked
	}
	return nil
}

func listRegisteredRobots(ctx context.Context, tx registrySQL) (items []RegisteredRobotCandidate, err error) {
	items = []RegisteredRobotCandidate{}
	err = func() error {
		rows, e := tx.QueryContext(ctx, `SELECT r.robot_id,COALESCE(d.device_id,''),r.created_ms FROM robot_registry_candidate r LEFT JOIN devices d ON d.robot_id=r.robot_id ORDER BY r.robot_id`)
		if e != nil {
			return e
		}
		defer rows.Close()
		seen := map[string]bool{}
		for rows.Next() {
			var r RegisteredRobotCandidate
			if e = rows.Scan(&r.RobotID, &r.DeviceID, &r.CreatedMs); e != nil {
				return e
			}
			if seen[r.RobotID] {
				return ErrRobotBindingBlocked
			}
			seen[r.RobotID] = true
			items = append(items, r)
		}
		return rows.Err()
	}()
	return items, err
}

func registerRobot(ctx context.Context, tx registrySQL, robot string, now time.Time) error {
	var n int
	if e := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM robot_registry_candidate WHERE robot_id=?`, robot).Scan(&n); e != nil {
		return e
	}
	if n != 0 {
		return ErrRobotAlreadyRegistered
	}
	// Existing credentials, callbacks or legacy history are NOT identity authority.
	// A conflicting existing ID cannot be silently adopted by a new entity.
	for _, q := range []string{`SELECT COUNT(*) FROM devices WHERE robot_id=?`, `SELECT COUNT(*) FROM api_tokens WHERE robot_id=?`, `SELECT COUNT(*) FROM command_robot_owner_candidate WHERE robot_id=?`, `SELECT COUNT(*) FROM inbound_event_robot_owner_candidate WHERE robot_id=?`, `SELECT COUNT(*) FROM commands WHERE target=? OR target='v1:'||?`} {
		args := []any{robot}
		if strings.Contains(q, "OR target=") {
			args = append(args, robot)
		}
		if e := tx.QueryRowContext(ctx, q, args...).Scan(&n); e != nil {
			return e
		}
		if n != 0 {
			return ErrRobotBindingConflict
		}
	}
	// The callback table is lazily installed by API/admin assembly.
	if e := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM sqlite_schema WHERE type='table' AND name='openapi_callbacks'`).Scan(&n); e != nil {
		return e
	}
	if n != 0 {
		if e := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM openapi_callbacks WHERE robot_id=?`, robot).Scan(&n); e != nil {
			return e
		}
		if n != 0 {
			return ErrRobotBindingConflict
		}
	}
	if e := registryInsertRobot(ctx, tx, robot, now); e != nil {
		return e
	}
	return registryAudit(ctx, tx, "admin_robot_registered", robot, "explicit stable identity registered", now)
}

func changeRobotBinding(ctx context.Context, tx registrySQL, robot, device string, unbind bool, now time.Time, check func() error) (changed bool, err error) {
	err = func() error {
		if robot == "" {
			if device == "" {
				return ErrRobotRegistryInput
			}
			if e := tx.QueryRowContext(ctx, `SELECT COALESCE(robot_id,'') FROM devices WHERE device_id=?`, device).Scan(&robot); errors.Is(e, sql.ErrNoRows) {
				return ErrNotFound
			} else if e != nil {
				return e
			}
			if robot == "" {
				return nil
			}
		}
		if e := registeredRobot(ctx, tx, robot, check); e != nil {
			return e
		}
		var current string
		var count int
		if e := tx.QueryRowContext(ctx, `SELECT COUNT(*),COALESCE(MAX(device_id),'') FROM devices WHERE robot_id=?`, robot).Scan(&count, &current); e != nil {
			return e
		}
		if count > 1 {
			return ErrRobotBindingBlocked
		}
		if unbind {
			device = current
			if device == "" {
				return nil
			}
		} else if current != "" && current != device {
			return ErrRobotBindingConflict
		}
		var bound, status string
		var paired int64
		if e := tx.QueryRowContext(ctx, `SELECT COALESCE(robot_id,''),status,paired_at FROM devices WHERE device_id=?`, device).Scan(&bound, &status, &paired); errors.Is(e, sql.ErrNoRows) {
			return ErrNotFound
		} else if e != nil {
			return e
		}
		if (status != "active" && status != "paused") || paired <= 0 {
			return ErrRobotBindingBlocked
		}
		if bound != "" && bound != robot {
			return ErrRobotBindingConflict
		}
		if !unbind && current == device {
			return nil
		}
		if e := (&DB{}).robotBindingQuiescent(ctx, tx, robot, device); e != nil {
			return e
		}
		next := robot
		if unbind {
			next = ""
		}
		if _, e := tx.ExecContext(ctx, `UPDATE devices SET robot_id=NULLIF(?,''),updated_at=? WHERE device_id=?`, next, now.UnixMilli(), device); e != nil {
			return e
		}
		kind := "admin_robot_bound"
		if unbind {
			kind = "admin_robot_unbound"
		}
		if e := registryAudit(ctx, tx, kind, robot, "deviceId="+device, now); e != nil {
			return e
		}
		changed = true
		return nil
	}()
	return changed, err
}

// Shared registry policy supports a legacy Tx or a pinned controlled connection.
// It is package-private; only assemblies that validate their schema call it.
type registrySQL interface {
	ExecContext(context.Context, string, ...any) (sql.Result, error)
	QueryContext(context.Context, string, ...any) (*sql.Rows, error)
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

// Controlled profiles explicitly assign append IDs. Legacy Tx keeps its original
// SQLite allocation semantics; neither path introduces another identity model.
type registryAppendWriter interface {
	insertRegistryRobot(context.Context, string, time.Time) error
	insertRegistryAudit(context.Context, string, string, string, time.Time) error
}

func registryInsertRobot(ctx context.Context, tx registrySQL, robot string, at time.Time) error {
	if writer, ok := tx.(registryAppendWriter); ok {
		return writer.insertRegistryRobot(ctx, robot, at)
	}
	_, err := tx.ExecContext(ctx, `INSERT INTO robot_registry_candidate(robot_id,created_ms) VALUES(?,?)`, robot, at.UnixMilli())
	return err
}
func registryAudit(ctx context.Context, tx registrySQL, kind, subject, detail string, at time.Time) error {
	if writer, ok := tx.(registryAppendWriter); ok {
		return writer.insertRegistryAudit(ctx, kind, subject, detail, at)
	}
	result, err := tx.ExecContext(ctx, `INSERT INTO audit_log(kind,subject,detail,at) VALUES(?,?,?,?)`, kind, subject, detail, at.UnixMilli())
	return reliableOne(result, err)
}
