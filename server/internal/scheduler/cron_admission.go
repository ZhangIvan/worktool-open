package scheduler

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

const cronClaimLease = time.Minute
const cronRecoveryHorizon = 24 * time.Hour

var errCronSuperseded = errors.New("scheduler/cron: admission superseded")

type cronAudit struct{ kind, subject, detail string }
type cronAdmission struct {
	job        sqlite.CronJob
	occurrence sqlite.CronOccurrence
	expr       *CronExpr
	audits     []cronAudit
	approval   *sqlite.Approval
	finished   bool
}

func cronDigest(j sqlite.CronJob) string {
	b, _ := json.Marshal([]any{j.JobID, j.Tenant, j.Actor, j.Target, j.CommandType, j.Payload, j.CronExpr, j.RiskClass, j.ApprovalID, j.NextFireAt.UnixMilli()})
	return hashHex(string(b))
}
func cronKey(j sqlite.CronJob) string {
	return fmt.Sprintf("cron-%s-%d", j.JobID, j.NextFireAt.UnixMilli())
}
func cronTerminal(state string) bool {
	return state == "committed" || state == "rejected" || state == "skipped_inflight" || state == "cancelled"
}

// claimCron durably records started intent before any quota/breaker side effect.
func (s *Service) claimCron(ctx context.Context, job sqlite.CronJob, expr *CronExpr, now time.Time) (*cronAdmission, string, error) {
	var admission *cronAdmission
	var replay string
	err := s.withCronMutation(ctx, nil, func(tx *sql.Tx) error {
		// Acquire write serialization before reads; never promote a stale read snapshot.
		if _, e := tx.ExecContext(ctx, `UPDATE cron_job_versions SET revision=revision WHERE job_id=?`, job.JobID); e != nil {
			return e
		}
		prior, exists, e := s.db.GetCronOccurrenceTx(ctx, tx, job.JobID, job.NextFireAt.UnixMilli())
		if e != nil {
			return e
		}
		if exists && cronTerminal(prior.State) {
			if prior.Digest != cronDigest(job) {
				return fmt.Errorf("scheduler/cron: terminal slot identity mismatch")
			}
			if prior.State == "committed" {
				replay = prior.CommandID
			}
			return nil
		}
		cur, ok, e := s.db.GetCronJobTx(ctx, tx, job.JobID)
		if e != nil {
			return e
		}
		if !ok || !cur.Enabled || cronDigest(cur) != cronDigest(job) {
			return nil
		}
		rev, e := s.db.CronRevisionTx(ctx, tx, job.JobID)
		if e != nil {
			return e
		}
		o, exists, e := s.db.GetCronOccurrenceTx(ctx, tx, job.JobID, job.NextFireAt.UnixMilli())
		if e != nil {
			return e
		}
		if exists {
			if cronTerminal(o.State) {
				if o.State == "committed" {
					replay = o.CommandID
				}
				return nil
			}
			if o.State == "manual_review" {
				return nil
			}
			if o.Digest != cronDigest(cur) || o.Revision != rev {
				return s.manualCronTx(ctx, tx, o, "job_revision_changed", now)
			}
			if now.UnixMilli()-o.CreatedMS >= cronRecoveryHorizon.Milliseconds() {
				return s.manualCronTx(ctx, tx, o, "recovery_horizon_exceeded", now)
			}
			if (o.State == "claimed" && o.LeaseMS > now.UnixMilli()) || (o.State == "retry_wait" && o.NextAttemptMS > now.UnixMilli()) {
				return nil
			}
			o.Fence++
			o.Attempts++
			o.State = "claimed"
			o.LeaseMS = now.Add(cronClaimLease).UnixMilli()
			if deadline := o.CreatedMS + cronRecoveryHorizon.Milliseconds(); o.LeaseMS > deadline {
				o.LeaseMS = deadline
			}
			o.UpdatedMS = now.UnixMilli()
			if _, e = tx.ExecContext(ctx, `UPDATE cron_occurrences SET state='claimed',fence=?,attempts=?,lease_ms=?,updated_ms=? WHERE job_id=? AND scheduled_ms=?`, o.Fence, o.Attempts, o.LeaseMS, o.UpdatedMS, o.JobID, o.ScheduledMS); e != nil {
				return e
			}
		} else {
			// Another pending slot cannot be displaced by a changed next_fire value.
			var pending int
			if e = tx.QueryRowContext(ctx, `SELECT count(*) FROM cron_occurrences WHERE job_id=? AND state IN ('claimed','retry_wait','manual_review')`, job.JobID).Scan(&pending); e != nil {
				return e
			}
			if pending != 0 {
				var oldSlot int64
				if e = tx.QueryRowContext(ctx, `SELECT scheduled_ms FROM cron_occurrences WHERE job_id=? AND state IN ('claimed','retry_wait','manual_review')`, job.JobID).Scan(&oldSlot); e != nil {
					return e
				}
				old, ok, e := s.db.GetCronOccurrenceTx(ctx, tx, job.JobID, oldSlot)
				if e != nil {
					return e
				}
				if !ok {
					return fmt.Errorf("scheduler/cron: inconsistent pending slot")
				}
				if old.State != "manual_review" {
					return s.manualCronTx(ctx, tx, old, "pending_slot_cursor_mismatch", now)
				}
				return nil
			}
			o = sqlite.CronOccurrence{JobID: job.JobID, ScheduledMS: job.NextFireAt.UnixMilli(), Digest: cronDigest(job), Revision: rev, State: "claimed", Fence: 1, Attempts: 1, LeaseMS: now.Add(cronClaimLease).UnixMilli(), NextAttemptMS: now.UnixMilli(), CreatedMS: now.UnixMilli(), UpdatedMS: now.UnixMilli()}
			if _, e = tx.ExecContext(ctx, `INSERT INTO cron_occurrences(job_id,scheduled_ms,digest,revision,state,fence,attempts,lease_ms,next_attempt_ms,created_ms,updated_ms) VALUES(?,?,?,?,?,?,?,?,?,?,?)`, o.JobID, o.ScheduledMS, o.Digest, o.Revision, o.State, o.Fence, o.Attempts, o.LeaseMS, o.NextAttemptMS, o.CreatedMS, o.UpdatedMS); e != nil {
				return e
			}
			// Migration recovery ignores generic expiry but verifies actual command input.
			key := cronKey(job)
			storedHash, id, _, _, found, e := s.db.IdempotencyGet(ctx, tx, idempotencyKey(SubmitRequest{Tenant: job.Tenant, Actor: job.Actor, Operation: "cron.fire", Key: key}))
			if e != nil {
				return e
			}
			if found {
				cmd, present, e := s.db.GetCommandForUpdate(ctx, tx, id)
				if e != nil {
					return e
				}
				risk := job.RiskClass
				if risk == "" {
					risk = ClassifyRisk(job.CommandType)
				}
				hasE01, e := s.db.HasEventEdge(ctx, tx, id, "E01")
				if e != nil {
					return e
				}
				if !present || !hasE01 || storedHash != hashHex(key) || cmd.Target != job.Target || cmd.CommandType != job.CommandType || cmd.Payload != job.Payload || cmd.RiskClass != risk || cmd.DryRun {
					return s.manualCronTx(ctx, tx, o, "legacy_idempotency_unverifiable", now)
				}
				a := &cronAdmission{job: job, occurrence: o, expr: expr}
				if e = s.finishCronTx(ctx, tx, a, "committed", id, "legacy_committed_recovered", now); e != nil {
					return e
				}
				replay = id
				return nil
			}
			legacy, e := s.db.CronLegacyOriginTx(ctx, tx, job.JobID)
			if e != nil {
				return e
			}
			if legacy && now.Sub(job.NextFireAt) >= cronRecoveryHorizon {
				return s.manualCronTx(ctx, tx, o, "legacy_slot_outside_recovery_horizon", now)
			}
		}
		admission = &cronAdmission{job: job, occurrence: o, expr: expr}
		return nil
	})
	return admission, replay, err
}
func (s *Service) manualCronTx(ctx context.Context, tx *sql.Tx, o sqlite.CronOccurrence, reason string, now time.Time) error {
	if _, e := tx.ExecContext(ctx, `UPDATE cron_occurrences SET state='manual_review',reason=?,updated_ms=?,fence=fence+1 WHERE job_id=? AND scheduled_ms=?`, reason, now.UnixMilli(), o.JobID, o.ScheduledMS); e != nil {
		return e
	}
	return s.db.InsertAudit(ctx, tx, "cron_manual_review", o.JobID, reason, now)
}

