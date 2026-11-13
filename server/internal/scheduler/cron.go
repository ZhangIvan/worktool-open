// cron 定时任务（FR-38：定时触发指令/群发；任务卡 T3.2）。
//
// 定时调度属服务端（docs/02 §5.2 事实源分工；端侧仅事件触发规则与模式 A 本地
// cron）。任务到点经统一命令管线 Submit 入队（E01），复用全部投递/幂等/风控语义：
//   - 幂等：每次触发的幂等键 = "cron-<jobId>-<计划触发时刻>"（崩溃重启后重复
//     Tick 同一计划时刻命中幂等重放，不重复副作用）；
//   - L2 任务：创建时须绑定常设审批（Recurring=true），每次触发复验审批仍
//     approved，失效即跳过 + 审计；
//   - 堆积保护：上次触发指令尚未终态（离线设备积压）时跳过本次触发 + 审计，
//     next_fire 照常推进。
package scheduler

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"time"
	// 嵌入 tzdata 数据库（T3.8）：IANA 命名时区解析不依赖宿主机 zoneinfo
	// （Windows/精简容器无系统 tz 数据时 LoadLocation 仍可复现），任务时区
	// 语义跨部署一致。约 +450KB 二进制（ADR-02 单二进制可接受）。
	_ "time/tzdata"

	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// CronJobInput 为创建定时任务的输入。
type CronJobInput struct {
	Name        string
	Tenant      string
	Actor       string
	Target      string // 统一目标键（v2 deviceId / v1:robotId）
	CommandType int
	Payload     string // list[0] 原文 JSON（与单发指令同一校验）
	CronExpr    string // 5 字段
	RiskClass   string // 空 = 按类型分级
	ApprovalID  string // L2 任务必填（常设审批）
	// Timezone 为任务声明的时区（T3.8，docs/17 §2）：仅命名 IANA 时区 + "UTC"；
	// 空 = UTC（现状兼容）。拒 "Local"（随宿主机漂移，不可复现）。触发按该区
	// 本地墙钟计算（DST 缺口顺延/重复取首次），落库恒绝对纪元毫秒。
	Timezone string
}

// ValidateCronTimezone 校验并归一时区取值（创建/更新侧统一门）：空 → "UTC"；
// "Local" / 不可加载乱串 → 输入错误（400 口径，不落库不重算）。
func ValidateCronTimezone(tz string) (string, error) {
	if tz == "" {
		return "UTC", nil
	}
	if tz == "Local" {
		return "", fmt.Errorf("scheduler/cron: timezone %q 拒收（Local 随宿主机漂移不可复现；仅命名 IANA 时区 + UTC）", tz)
	}
	if _, err := time.LoadLocation(tz); err != nil {
		return "", fmt.Errorf("scheduler/cron: timezone %q 非法（须为可加载的 IANA 命名时区，如 Asia/Shanghai）: %w", tz, err)
	}
	return tz, nil
}

// CronInputError distinguishes caller input rejection from storage failure.
type CronInputError struct{ Err error }

func (e *CronInputError) Error() string { return e.Err.Error() }
func (e *CronInputError) Unwrap() error { return e.Err }

// CreateCronJob 创建任务（表达式解析 + 首次 next_fire 计算 + L2 审批复验）。
func (s *Service) CreateCronJob(ctx context.Context, in CronJobInput) (sqlite.CronJob, error) {
	return s.createCronJob(ctx, in, nil)
}

// CreateAuthorizedAdminCronJob preserves the scheduler validation pipeline and
// commits both required audit records with the currently authorized mutation.
func (s *Service) CreateAuthorizedAdminCronJob(ctx context.Context, in CronJobInput, adminHash string) (sqlite.CronJob, error) {
	return s.createCronJob(ctx, in, &adminHash)
}

