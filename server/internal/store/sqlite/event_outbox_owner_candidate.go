package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"
	"time"
)

var ErrEventProvenanceCandidate = errors.New("immutable event provenance required; unsupported or unbound source")

const eventOutboxOwnerSchema = `CREATE TABLE event_outbox_owner_candidate (
 outbox_id INTEGER PRIMARY KEY NOT NULL, device_id TEXT NOT NULL, event_id TEXT NOT NULL,
 FOREIGN KEY(outbox_id) REFERENCES outbox(id),
 FOREIGN KEY(device_id,event_id) REFERENCES inbound_event_robot_owner_candidate(device_id,event_id)
)`

// Explicit setup only. No automatic migrations or historical backfill.
func (db *DB) InitEventOutboxOwnerCandidate(ctx context.Context) error {
	if err := db.InitEventRobotOwnerCandidate(ctx); err != nil {
		return err
	}
	return db.withTx(ctx, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, strings.Replace(eventOutboxOwnerSchema, "CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ", 1)); err != nil {
			return err
		}
		var ddl string
		if err := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE type='table' AND name='event_outbox_owner_candidate'`).Scan(&ddl); err != nil {
			return err
		}
		norm := func(s string) string { return strings.ToLower(strings.Join(strings.Fields(s), " ")) }
		if norm(ddl) != norm(eventOutboxOwnerSchema) {
			return ErrEventOwnerSchemaCandidate
		}
		var extra int
		if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE tbl_name='event_outbox_owner_candidate' AND type!='table'`).Scan(&extra); err != nil {
			return err
		}
		if extra != 0 {
			return ErrEventOwnerSchemaCandidate
		}
		return nil
	})
}

type EventCallbackCandidate struct {
	Kind    string
	Payload json.RawMessage
}

// Already-admitted passive events only: this is NOT authentication.
func (db *DB) AdmitEventCallbacksCandidate(ctx context.Context, deviceID, eventID, digest string, at time.Time, callbacks []EventCallbackCandidate) (bool, bool, error) {
	if !db.ImmutableRobotOwnershipEnabled() {
		return false, false, ErrEventProvenanceCandidate
	}
	for _, cb := range callbacks {
		if cb.Kind != "event_callback" || !json.Valid(cb.Payload) {
			return false, false, ErrEventProvenanceCandidate
		}
	}
	return db.rememberEventOwnerAndCallbacks(ctx, deviceID, eventID, digest, "", at, callbacks)
}
func (db *DB) enqueueEventOwnerCallback(ctx context.Context, tx *sql.Tx, deviceID, eventID string, cb EventCallbackCandidate, at time.Time) error {
	var robot sql.NullString
	if err := tx.QueryRowContext(ctx, `SELECT robot_id FROM inbound_event_robot_owner_candidate WHERE device_id=? AND event_id=?`, deviceID, eventID).Scan(&robot); err != nil {
		return err
	}
	if !robot.Valid || robot.String == "" {
		return ErrEventProvenanceCandidate
	}
	res, err := tx.ExecContext(ctx, `INSERT INTO outbox(command_id,kind,payload,attempts,next_attempt,status,created_at,updated_at) VALUES(?,?,?,0,?,'pending',?,?)`, deviceID, cb.Kind, string(cb.Payload), at.UnixMilli(), at.UnixMilli(), at.UnixMilli())
	if err != nil {
		return err
	}
	id, err := res.LastInsertId()
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO event_outbox_owner_candidate(outbox_id,device_id,event_id) VALUES(?,?,?)`, id, deviceID, eventID)
	return err
}
func (db *DB) OutboxEventRobotOwnerCandidate(ctx context.Context, id int64) (string, error) {
	var robot sql.NullString
	err := db.sql.QueryRowContext(ctx, `SELECT p.robot_id FROM event_outbox_owner_candidate o JOIN inbound_event_robot_owner_candidate p ON p.device_id=o.device_id AND p.event_id=o.event_id JOIN inbound_events e ON e.device_id=p.device_id AND e.event_id=p.event_id WHERE o.outbox_id=?`, id).Scan(&robot)
	if err != nil {
		return "", err
	}
	if !robot.Valid || robot.String == "" {
		return "", ErrEventProvenanceCandidate
	}
	return robot.String, nil
}