// fenceCronTx is the first finalization write. A losing worker cannot enqueue.
func (s *Service) fenceCronTx(ctx context.Context, tx *sql.Tx, a *cronAdmission, now time.Time) (bool, error) {
	o := a.occurrence
	res, e := tx.ExecContext(ctx, `UPDATE cron_occurrences SET updated_ms=updated_ms WHERE job_id=? AND scheduled_ms=? AND state='claimed' AND fence=?`, o.JobID, o.ScheduledMS, o.Fence)
	if e != nil {
		return false, e
	}
	n, e := res.RowsAffected()
	if e != nil || n == 0 {
		return false, e
	}
	j, ok, e := s.db.GetCronJobTx(ctx, tx, o.JobID)
	if e != nil {
		return false, e
	}
	if !ok || !j.Enabled {
		return false, s.manualCronTx(ctx, tx, o, "job_disabled_or_deleted", now)
	}
	rev, e := s.db.CronRevisionTx(ctx, tx, o.JobID)
	if e != nil {
		return false, e
	}
	if rev != o.Revision || cronDigest(j) != o.Digest {
		return false, s.manualCronTx(ctx, tx, o, "job_revision_changed", now)
	}
	if now.UnixMilli()-o.CreatedMS >= cronRecoveryHorizon.Milliseconds() {
		return false, s.manualCronTx(ctx, tx, o, "recovery_horizon_exceeded", now)
	}
	return true, nil
}
func (s *Service) finishCronTx(ctx context.Context, tx *sql.Tx, a *cronAdmission, state, id, reason string, now time.Time) error {
	// T3.8 时区归一：next_fire 按任务声明区的本地墙钟计算（DST 缺口顺延/
	// 重复取首次，NextWithDST 两规则）；UTC（存量）路径逐字节等价。落库
	// AdvanceCronJobFireTx 恒绝对纪元毫秒。存储值损坏（不可加载区）fail-safe
	// 回落 UTC（写侧校验拒收，此路径仅防御手工改库）。
	loc, lerr := time.LoadLocation(a.job.Timezone)
	if lerr != nil {
		loc = time.UTC
	}
	next, dstNote, ok := a.expr.NextWithDST(now.In(loc))
	if !ok {
		return fmt.Errorf("scheduler/cron: no next time")
	}
	if _, e := tx.ExecContext(ctx, `UPDATE cron_occurrences SET state=?,command_id=?,reason=?,updated_ms=? WHERE job_id=? AND scheduled_ms=? AND fence=?`, state, id, reason, now.UnixMilli(), a.job.JobID, a.occurrence.ScheduledMS, a.occurrence.Fence); e != nil {
		return e
	}
	if dstNote != "" {
		if e := s.insertDSTAudit(ctx, tx, a.job.JobID, dstNote, now); e != nil {
			return e
		}
	}
	lastFire := now
	if state == "skipped_inflight" && a.job.LastFireAt.Valid {
		lastFire = a.job.LastFireAt.Time
	}
	changed, e := s.db.AdvanceCronJobFireTx(ctx, tx, a.job.JobID, a.job.NextFireAt, id, lastFire, next)
	if e != nil {
		return e
	}
	if !changed {
		return errCronSuperseded
	}
	a.finished = true
	return nil
}
func (s *Service) cronRecordedResult(ctx context.Context, a *cronAdmission) (string, error) {
	o, ok, e := s.db.GetCronOccurrenceTx(ctx, nil, a.job.JobID, a.occurrence.ScheduledMS)
	if e != nil {
		return "", e
	}
	if !ok {
		return "", fmt.Errorf("scheduler/cron: missing occurrence")
	}
	if o.State == "committed" {
		return o.CommandID, nil
	}
	return "", nil
}
func (s *Service) runCronAdmission(ctx context.Context, job sqlite.CronJob, expr *CronExpr, now time.Time) (string, error) {
	a, replay, e := s.claimCron(ctx, job, expr, now)
	if e != nil || a == nil {
		return replay, e
	}
	skipped := false
	e = s.withCronMutation(ctx, nil, func(tx *sql.Tx) error {
		valid, e := s.fenceCronTx(ctx, tx, a, s.Now().UTC())
		if e != nil || !valid {
			skipped = true
			return e
		}
		if job.LastCommandID == "" {
			return nil
		}
		prev, ok, e := s.db.GetCommandForUpdate(ctx, tx, job.LastCommandID)
		if e != nil {
			return e
		}
		if ok && !s.m.IsTerminal(prev.State) {
			if e = s.finishCronTx(ctx, tx, a, "skipped_inflight", job.LastCommandID, "inflight", now); e != nil {
				return e
			}
			skipped = true
			return s.db.InsertAudit(ctx, tx, "cron_skip_inflight", job.JobID, fmt.Sprintf("previous command %s remains %s", prev.CommandID, prev.State), now)
		}
		return nil
	})
	if e != nil {
		return s.recoverCronError(ctx, a, e)
	}
	if skipped {
		return "", nil
	}
	risk := job.RiskClass
	if risk == "" {
		risk = ClassifyRisk(job.CommandType)
	}
	key := cronKey(job)
	res, e := s.submit(ctx, SubmitRequest{Tenant: job.Tenant, Actor: job.Actor, Operation: "cron.fire", Key: key, Target: job.Target, CommandType: job.CommandType, Payload: job.Payload, RiskClass: risk, ApprovalID: job.ApprovalID, ParamsFingerprint: key}, a)
	if e == nil {
		return res.CommandID, nil
	}
	if errors.Is(e, errCronSuperseded) {
		return s.cronRecordedResult(ctx, a)
	}
	var ge *GuardError
	var reject *submitRejection
	business := errors.As(e, &ge) || errors.As(e, &reject) || errors.Is(e, ErrRiskFrozen) || errors.Is(e, ErrIdempotencyConflict)
	if !business {
		return s.recoverCronError(ctx, a, e)
	}
	return s.rejectCronAdmission(ctx, a, e)
}

