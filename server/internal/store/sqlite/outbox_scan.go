package sqlite

import (
	"context"
	"time"
)

// DueOutboxWindow scans one bounded ID interval. through=0 starts a finite
// round at the current maximum ID; arrivals beyond it wait for the next round.
// This is not an atomic claim or a lease: the existing single-worker contract applies.
func (db *DB) DueOutboxWindow(ctx context.Context, now time.Time, limit int, after, through int64) ([]OutboxItem, int64, error) {
	if through == 0 {
		if err := db.sql.QueryRowContext(ctx, `SELECT COALESCE(MAX(id),0) FROM outbox`).Scan(&through); err != nil {
			return nil, 0, err
		}
	}
	rows, err := db.sql.QueryContext(ctx, `SELECT id, command_id, kind, payload, attempts, next_attempt, status, last_error, created_at, updated_at, http_status
 FROM outbox WHERE status='pending' AND next_attempt<=? AND id>? AND id<=? ORDER BY id LIMIT ?`, now.UnixMilli(), after, through, limit)
	if err != nil {
		return nil, through, err
	}
	defer rows.Close()
	items, err := collectOutbox(rows)
	return items, through, err
}
