package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"time"
)

// CommitLog514Result binds the sole actual receipt and optional controlled log to
// the same transaction. It does not create a client ACK/retry protocol.
func (q *QueryRetention) CommitLog514Result(ctx context.Context, target, id, event, digest string, body json.RawMessage, now time.Time, apply func(*sql.Tx, Command) error) error {
	var rejected error
	e := q.transaction(ctx, func(tx *sql.Tx) error {
		cmd, e := q.enrolledCommandTx(ctx, tx, id)
		if e != nil {
			return e
		}
		if cmd.CommandType != 514 || cmd.Target != target || event == "" || digest == "" {
			return errors.New("invalid514 receipt owner")
		}
		if e = q.ValidateEventOwnerTx(ctx, tx, target, id); e != nil {
			return e
		}
		if len(body) > 0 && q.options.Enable514 {
			url, _, e := q.ExtendedResultsRecipientTx(ctx, tx, id)
			if e != nil {
				return e
			}
			if url != "" {
				r, e := q.AdmitTx(ctx, tx, target, id, body, now, now)
				if e != nil {
					return e
				}
				if r.DataState == "conflict" || r.DataState == "terminal_conflict" {
					rejected = ErrQueryRetentionConflict
					return nil
				}
			}
		}
		var prior, marker string
		e = tx.QueryRowContext(ctx, `SELECT payload_digest,receipt FROM inbound_events WHERE device_id=? AND event_id=?`, target, event).Scan(&prior, &marker)
		if e == nil {
			if prior == digest && marker == "log514-v1" {
				return nil
			}
			return errors.New("514 receipt event conflict")
		}
		if !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		if e = apply(tx, cmd); e != nil {
			return e
		}
		if _, e = tx.ExecContext(ctx, `INSERT INTO inbound_events(device_id,event_id,payload_digest,receipt,at)VALUES(?,?,?,?,?)`, target, event, digest, "log514-v1", now.UnixMilli()); e != nil {
			return e
		}
		return nil
	})
	if e != nil {
		return e
	}
	return rejected
}
func (db *DB) IsExtendedEnrolledTx(ctx context.Context, tx *sql.Tx, id string, typ int) (bool, error) {
	if db.queryRetention == nil {
		return false, nil
	}
	var n int
	e := tx.QueryRowContext(ctx, `SELECT count(*) FROM query_retention_enrollment_v1 WHERE command_id=? AND type=?`, id, typ).Scan(&n)
	return n == 1, e
}
