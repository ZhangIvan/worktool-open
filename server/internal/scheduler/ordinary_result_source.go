package scheduler

import (
	"context"
	"database/sql"
	"errors"
	"time"

	"cn.worktool.open/server/internal/wire"
)

// ErrResultSourceTarget deliberately exposes neither command existence nor target.
var ErrResultSourceTarget = errors.New("scheduler: result source target mismatch")
var ErrNilSourceResult = errors.New("scheduler: nil source result")

// resultSweepMinInterval 为结果前保留期清理的最小间隔（进程级节流，按注入时钟评估）。
const resultSweepMinInterval = 2 * time.Second

// sweepRetentionBeforeResult 在结果事务前执行保留期过期维护——**尽力而为且节流**。
//
// 2026-11-23 事故根因面：实时结果路径（网关读循环同步调用）此前把 Sweep 当硬前置，
// 而 Sweep 是 O(保留查询数) 的写事务串（lock→capture 清理→全表扫描→逐行 ReleaseTx）。
// 主机资源劣化或任一行数据出错时 Sweep 失败/超慢，实时 exec_result 被整体拒绝或
// 拖过 45s 会话读超时——仅日志、无回执；而重连 journal 重放路径不过 Sweep 照常
// 对账，形成「实时全灭、重连补进」。此处：①失败只审计不吞结果；②2s 内不重复清理。
func (s *Service) sweepRetentionBeforeResult(ctx context.Context, commandID string) {
	if s.QueryRetention == nil {
		return
	}
	now := s.Now().UTC()
	s.sweepMu.Lock()
	if !s.lastSweep.IsZero() && now.Sub(s.lastSweep) < resultSweepMinInterval {
		s.sweepMu.Unlock()
		return
	}
	s.lastSweep = now
	s.sweepMu.Unlock()
	if err := s.QueryRetention.Sweep(ctx, now); err != nil {
		_ = s.db.InsertAudit(ctx, nil, "retention_sweep_failed", commandID,
			"sweep skipped; result still processed: "+err.Error(), now)
	}
}

// HandleResultFromTarget binds an ordinary result to the caller's canonical
// connection target. The caller supplies the target resolved for the connection,
// never an identity claimed by receipt metadata or rawMsg.
// Exact nonempty equality does not bind a robot, tenant, pairing generation, or
// individual dispatch within the same target. Existing command-specific checks
// still run in the shared result handler.
// Legacy HandleResult remains source-unrestricted for internal callers; journal
// reconciliation (904) now binds entries to the authenticated session target.
// Retention expiry maintenance runs (throttled, best-effort) before the result
// transaction; its failure is audited and never blocks the result.
func (s *Service) HandleResultFromTarget(ctx context.Context, sourceTarget, commandID string, r *wire.ExecResult) (string, error) {
	s.sweepRetentionBeforeResult(ctx, commandID)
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