func (s *Service) rejectCronAdmission(ctx context.Context, a *cronAdmission, submitErr error) (string, error) {
	job := a.job
	var ge *GuardError
	errors.As(submitErr, &ge)
	e := s.withCronMutation(ctx, nil, func(tx *sql.Tx) error {
		now := s.Now().UTC()
		valid, e := s.fenceCronTx(ctx, tx, a, now)
		if e != nil || !valid {
			return e
		}
		if a.approval != nil {
			if e = s.db.InsertApprovalTx(ctx, tx, *a.approval); e != nil {
				return e
			}
		}
		for _, audit := range a.audits {
			if e = s.db.InsertAudit(ctx, tx, audit.kind, audit.subject, audit.detail, now); e != nil {
				return e
			}
		}
		if ge != nil && ge.Code == ErrCodeRateLimited && a.occurrence.Attempts > 1 {
			next := now.Add(s.guard.cfg.L1Window)
			deadline := time.UnixMilli(a.occurrence.CreatedMS).Add(cronRecoveryHorizon)
			if next.After(deadline) {
				next = deadline
			}
			if _, e = tx.ExecContext(ctx, `UPDATE cron_occurrences SET state='retry_wait',reason='rate_limited_retry',next_attempt_ms=?,updated_ms=? WHERE job_id=? AND scheduled_ms=? AND fence=?`, next.UnixMilli(), now.UnixMilli(), job.JobID, a.occurrence.ScheduledMS, a.occurrence.Fence); e != nil {
				return e
			}
			return s.db.InsertAudit(ctx, tx, "cron_fire_deferred", job.JobID, "retry waiting for L1 quota", now)
		}
		if e = s.finishCronTx(ctx, tx, a, "rejected", "", fmt.Sprintf("%T", submitErr), now); e != nil {
			return e
		}
		return s.db.InsertAudit(ctx, tx, "cron_fire_rejected", job.JobID, fmt.Sprintf("submit rejected: %v", submitErr), now)
	})
	if e != nil {
		return s.recoverCronError(ctx, a, e)
	}
	return "", nil
}

