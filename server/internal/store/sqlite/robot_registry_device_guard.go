package sqlite

import (
	"context"
	"database/sql"
	"errors"
)

// Candidate-only store fence. It does not change key/session/proof processing.
// Admin ChangeRobotBindingCandidate is the sole ordinary binding writer.
// The original key-change SQL still clears a binding, even when a stale caller
// supplied RobotID. Same-key nil preserves the current binding, never a snapshot.
func (db *DB) guardDeviceBindingCandidate(ctx context.Context, tx *sql.Tx, d Device) error {
	if tx == nil {
		return ErrRobotBindingBlocked
	}
	// Obtain writer ownership before inspecting current binding, including inserts.
	if _, e := tx.ExecContext(ctx, `UPDATE devices SET updated_at=updated_at WHERE device_id=?`, d.DeviceID); e != nil {
		return e
	}
	var key, robot string
	e := tx.QueryRowContext(ctx, `SELECT ed25519_public_key,COALESCE(robot_id,'') FROM devices WHERE device_id=?`, d.DeviceID).Scan(&key, &robot)
	if errors.Is(e, sql.ErrNoRows) {
		if d.RobotID != "" {
			return ErrRobotBindingConflict
		}
		return nil
	}
	if e != nil {
		return e
	}
	if key == d.Ed25519PublicKey && d.RobotID != "" && d.RobotID != robot {
		return ErrRobotBindingConflict
	}
	return nil
}
