package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strconv"
	"time"
)

// HandleReliableResultTx only changes SQL state inside the caller's transaction.
// A historical terminal row without a reliable result binding is NOT upgraded.
func (s *Service) HandleReliableResultTx(ctx context.Context, tx *sql.Tx, deviceID, commandID string, r *wire.ExecResult, rawPayload json.RawMessage) (string, error) {
	cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
	if err != nil {
		return "", err
	}
	if !ok || cmd.Target != deviceID || cmd.CommandType != r.Type {
		return "", errors.New("reliable result command scope/type mismatch")
	}
	if cmd.CommandType == 505 {
		var items []json.RawMessage
		if json.Unmarshal(rawPayload, &items) != nil || len(items) != 1 {
			return "", errors.New("invalid recent query receipt frame")
		}
		if err := sqlite.ValidateRecentQueryReceipt(items[0], commandID); err != nil {
			return "", err
		}
	}
	if s.QueryRetention != nil {
		enrolled, e := s.QueryRetention.IsEnrolledTx(ctx, tx, commandID)
		if e != nil {
			return "", e
		}
		if enrolled {
			if e = s.QueryRetention.ValidateEventOwnerTx(ctx, tx, deviceID, commandID); e != nil {
				return "", e
			}
		}
	}
	canonical, err := wire.ReliableCanonical(rawPayload)
	if err != nil {
		return "", err
	}
	// Check trustworthy contradictory terminal evidence before any prior-ledger
	// or historical-terminal early return. Return success only to commit the
	// suppression evidence, without upgrading the old receipt binding/state.
	conflict, err := s.markQueryReceiptConflictTx(ctx, tx, cmd, r)
	if err != nil {
		return "", err
	}
	if conflict {
		return cmd.State, nil
	}
	identity := string(canonical)
	var prior string
	err = tx.QueryRowContext(ctx, `SELECT identity FROM reliable_result_v1 WHERE command_id=?`, commandID).Scan(&prior)
	if err == nil {
		if prior != identity {
			if s.QueryRetention != nil {
				enrolled, e := s.QueryRetention.IsEnrolledTx(ctx, tx, commandID)
				if e != nil {
					return "", e
				}
				if enrolled {
					if e = s.QueryRetention.MarkTerminalConflictTx(ctx, tx, commandID, s.Now()); e != nil {
						return "", e
					}
					return cmd.State, nil
				}
			}
			return "", sqlite.ErrReliableConflict
		}
		if cmd.State != "succeeded" && cmd.State != "failed" {
			return "", errors.New("result ledger/state inconsistency")
		}
		return cmd.State, nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return "", err
	}
	if cmd.State == "succeeded" || cmd.State == "failed" || cmd.State == "cancelled" {
		return "", errors.New("historical terminal result has no reliable binding; held")
	}
	state, err := s.handleResultTxMode(ctx, tx, commandID, r, false)
	if err != nil {
		return "", err
	}
	res, err := tx.ExecContext(ctx, `INSERT INTO reliable_result_v1(command_id,identity,at,success,dry_run) VALUES(?,?,?,?,?)`, commandID, identity, s.Now().UnixMilli(), r.ErrorCode == 0, cmd.DryRun)
	if err != nil {
		return "", err
	}
	n, err := res.RowsAffected()
	if err != nil || n != 1 {
		return "", fmt.Errorf("result ledger insert rows %d: %v", n, err)
	}
	return state, nil
}

// ReliableBreakerProjection rebuilds only the synthetic namespace's committed
// risk evidence. Mixed legacy/live breaker projection is a production rollout
// blocker; this candidate has no production enable path.
func (s *Service) ReliableBreakerProjection(ctx context.Context) (*Breaker, error) {
	rows, err := s.db.QueryDump(ctx, `SELECT at,success FROM reliable_result_v1 WHERE dry_run=0 ORDER BY at,command_id`)
	if err != nil {
		return nil, err
	}
	b := NewBreaker(DefaultBreakerConfig())
	b.SetClock(s.Now)
	for _, row := range rows {
		at, err := strconv.ParseInt(row[0], 10, 64)
		if err != nil {
			return nil, err
		}
		b.Record(time.UnixMilli(at), row[1] == "1")
	}
	return b, nil
}

// Shared by ordinary and reliable result paths. A terminal contradiction cannot
// rewrite command execution history or retract a permit already in flight.
func (s *Service) markQueryReceiptConflictTx(ctx context.Context, tx *sql.Tx, cmd sqlite.Command, r *wire.ExecResult) (bool, error) {
	if s.QueryRetention == nil || (cmd.CommandType != 514 && cmd.CommandType != 508 && cmd.CommandType != 239 && cmd.CommandType != 503 && cmd.CommandType != 505 && cmd.CommandType != 506 && cmd.CommandType != 507) || r.Type != cmd.CommandType {
		return false, nil
	}
	if cmd.State != "succeeded" && cmd.State != "failed" && cmd.State != "cancelled" {
		return false, nil
	}
	// Also cover internal caller-owned terminal paths. Ordinary/reliable owners
	// independently maintain expiry before entering a transaction that can fail.
	if err := s.QueryRetention.ReleaseTx(ctx, tx, cmd.CommandID, s.Now()); err != nil {
		if err = s.retentionPoisonTolerant(ctx, tx, cmd.CommandID, "conflict_release", err); err != nil {
			return false, err
		}
	}
	if (r.ErrorCode == 0 && cmd.State == "succeeded") || (r.ErrorCode != 0 && cmd.State == "failed") {
		return false, nil
	}
	enrolled, err := s.QueryRetention.IsEnrolledTx(ctx, tx, cmd.CommandID)
	if err != nil || !enrolled {
		return false, err
	}
	if err := s.QueryRetention.MarkTerminalConflictTx(ctx, tx, cmd.CommandID, s.Now()); err != nil {
		if err = s.retentionPoisonTolerant(ctx, tx, cmd.CommandID, "terminal_conflict", err); err != nil {
			return false, err
		}
	}
	return true, nil
}