func (s *Service) withCronMutation(ctx context.Context, adminHash *string, fn func(*sql.Tx) error) error {
	if adminHash != nil {
		return s.db.WithAuthorizedAdminMutation(ctx, *adminHash, fn)
	}
	tx, err := s.db.Tx(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := fn(tx); err != nil {
		return err
	}
	return tx.Commit()
}

func (s *Service) createCronJob(ctx context.Context, in CronJobInput, adminHash *string) (sqlite.CronJob, error) {
	job, dstNote, err := s.prepareCronJob(in, s.Now)
	if err != nil {
		return sqlite.CronJob{}, err
	}
	err = s.withCronMutation(ctx, adminHash, func(tx *sql.Tx) error {
		return s.insertCronJob(ctx, tx, in, job, adminHash != nil, dstNote)
	})
	if err != nil {
		return sqlite.CronJob{}, err
	}
	return job, nil
}

// CreateIdempotentAuthorizedAdminCronJob is wired only for an explicitly present
// Admin creation key. The same real validation/insertion path is used, but job
// allocation occurs only after the authenticated store finds no prior receipt.
// This digest is ordinary business JSON, not the transport/JCS canonicalizer.
// Payload bytes are intentionally exact; callers must retain their original
// request for a same-intent retry. No request body is copied into the receipt.
func (s *Service) CreateIdempotentAuthorizedAdminCronJob(ctx context.Context, in CronJobInput, adminHash, key string) (sqlite.CronCreationResult, error) {
	// Timezone 参与意图摘要（T3.8）：时区改变 next_fire 语义，同一意图键下
	// 换时区 = 变参（摘要不符 → 冲突拒绝）。
	raw, err := json.Marshal([]any{in.Name, in.Tenant, in.Actor, in.Target, in.CommandType, in.Payload, in.CronExpr, in.RiskClass, in.ApprovalID, in.Timezone})
	if err != nil {
		return sqlite.CronCreationResult{}, err
	}
	return s.db.CreateAuthorizedCronCreation(ctx, adminHash, key, hashHex(string(raw)), s.Now, func(tx *sql.Tx, now time.Time) (sqlite.CronJob, error) {
		job, dstNote, err := s.prepareCronJob(in, func() time.Time { return now })
		if err != nil {
			return sqlite.CronJob{}, err
		}
		if err := s.insertCronJob(ctx, tx, in, job, true, dstNote); err != nil {
			return sqlite.CronJob{}, err
		}
		return job, nil
	})
}

// prepareCronJob 校验并组装任务行；返回任务 + 首次 next_fire 的 DST 归一注记
// （空 = 无调整；creation 审计随 insertCronJob 落库）。
func (s *Service) prepareCronJob(in CronJobInput, clock func() time.Time) (sqlite.CronJob, string, error) {
	expr, err := ParseCron(in.CronExpr)
	if err != nil {
		return sqlite.CronJob{}, "", &CronInputError{Err: err}
	}
	timezone, err := ValidateCronTimezone(in.Timezone)
	if err != nil {
		return sqlite.CronJob{}, "", &CronInputError{Err: err}
	}
	if (in.CommandType == 508 || in.CommandType == 514) && !s.db.ExtendedQueryEnabled(in.CommandType) {
		return sqlite.CronJob{}, "", &CronInputError{Err: fmt.Errorf("QUERY_RESULTS_UNAVAILABLE")}
	}
	if in.CommandType == 239 && !s.db.Query239Enabled() {
		return sqlite.CronJob{}, "", &CronInputError{Err: fmt.Errorf("QUERY239_UNAVAILABLE: attached QR retention must be explicitly enabled")}
	}
	if err := validatePayload(in.CommandType, in.Payload); err != nil {
		return sqlite.CronJob{}, "", &CronInputError{Err: err}
	}
	risk := in.RiskClass
	if risk == "" {
		risk = ClassifyRisk(in.CommandType) // 恒 L0/L1/L2（未登记→L2 fail-closed，docs/01 FR-53 裁决②）
	}
	// Preserve the legacy clock sampling point after validation/classification.
	// The keyed path supplies the timestamp already observed under its writer lock.
	now := clock().UTC()
	// 时区归一（T3.8）：next 按任务声明区的本地墙钟计算；UTC（空值/存量）路径
	// 逐字节等价。落库转绝对时刻（UnixMilli），永不存本地墙钟。
	loc, lerr := time.LoadLocation(timezone)
	if lerr != nil {
		return sqlite.CronJob{}, "", &CronInputError{Err: fmt.Errorf("scheduler/cron: timezone %q 加载失败: %w", timezone, lerr)}
	}
	next, dstNote, ok := expr.NextWithDST(now.In(loc))
	if !ok {
		return sqlite.CronJob{}, "", &CronInputError{Err: fmt.Errorf("scheduler/cron: 表达式 %q 在 8 个日历年内无可触发时刻", in.CronExpr)}
	}
	job := sqlite.CronJob{
		JobID:       s.newID(),
		Name:        in.Name,
		Tenant:      in.Tenant,
		Actor:       in.Actor,
		Target:      in.Target,
		CommandType: in.CommandType,
		Payload:     in.Payload,
		CronExpr:    in.CronExpr,
		RiskClass:   risk,
		ApprovalID:  in.ApprovalID,
		Enabled:     true,
		NextFireAt:  next,
		CreatedAt:   now,
		Timezone:    timezone,
	}
	return job, dstNote, nil
}

// insertCronJob 落任务行 + 审计（cron_job_created 记 tz=<zone>，T3.8）；
// dstNote 非空时另落 cron_dst_skipped/cron_dst_ambiguous（首次 next_fire 的
// DST 归一证据——该次归一发生在创建时，审计随创建同事务）。
func (s *Service) insertCronJob(ctx context.Context, tx *sql.Tx, in CronJobInput, job sqlite.CronJob, admin bool, dstNote string) error {
	if job.RiskClass == RiskL2 {
		if in.ApprovalID == "" {
			return &GuardError{Code: ErrCodeApprovalNeeded,
				Msg: "L2 定时任务须绑定常设审批（Recurring=true）后创建（FR-53）"}
		}
		a, ok, err := s.db.GetApprovalTx(ctx, tx, in.ApprovalID)
		if err != nil {
			return err
		}
		if !ok || a.Status != "approved" || !a.Recurring {
			return &GuardError{Code: ErrCodeApprovalMismatch,
				Msg: fmt.Sprintf("绑定审批 %s 须为 approved 且常设（Recurring）", in.ApprovalID)}
		}
		if a.ParamsDigest != ApprovalDigest(in.Target, in.CommandType, in.Payload) {
			return &GuardError{Code: ErrCodeApprovalMismatch,
				Msg: "绑定审批参数指纹与任务参数不一致"}
		}
	}
	if err := s.db.InsertCronJobTx(ctx, tx, job); err != nil {
		return err
	}
	if err := s.db.InsertAudit(ctx, tx, "cron_job_created", job.JobID,
		fmt.Sprintf("name=%s target=%s type=%d expr=%s risk=%s tz=%s next=%s", in.Name, in.Target, in.CommandType, in.CronExpr, job.RiskClass, job.Timezone, job.NextFireAt.UTC().Format(time.RFC3339)), job.CreatedAt); err != nil {
		return err
	}
	if dstNote != "" {
		if err := s.insertDSTAudit(ctx, tx, job.JobID, dstNote, job.CreatedAt); err != nil {
			return err
		}
	}
	if admin {
		return s.db.InsertAudit(ctx, tx, "admin_cron_job_created", job.JobID, "管理面创建定时任务 name="+in.Name+" expr="+in.CronExpr+" tz="+job.Timezone, job.CreatedAt)
	}
	return nil
}

// insertDSTAudit 按 NextWithDST 注解落 DST 归一审计（skipped/ambiguous 两类）。
func (s *Service) insertDSTAudit(ctx context.Context, tx *sql.Tx, jobID, note string, at time.Time) error {
	kind := "cron_dst_skipped"
	if len(note) >= 9 && note[:9] == "ambiguous" {
		kind = "cron_dst_ambiguous"
	}
	return s.db.InsertAudit(ctx, tx, kind, jobID, note, at)
}

// CronJobs 列出全部任务（运维/测试）。
func (s *Service) CronJobs(ctx context.Context) ([]sqlite.CronJob, error) { return s.db.CronJobs(ctx) }

// GetCronJob 取单条任务（管理面详情/启停前置校验）。
func (s *Service) GetCronJob(ctx context.Context, jobID string) (sqlite.CronJob, bool, error) {
	return s.db.GetCronJob(ctx, jobID)
}

// DeleteCronJob 删除任务（审计留痕；历史触发的指令行保留——审计不可毁）。
func (s *Service) DeleteCronJob(ctx context.Context, jobID, by string) error {
	return s.deleteCronJob(ctx, jobID, by, nil)
}
func (s *Service) DeleteAuthorizedAdminCronJob(ctx context.Context, jobID, by, adminHash string) error {
	return s.deleteCronJob(ctx, jobID, by, &adminHash)
}
func (s *Service) deleteCronJob(ctx context.Context, jobID, by string, adminHash *string) error {
	return s.withCronMutation(ctx, adminHash, func(tx *sql.Tx) error {
		deleted, err := s.db.DeleteCronJobTx(ctx, tx, jobID)
		if err != nil {
			return err
		}
		if !deleted {
			return sqlite.ErrNotFound
		}
		return s.db.InsertAudit(ctx, tx, "cron_job_deleted", jobID, "by="+by, s.Now().UTC())
	})
}

// PreviewCronNexts 解析表达式并预览 after 之后至多 n 次触发时刻（管理面创建前
// 预览；解析失败原样返回 ParseCron 错误）。纯函数，不落库。
func PreviewCronNexts(expr string, after time.Time, n int) ([]time.Time, error) {
	if n < 1 {
		n = 1
	}
	if n > 10 {
		n = 10
	}
	parsed, err := ParseCron(expr)
	if err != nil {
		return nil, err
	}
	out := make([]time.Time, 0, n)
	t := after
	for i := 0; i < n; i++ {
		next, ok := parsed.Next(t)
		if !ok {
			break
		}
		out = append(out, next)
		t = next
	}
	return out, nil
}

// SetCronJobEnabled 启停任务（审计留痕）。
func (s *Service) SetCronJobEnabled(ctx context.Context, jobID string, enabled bool, by string) error {
	return s.setCronJobEnabled(ctx, jobID, enabled, by, nil)
}
func (s *Service) SetAuthorizedAdminCronJobEnabled(ctx context.Context, jobID string, enabled bool, by, adminHash string) error {
	return s.setCronJobEnabled(ctx, jobID, enabled, by, &adminHash)
}
func (s *Service) setCronJobEnabled(ctx context.Context, jobID string, enabled bool, by string, adminHash *string) error {
	return s.withCronMutation(ctx, adminHash, func(tx *sql.Tx) error {
		if err := s.db.SetCronJobEnabledTx(ctx, tx, jobID, enabled); err != nil {
			return err
		}
		state := "disabled"
		if enabled {
			state = "enabled"
		}
		return s.db.InsertAudit(ctx, tx, "cron_job_"+state, jobID, "by="+by, s.Now().UTC())
	})
}

// TickCron 执行一次到期扫描：到期任务逐条触发（Submit 入队）并推进 next_fire。
// 返回本次触发产生的 commandId 列表。可重入（幂等键防重复副作用）。
func (s *Service) TickCron(ctx context.Context) ([]string, error) {
	now := s.Now().UTC()
	due, err := s.db.DueCronJobs(ctx, now, 64)
	if err != nil {
		return nil, err
	}
	exprs := map[string]*CronExpr{}
	var fired []string
	for _, job := range due {
		expr, ok := exprs[job.CronExpr]
		if !ok {
			parsed, err := ParseCron(job.CronExpr)
			if err != nil {
				return fired, fmt.Errorf("scheduler/cron: 任务 %s 表达式损坏 %q: %w", job.JobID, job.CronExpr, err)
			}
			exprs[job.CronExpr] = parsed
			expr = parsed
		}
		commandID, err := s.fireCronJob(ctx, job, expr, now)
		if err != nil {
			return fired, err
		}
		if commandID != "" {
			fired = append(fired, commandID)
		}
	}
	return fired, nil
}

// fireCronJob 触发单个任务（堆积保护 → L2 审批复验 → Submit → 推进 next_fire）。
func (s *Service) fireCronJob(ctx context.Context, job sqlite.CronJob, expr *CronExpr, now time.Time) (string, error) {
	return s.runCronAdmission(ctx, job, expr, now)
}

// RunCronScheduler 周期扫描入口（main 挂 goroutine；间隔默认 15s，最小粒度=1 分钟）。
// 活性登记（W-ops /readyz）：启动即写 cronPeriodMs/cronLastTickMs（首个周期前
// readyz 不误报 not_started），此后每周期刷新 lastTick——探针超 3×周期判停摆。
func (s *Service) RunCronScheduler(ctx context.Context, interval time.Duration) error {
	if interval <= 0 {
		interval = 15 * time.Second
	}
	s.cronPeriodMs.Store(interval.Milliseconds())
	s.MarkCronTick()
	t := time.NewTicker(interval)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-t.C:
			s.MarkCronTick()
			if _, err := s.TickCron(ctx); err != nil {
				if errors.Is(err, context.Canceled) {
					return err
				}
				// 单任务失败不终止调度循环（审计已留痕）
				continue
			}
		}
	}
}

// MarkCronTick 登记一次 cron 循环唤醒时刻（RunCronScheduler 启动时与每周期调用；
// 原子写——/readyz 探针并发读）。
func (s *Service) MarkCronTick() { s.cronLastTickMs.Store(time.Now().UnixMilli()) }

// CronLoopLiveness 返回 cron 循环活性快照（lastTickMs, periodMs 毫秒；
// periodMs=0 = 循环从未启动）。
func (s *Service) CronLoopLiveness() (lastTickMs, periodMs int64) {
	return s.cronLastTickMs.Load(), s.cronPeriodMs.Load()
}

// newID 生成业务行 ID（复用 wire UUID 生成器）。
func (s *Service) newID() string { return wire.NewUUID() }
