package sqlite

import (
	"cn.worktool.open/server/internal/wire"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"
	"time"
)

const retentionDispositionSchema = `CREATE TABLE IF NOT EXISTS d2_inbox_disposition_v1(scope TEXT NOT NULL,device_id TEXT NOT NULL,event_id TEXT NOT NULL,command_id TEXT NOT NULL,identity TEXT NOT NULL,receipt TEXT NOT NULL,payload_fingerprint TEXT NOT NULL,state TEXT NOT NULL CHECK(state IN ('reserved','processed','policy_expired')),PRIMARY KEY(scope,device_id,event_id))`

// EnableSyntheticQueryRetention must precede admission. The separate mapping
// never imports historical inbox rows and never changes the legacy table shape.
func (in *ReliableInbox) EnableSyntheticQueryRetention(ctx context.Context, q *QueryRetention) error {
	if q == nil || q.db != in.db || q.poisoned.Load() || in.retention != nil {
		return errors.New("invalid retention inbox assembly")
	}
	err := in.withTx(ctx, func(tx *sql.Tx) error {
		if e := validateRetentionDispositionSchema(ctx, tx); e != nil {
			return e
		}
		_, e := tx.ExecContext(ctx, retentionDispositionSchema)
		return e
	})
	if err == nil {
		in.retention = q
	}
	return err
}
func (in *ReliableInbox) reserveRetentionTx(ctx context.Context, tx *sql.Tx, r ReliableRecord, now time.Time) error {
	if in.retention == nil {
		return nil
	}
	var binding wire.ReliableBinding
	if err := json.Unmarshal([]byte(r.Identity), &binding); err != nil {
		return err
	}
	if binding.Purpose == "result" {
		return nil
	}
	var items []json.RawMessage
	if err := json.Unmarshal([]byte(r.Payload), &items); err != nil {
		return err
	}
	if len(items) != 1 {
		return nil
	}
	t := wire.ListItemType(items[0])
	if t != 503 && t != 505 && t != 506 && t != 507 {
		return nil
	}
	record, err := in.retention.ReserveTx(ctx, tx, r.DeviceID, binding.CommandID, items[0], now, now)
	if err != nil {
		return err
	}
	// The raw frame insertion is still uncommitted. Refuse a new event ID once
	// the original admission deadline closes; rollback removes the entire copy.
	if now.UnixMilli() >= record.BodyExpires {
		return errors.New("retained query body lifetime expired; new event rejected")
	}
	fingerprint, err := in.retention.DigestBytes([]byte(r.Payload))
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO d2_inbox_disposition_v1(scope,device_id,event_id,command_id,identity,receipt,payload_fingerprint,state) VALUES(?,?,?,?,?,?,?,'reserved')`, r.Scope, r.DeviceID, r.EventID, binding.CommandID, r.Identity, r.Receipt, fingerprint)
	return err
}
func (in *ReliableInbox) retentionTombstoneTx(ctx context.Context, tx *sql.Tx, r, incoming ReliableRecord) (bool, error) {
	if in.retention == nil {
		return false, nil
	}
	var identity, receipt, state, fingerprint string
	err := tx.QueryRowContext(ctx, `SELECT identity,receipt,state,payload_fingerprint FROM d2_inbox_disposition_v1 WHERE scope=? AND device_id=? AND event_id=?`, r.Scope, r.DeviceID, r.EventID).Scan(&identity, &receipt, &state, &fingerprint)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if identity != r.Identity || receipt != r.Receipt {
		return false, errors.New("corrupt retained replay evidence")
	}
	if r.State == "DONE" && (state == "processed" || state == "policy_expired") {
		incomingDigest, e := in.retention.DigestBytes([]byte(incoming.Payload))
		if e != nil {
			return false, e
		}
		if incomingDigest != fingerprint {
			return false, ErrReliableConflict
		}
	}
	return r.State == "DONE" && (state == "processed" || state == "policy_expired") && r.Payload == "{}", nil
}
func (in *ReliableInbox) finishRetentionTx(ctx context.Context, tx *sql.Tx, r ReliableRecord) error {
	if in.retention == nil {
		return nil
	}
	result, err := tx.ExecContext(ctx, `UPDATE d2_inbox_disposition_v1 SET state='processed' WHERE scope=? AND device_id=? AND event_id=? AND state='reserved'`, r.Scope, r.DeviceID, r.EventID)
	if err != nil {
		return err
	}
	n, err := result.RowsAffected()
	if err != nil || n == 0 {
		return err
	}
	_, err = tx.ExecContext(ctx, `UPDATE reliable_inbox_v1 SET payload='{}' WHERE scope=? AND device_id=? AND event_id=? AND state='DONE'`, r.Scope, r.DeviceID, r.EventID)
	return err
}

// SweepSyntheticQueryRetention is independently callable even when the business
// processor is unavailable. Expiry closes recovery responsibility explicitly;
// no command execution state is changed. It must run before admitting replays.
func (in *ReliableInbox) SweepSyntheticQueryRetention(ctx context.Context, now time.Time) error {
	if in.retention == nil {
		return errors.New("query retention not enabled")
	}
	return in.withTx(ctx, func(tx *sql.Tx) error {
		if err := reliableLock(ctx, tx); err != nil {
			return err
		}
		return in.retention.SweepTx(ctx, tx, now)
	})
}
func retireExpiredRetentionInboxTx(ctx context.Context, tx *sql.Tx, id string, now time.Time) error {
	var exists int
	if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_master WHERE type='table' AND name='d2_inbox_disposition_v1'`).Scan(&exists); err != nil {
		return err
	}
	if exists == 0 {
		return nil
	}
	// Evidence and body erasure commit together. Existing processed tombstones
	// remain processed; pending/held become explicit policy expiry, never success.
	if _, err := tx.ExecContext(ctx, `UPDATE reliable_inbox_v1 SET payload='{}',state='DONE',last_error='policy expiry; business undelivered' WHERE EXISTS (SELECT 1 FROM d2_inbox_disposition_v1 d WHERE d.command_id=? AND d.state='reserved' AND d.scope=reliable_inbox_v1.scope AND d.device_id=reliable_inbox_v1.device_id AND d.event_id=reliable_inbox_v1.event_id)`, id); err != nil {
		return err
	}
	_, err := tx.ExecContext(ctx, `UPDATE d2_inbox_disposition_v1 SET state='policy_expired' WHERE command_id=? AND state='reserved'`, id)
	return err
}

// Exact candidate namespace ownership: no partial/unknown shape is repaired.
func validateRetentionDispositionSchema(ctx context.Context, tx *sql.Tx) error {
	rows, err := tx.QueryContext(ctx, `SELECT name,sql FROM sqlite_master WHERE lower(name) GLOB 'd2_inbox_*' OR (lower(tbl_name)='d2_inbox_disposition_v1' AND sql IS NOT NULL)`)
	if err != nil {
		return err
	}
	defer rows.Close()
	normalize := func(s string) string {
		// Preserve quoted literals, CHECK constraints, and their case/spacing.
		// SQLite removes IF NOT EXISTS from the stored CREATE statement.
		return strings.TrimSpace(strings.Replace(s, "CREATE TABLE IF NOT EXISTS ", "CREATE TABLE ", 1))
	}
	for rows.Next() {
		var name, ddl string
		if err := rows.Scan(&name, &ddl); err != nil {
			return err
		}
		if name != "d2_inbox_disposition_v1" || normalize(ddl) != normalize(retentionDispositionSchema) {
			return errors.New("unsupported retention disposition schema; no automatic migration")
		}
	}
	return rows.Err()
}
