package sqlite

import (
	"context"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"strings"
	"time"
)

// These tables contain confirmation identities, never a second private body.
// Only the real new-command INSERT enrolls this protocol. A runtime restart
// cannot upgrade historical commands or fabricate their missing confirmations.
const query503ProtocolDDL = `CREATE TABLE query503_protocol_v1(command_id TEXT PRIMARY KEY,FOREIGN KEY(command_id) REFERENCES query_retention_enrollment_v1(command_id) ON DELETE CASCADE)`
const query503ReceiptDDL = `CREATE TABLE query503_receipt_v1(command_id TEXT NOT NULL,phase TEXT NOT NULL CHECK(phase IN ('body','result')),target TEXT NOT NULL,event_id TEXT NOT NULL,payload_digest TEXT NOT NULL,policy_version INTEGER NOT NULL,expires_at INTEGER NOT NULL,PRIMARY KEY(command_id,phase),UNIQUE(target,event_id),FOREIGN KEY(command_id) REFERENCES query503_protocol_v1(command_id) ON DELETE CASCADE)`

var ErrQuery503Receipt = errors.New("query503 durable confirmation unavailable")

func initQuery503ReceiptsTx(ctx context.Context, tx *sql.Tx) error {
	for _, ddl := range []string{query503ProtocolDDL, query503ReceiptDDL} {
		if _, err := tx.ExecContext(ctx, strings.Replace(ddl, "CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ", 1)); err != nil {
			return err
		}
		name := strings.Split(strings.TrimPrefix(ddl, "CREATE TABLE "), "(")[0]
		var actual string
		if err := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE name=? AND type='table'`, name).Scan(&actual); err != nil {
			return err
		}
		if actual != ddl {
			return errors.New("unsupported query503 confirmation schema")
		}
	}
	return nil
}

func (q *QueryRetention) UsesQuery503ReceiptsTx(ctx context.Context, tx *sql.Tx, id string) (bool, error) {
	if !q.options.durable503Receipts {
		return false, nil
	}
	var n int
	err := q.db.query(ctx, tx)(`SELECT count(*) FROM query503_protocol_v1 WHERE command_id=?`, id).Scan(&n)
	return n == 1, err
}
func (q *QueryRetention) UsesQuery503Receipts(ctx context.Context, id string) (bool, error) {
	return q.UsesQuery503ReceiptsTx(ctx, nil, id)
}

func valid503ReceiptIdentity(phase, event, digest string) bool {
	b, e := hex.DecodeString(digest)
	return (phase == "body" || phase == "result") && event != "" && len(event) <= 128 && e == nil && len(b) == 32 && digest == strings.ToLower(digest)
}

func (q *QueryRetention) query503GateTx(ctx context.Context, tx *sql.Tx, target, id string) (Command, QueryRetentionConfig, error) {
	var c Command
	var cfg QueryRetentionConfig
	enabled, err := q.UsesQuery503ReceiptsTx(ctx, tx, id)
	if err != nil {
		return c, cfg, err
	}
	if !enabled {
		return c, cfg, ErrQuery503Receipt
	}
	if err = q.ValidateEventOwnerTx(ctx, tx, target, id); err != nil {
		return c, cfg, err
	}
	c, err = q.enrolledCommandTx(ctx, tx, id)
	if err != nil {
		return c, cfg, err
	}
	if c.CommandType != 503 || c.Target != target {
		return c, cfg, ErrQuery503Receipt
	}
	cfg, err = q.configTx(ctx, tx)
	if err == nil && !cfg.Enabled {
		err = ErrQuery503Receipt
	}
	return c, cfg, err
}

func usable503Body(r QueryRetentionRecord, cfg QueryRetentionConfig, now time.Time) bool {
	return (r.DataState == "provisional" || r.DataState == "confirmed") && len(r.Body) > 0 && now.UnixMilli() < r.BodyExpires &&
		r.PolicyVersion >= cfg.LastDisabledVersion && r.DeliveryState != "suppressed" && r.DeliveryState != "expired"
}

// Query503ReceiptProbe is deliberately SELECT-only. It cannot admit a body,
// resolve a command, extend TTL, or restore an old delivery permission.
func (q *QueryRetention) Query503ReceiptProbe(ctx context.Context, target, id, phase, event, digest string, now time.Time) (bool, error) {
	if q.poisoned.Load() || !valid503ReceiptIdentity(phase, event, digest) {
		return false, ErrQuery503Receipt
	}
	tx, err := q.db.sql.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	_, cfg, err := q.query503GateTx(ctx, tx, target, id)
	if err != nil {
		return false, err
	}
	return q.query503ReceiptMatchTx(ctx, tx, target, id, phase, event, digest, cfg, now)
}
func (q *QueryRetention) query503ReceiptMatchTx(ctx context.Context, tx *sql.Tx, target, id, phase, event, digest string, cfg QueryRetentionConfig, now time.Time) (bool, error) {
	var t, e, d string
	var version, expires int64
	err := tx.QueryRowContext(ctx, `SELECT target,event_id,payload_digest,policy_version,expires_at FROM query503_receipt_v1 WHERE command_id=? AND phase=?`, id, phase).Scan(&t, &e, &d, &version, &expires)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if t != target || e != event || d != digest || version < cfg.LastDisabledVersion || now.UnixMilli() >= expires {
		return false, ErrQuery503Receipt
	}
	// Body confirmation ceases to be available when its retained evidence expires
	// or is rejected. A result confirmation states only that the real result was
	// committed; it is never permission to release a rejected/private body.
	if phase == "body" {
		r, err := q.rowTx(ctx, tx, id)
		if err != nil {
			return false, err
		}
		if !usable503Body(r, cfg, now) {
			return false, ErrQuery503Receipt
		}
	} else {
		r, err := q.rowTx(ctx, tx, id)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return false, err
		}
		if err == nil && (r.DataState == "conflict" || r.DataState == "terminal_conflict" || r.DataState == "expired" || now.UnixMilli() >= r.BodyExpires) {
			return false, ErrQuery503Receipt
		}
	}
	return true, nil
}

// CommitQuery503Receipt commits the phase effect and its confirmation together.
// applyResult must execute the real scheduler result inside this exact tx.
// Returning from this method successfully is the only authority to send ACK.
func (q *QueryRetention) CommitQuery503Receipt(ctx context.Context, target, id, phase, event, digest string, body json.RawMessage, success bool, now time.Time, applyResult func(*sql.Tx) error) error {
	if !valid503ReceiptIdentity(phase, event, digest) {
		return ErrQuery503Receipt
	}
	var rejected error
	err := q.transaction(ctx, func(tx *sql.Tx) error {
		if err := q.lock(ctx, tx); err != nil {
			return err
		}
		cmd, cfg, err := q.query503GateTx(ctx, tx, target, id)
		if err != nil {
			return err
		}
		// Preserve D2's conflict disposition before the stricter transport identity
		// check. A conflicting body commits suppression, but never a positive ACK.
		if phase == "body" {
			if _, e := q.rowTx(ctx, tx, id); e == nil {
				r, e := q.AdmitTx(ctx, tx, target, id, body, now, now)
				if e != nil {
					return e
				}
				if !usable503Body(r, cfg, now) {
					rejected = ErrQuery503Receipt
					return nil
				}
			} else if !errors.Is(e, sql.ErrNoRows) {
				return e
			}
		}
		if phase == "result" && ((cmd.State == "succeeded" && !success) || ((cmd.State == "failed" || cmd.State == "cancelled") && success)) {
			if e := q.MarkTerminalConflictTx(ctx, tx, id, now); e != nil {
				return e
			}
			rejected = ErrQuery503Receipt
			return nil
		}
		same, err := q.query503ReceiptMatchTx(ctx, tx, target, id, phase, event, digest, cfg, now)
		if err != nil {
			return err
		}
		if same {
			return nil
		}
		var oldDigest string
		err = tx.QueryRowContext(ctx, `SELECT payload_digest FROM inbound_events WHERE device_id=? AND event_id=?`, target, event).Scan(&oldDigest)
		// An identity processed by another protocol must never be adopted here.
		if err == nil {
			return ErrQuery503Receipt
		}
		if !errors.Is(err, sql.ErrNoRows) {
			return err
		}
		expires := now.Add(24 * time.Hour).UnixMilli()
		if phase == "body" {
			r, err := q.AdmitTx(ctx, tx, target, id, body, now, now)
			if err != nil {
				return err
			}
			if !usable503Body(r, cfg, now) {
				return ErrQuery503Receipt
			}
			expires = r.BodyExpires
		} else {
			if applyResult == nil {
				return ErrQuery503Receipt
			}
			if success {
				var n int
				if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM query503_receipt_v1 WHERE command_id=? AND phase='body' AND target=? AND expires_at>? AND policy_version>=?`, id, target, now.UnixMilli(), cfg.LastDisabledVersion).Scan(&n); err != nil {
					return err
				}
				if n != 1 {
					return ErrQuery503Receipt
				}
			}
			// A terminal command without this protocol's result row is not retroactive
			// result proof (including a previous manual or legacy reconciliation).
			if cmd.State == "succeeded" || cmd.State == "failed" || cmd.State == "cancelled" {
				return ErrQuery503Receipt
			}
			r, e := q.rowTx(ctx, tx, id)
			if success || !errors.Is(e, sql.ErrNoRows) {
				if e != nil {
					return e
				}
				if !usable503Body(r, cfg, now) {
					return ErrQuery503Receipt
				}
				expires = r.BodyExpires
			}
			if err := applyResult(tx); err != nil {
				return err
			}
			after, err := q.enrolledCommandTx(ctx, tx, id)
			if err != nil {
				return err
			}
			want := "failed"
			if success {
				want = "succeeded"
			}
			if after.State != want {
				return ErrQuery503Receipt
			}
		}
		if _, err = tx.ExecContext(ctx, `INSERT INTO query503_receipt_v1(command_id,phase,target,event_id,payload_digest,policy_version,expires_at) VALUES(?,?,?,?,?,?,?)`, id, phase, target, event, digest, cfg.Version, expires); err != nil {
			return err
		}
		_, err = tx.ExecContext(ctx, `INSERT INTO inbound_events(device_id,event_id,payload_digest,receipt,at) VALUES(?,?,?,'',?)`, target, event, digest, now.UnixMilli())
		return err
	})
	if err != nil {
		return err
	}
	return rejected
}
