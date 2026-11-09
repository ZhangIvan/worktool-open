package scheduler

import (
	"context"
	"database/sql"
	"errors"
	"fmt"

	"cn.worktool.open/server/internal/wire"
)

type query503DurableContextKey struct{}

// The unexported context marker cannot be populated by wire metadata. All other
// entry points refuse to resolve protocol-enrolled 503 without this transaction.
func (s *Service) HandleQuery503DurableResult(ctx context.Context, target, id, event, digest string, r *wire.ExecResult) error {
	if s.QueryRetention == nil || r == nil || r.Type != 503 || r.TimeCost < 0 {
		return errors.New("invalid durable503 result")
	}
	ctx = context.WithValue(ctx, query503DurableContextKey{}, true)
	applied := false
	now := s.Now().UTC()
	err := s.QueryRetention.CommitQuery503Receipt(ctx, target, id, "result", event, digest, nil, r.ErrorCode == 0, now, func(tx *sql.Tx) error {
		_, err := s.handleResultTxMode(ctx, tx, id, r, false)
		applied = err == nil
		return err
	})
	if err != nil || !applied {
		return err
	}
	// Like the ordinary breaker this remains process-local, not crash-recovered.
	// Only a confirmed first COMMIT contributes; failed/uncertain transactions,
	// duplicates and read-only probes cannot pollute its samples.
	prev, next, tripped := s.breaker.Record(now, r.ErrorCode == 0)
	if tripped || (prev == BreakerHalfOpen && next == BreakerClosed) {
		kind := "circuit_breaker_closed"
		if tripped {
			kind = "circuit_breaker_open"
		}
		return s.db.InsertAudit(ctx, nil, kind, id, fmt.Sprintf("%s→%s after committed query503 result", prev, next), now)
	}
	return nil
}