// Reconcile under a new write transaction, not an unproven absence read. If the
// previous COMMIT won, its terminal outcome wins; otherwise fence the next attempt.
func (s *Service) recoverCronError(ctx context.Context, a *cronAdmission, cause error) (string, error) {
	var id string
	e := s.withCronMutation(ctx, nil, func(tx *sql.Tx) error {
		if _, e := tx.ExecContext(ctx, `UPDATE cron_occurrences SET updated_ms=updated_ms WHERE job_id=? AND scheduled_ms=?`, a.job.JobID, a.occurrence.ScheduledMS); e != nil {
			return e
		}
		o, ok, e := s.db.GetCronOccurrenceTx(ctx, tx, a.job.JobID, a.occurrence.ScheduledMS)
		if e != nil {
			return e
		}
		if !ok {
			return fmt.Errorf("scheduler/cron: missing recovery intent")
		}
		if cronTerminal(o.State) {
			if o.State == "committed" {
				id = o.CommandID
			}
			return nil
		}
		if o.State == "claimed" && o.Fence == a.occurrence.Fence {
			_, e = tx.ExecContext(ctx, `UPDATE cron_occurrences SET state='retry_wait',reason='storage_or_unknown_outcome',next_attempt_ms=?,updated_ms=? WHERE job_id=? AND scheduled_ms=? AND fence=?`, s.Now().UTC().UnixMilli(), s.Now().UTC().UnixMilli(), o.JobID, o.ScheduledMS, o.Fence)
			return e
		}
		return nil
	})
	if e != nil {
		return "", errors.Join(cause, e)
	}
	if id != "" {
		return id, nil
	}
	return "", cause
}

func (s *Service) flushCronAuditsTx(ctx context.Context, tx *sql.Tx, a *cronAdmission, now time.Time) error {
	for _, audit := range a.audits {
		if err := s.db.InsertAudit(ctx, tx, audit.kind, audit.subject, audit.detail, now); err != nil {
			return err
		}
	}
	return nil
}
