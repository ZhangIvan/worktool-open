package sqlite

import (
	"context"
	"database/sql"
	"fmt"
	"strings"
	"time"
)

// This marker is written only by the new dead transition. Legacy dead rows are
// not adopted. Terminal status is persisted before audit so audit failure must
// never make a spent callback attempt dispatchable again.
const OutboxDeadAuditPending = "dead_audit_pending: "

func (db *DB) CompleteDeadOutboxAudit(ctx context.Context, id int64, now time.Time) error {
	return db.withTx(ctx, func(tx *sql.Tx) error {
		var command, status, last string
		var attempts int
		e := tx.QueryRowContext(ctx, `SELECT command_id,status,last_error,attempts FROM outbox WHERE id=?`, id).Scan(&command, &status, &last, &attempts)
		if e == sql.ErrNoRows {
			return nil
		}
		if e != nil {
			return e
		}
		if status != "dead" || !strings.HasPrefix(last, OutboxDeadAuditPending) {
			return nil
		}
		last = strings.TrimPrefix(last, OutboxDeadAuditPending)
		// Only fixed sender-generated categories are eligible; no body/error text is copied.
		if last != "transport error" && !validOutboxHTTPError(last) {
			return fmt.Errorf("invalid pending dead audit category")
		}
		if e = db.InsertAudit(ctx, tx, "outbox_dead_letter", command, fmt.Sprintf("id=%d attempts=%d lastError=%s", id, attempts, last), now); e != nil {
			return e
		}
		res, e := tx.ExecContext(ctx, `UPDATE outbox SET last_error=? WHERE id=? AND status='dead' AND last_error=?`, last, id, OutboxDeadAuditPending+last)
		return reliableOne(res, e)
	})
}
func validOutboxHTTPError(s string) bool {
	var code int
	var tail string
	n, _ := fmt.Sscanf(s, "http %d%s", &code, &tail)
	return n == 1 && code >= 100 && code <= 599 && s == fmt.Sprintf("http %d", code)
}

// Bounded, local-only recovery. It changes neither delivery status nor attempts.
func (db *DB) RecoverDeadOutboxAudits(ctx context.Context, now time.Time) error {
	rows, e := db.QueryDump(ctx, `SELECT id FROM outbox WHERE status='dead' AND substr(last_error,1,?)=? ORDER BY id LIMIT 32`, len(OutboxDeadAuditPending), OutboxDeadAuditPending)
	if e != nil {
		return e
	}
	for _, r := range rows {
		var id int64
		if _, e = fmt.Sscan(r[0], &id); e != nil {
			return e
		}
		if e = db.CompleteDeadOutboxAudit(ctx, id, now); e != nil {
			return e
		}
	}
	return nil
}
