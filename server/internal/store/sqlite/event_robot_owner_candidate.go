package sqlite

// This isolated candidate is NOT installed by Open, migrations, or a gateway.
// It records routing provenance only, not proof of robot ownership or authority.
import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"time"
)

var ErrEventOwnerCandidate = errors.New("event owner candidate: invalid device or reserved robot mapping")

// InitEventRobotOwnerCandidate is explicit and additive. It never backfills old
// events, derives a registry from credentials, or changes an existing binding.
const eventRobotOwnerCandidateSchema = `CREATE TABLE inbound_event_robot_owner_candidate (
 device_id TEXT NOT NULL, event_id TEXT NOT NULL, robot_id TEXT,
 PRIMARY KEY(device_id,event_id),
 FOREIGN KEY(device_id,event_id) REFERENCES inbound_events(device_id,event_id)
 )`

var ErrEventOwnerSchemaCandidate = errors.New("event owner candidate: incompatible existing schema")

func (db *DB) InitEventRobotOwnerCandidate(ctx context.Context) error {
	return db.withTx(ctx, func(tx *sql.Tx) error {
		// Strict compatibility, not a migration. Even semantically similar custom
		// schemas are refused; no existing table, rows or triggers are repaired.
		if _, err := tx.ExecContext(ctx, strings.Replace(eventRobotOwnerCandidateSchema, "CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ", 1)); err != nil {
			return err
		}
		rows, err := tx.QueryContext(ctx, `SELECT type,name,sql FROM sqlite_schema WHERE tbl_name='inbound_event_robot_owner_candidate'`)
		if err != nil {
			return err
		}
		defer rows.Close()
		table, index := 0, 0
		canonical := func(v string) string { return strings.ToLower(strings.Join(strings.Fields(v), " ")) }
		for rows.Next() {
			var kind, name string
			var ddl sql.NullString
			if err := rows.Scan(&kind, &name, &ddl); err != nil {
				return err
			}
			switch {
			case kind == "table" && name == "inbound_event_robot_owner_candidate" && ddl.Valid && canonical(ddl.String) == canonical(eventRobotOwnerCandidateSchema):
				table++
			case kind == "index" && name == "sqlite_autoindex_inbound_event_robot_owner_candidate_1" && !ddl.Valid:
				index++
			default:
				return ErrEventOwnerSchemaCandidate
			}
		}
		if err := rows.Err(); err != nil {
			return err
		}
		if table != 1 || index != 1 {
			return ErrEventOwnerSchemaCandidate
		}
		return nil
	})
}

// RememberInboundEventWithRobotOwnerCandidate must receive an already admitted
// event. Authentication/session-incarnation checks remain the caller's job.
// No robot argument is accepted: authoritative mapping is read under the same
// SQLite writer lock as insertion. Existing events NEVER acquire a new owner.
func (db *DB) RememberInboundEventWithRobotOwnerCandidate(ctx context.Context, deviceID, eventID, digest, receipt string, at time.Time) (dup, conflict bool, err error) {
	return db.rememberEventOwnerAndCallbacks(ctx, deviceID, eventID, digest, receipt, at, nil)
}
func (db *DB) rememberEventOwnerAndCallbacks(ctx context.Context, deviceID, eventID, digest, receipt string, at time.Time, callbacks []EventCallbackCandidate) (dup, conflict bool, err error) {
	if deviceID == "" || eventID == "" || digest == "" {
		return false, false, ErrEventOwnerCandidate
	}
	err = db.withTx(ctx, func(tx *sql.Tx) error {
		// Acquire the writer lock before observing either identity or duplicate state.
		res, e := tx.ExecContext(ctx, `UPDATE devices SET updated_at=updated_at WHERE device_id=?`, deviceID)
		if e != nil {
			return e
		}
		n, e := res.RowsAffected()
		if e != nil {
			return e
		}
		if n != 1 {
			return ErrEventOwnerCandidate
		}
		var previous string
		e = tx.QueryRowContext(ctx, `SELECT payload_digest FROM inbound_events WHERE device_id=? AND event_id=?`, deviceID, eventID).Scan(&previous)
		if e == nil {
			dup = true
			conflict = previous != digest
			return nil
		}
		if !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		var robot sql.NullString
		if e = tx.QueryRowContext(ctx, `SELECT robot_id FROM devices WHERE device_id=?`, deviceID).Scan(&robot); e != nil {
			return e
		}
		if db.ImmutableRobotOwnershipEnabled() {
			if e = db.registeredRobotTx(ctx, tx, robot.String); e != nil {
				return e
			}
		}
		if robot.String == ReservedAdminScopeRobotID || robot.String == ReservedApproverScopeRobotID {
			return ErrEventOwnerCandidate
		}
		if _, e = tx.ExecContext(ctx, `INSERT INTO inbound_events(device_id,event_id,payload_digest,receipt,at) VALUES(?,?,?,?,?)`, deviceID, eventID, digest, receipt, at.UnixMilli()); e != nil {
			return e
		}
		// Empty and NULL are explicitly unbound, never inferred from later bindings.
		_, e = tx.ExecContext(ctx, `INSERT INTO inbound_event_robot_owner_candidate(device_id,event_id,robot_id) VALUES(?,?,NULLIF(?,''))`, deviceID, eventID, robot.String)
		if e != nil {
			return e
		}
		for _, cb := range callbacks {
			if e = db.enqueueEventOwnerCallback(ctx, tx, deviceID, eventID, cb, at); e != nil {
				return e
			}
		}
		return nil
	})
	if err != nil {
		dup = false
		conflict = false
	}
	return
}

type EventRobotOwnerCandidate struct {
	DeviceID string
	EventID  string
	Digest   string
	AtMs     int64
}

// ListRobotEventsCandidate is an internal authorized-query primitive, NOT an
// authentication entry point. The caller must authenticate the requested robot.
// Missing snapshots and snapshots recorded unbound are deliberately invisible.
func (db *DB) ListRobotEventsCandidate(ctx context.Context, robotID string) ([]EventRobotOwnerCandidate, error) {
	if robotID == "" || robotID == ReservedAdminScopeRobotID || robotID == ReservedApproverScopeRobotID {
		return nil, ErrEventOwnerCandidate
	}
	rows, err := db.sql.QueryContext(ctx, `SELECT e.device_id,e.event_id,e.payload_digest,e.at FROM inbound_events e JOIN inbound_event_robot_owner_candidate p ON p.device_id=e.device_id AND p.event_id=e.event_id WHERE p.robot_id=? ORDER BY e.at,e.device_id,e.event_id`, robotID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := []EventRobotOwnerCandidate{}
	for rows.Next() {
		var e EventRobotOwnerCandidate
		if err := rows.Scan(&e.DeviceID, &e.EventID, &e.Digest, &e.AtMs); err != nil {
			return nil, err
		}
		result = append(result, e)
	}
	return result, rows.Err()
}

// EventRobotOwnerCandidate returns the recorded destination for future outbox
// integration. known=false means legacy/unknown, not permission to resolve the
// current mapping. known=true and robotID empty means explicitly unbound.
func (db *DB) EventRobotOwnerCandidate(ctx context.Context, deviceID, eventID string) (robotID string, known bool, err error) {
	var robot sql.NullString
	err = db.sql.QueryRowContext(ctx, `SELECT robot_id FROM inbound_event_robot_owner_candidate WHERE device_id=? AND event_id=?`, deviceID, eventID).Scan(&robot)
	if errors.Is(err, sql.ErrNoRows) {
		return "", false, nil
	}
	if err != nil {
		return "", false, err
	}
	return robot.String, true, nil
}
