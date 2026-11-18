package scheduler

import (
	"context"
	"database/sql"
	"errors"

	"cn.worktool.open/server/internal/wire"
)

// ErrResultSourceTarget deliberately exposes neither command existence nor target.
var ErrResultSourceTarget = errors.New("scheduler: result source target mismatch")
var ErrNilSourceResult = errors.New("scheduler: nil source result")

// HandleResultFromTarget binds an ordinary result to the caller's canonical
// connection target. The caller supplies the target resolved for the connection,
// never an identity claimed by receipt metadata or rawMsg.
// Exact nonempty equality does not bind a robot, tenant, pairing generation, or
// individual dispatch within the same target. Existing command-specific checks
// still run in the shared result handler.
// Legacy HandleResult remains source-unrestricted for internal callers; journal
// reconciliation (904) now binds entries to the authenticated session target.
// As with HandleResult, retention expiry maintenance occurs independently before
// the result transaction, even when the result is rejected.
func (s *Service) HandleResultFromTarget(ctx context.Context, sourceTarget, commandID string, r *wire.ExecResult) (string, error) {
	if s.QueryRetention != nil {
		if err := s.QueryRetention.Sweep(ctx, s.Now().UTC()); err != nil {
			return "", err
		}
	}
	var state string
	err := s.withTx(ctx, func(tx *sql.Tx) error {
		cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
		if err != nil {
			return err
		}
		if !ok || commandID == "" || sourceTarget == "" || sourceTarget != cmd.Target {
			return ErrResultSourceTarget
		}
		if r == nil {
			return ErrNilSourceResult
		}
		// The shared implementation rereads within this same transaction. No state,
		// event, outbox, receipt audit or breaker operation precedes the binding guard.
		state, err = s.handleResultTx(ctx, tx, commandID, r)
		return err
	})
	return state, err
}
