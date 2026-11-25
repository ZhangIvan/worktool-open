// Package scheduler 实现统一命令管线（docs/02-ARCHITECTURE.md §4 scheduler 行；
// 任务卡 T2.3：按 protocol/state-transitions.csv 表驱动状态机调度指令生命周期）。
//
// 崩溃恢复语义：RecoverInflight() 在启动时把 dispatched/acked/running
// 无持久结果证据的指令经 E06/E07/E08 迁入 execution_unknown（只登记对账，
// 禁止超时推断成败——三原则①，docs/02 §5.1）。
package scheduler

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// 风险等级（docs/01 FR-53「分级裁决（2026-11-03，CR-R1-0）」权威口径：L0/L1/L2，
// 原 L3 命名废止——L3 ≡ 裁决前的"L0 普通"代码别称，统一为 L0；未登记类型按 L2
// fail-closed（裁决②），登记后方可降级）。
const (
	RiskL0 = "L0" // 普通（已实现指令基线，裁决③）
	RiskL1 = "L1" // 批量发送/转发、建群、拉人（含加好友）
	RiskL2 = "L2" // 解散群、删联系人、清队列；未登记类型 fail-closed 兜底
)

// 边 ID 常量（CSV 权威件 ID 引用；证据留痕判定用，不复述边表语义）。
const (
	edgeTransportAck = "E05"
	edgeExecStart    = "E09"
)

// 错误语义。
var (
	// ErrIdempotencyConflict：同幂等键变参（state-policy#idempotency.same_key_diff_params）。
	ErrIdempotencyConflict = errors.New("scheduler: 幂等键冲突：同键变参（409 IDEMPOTENCY_CONFLICT）")
	// ErrRiskFrozen：FR-53 冻结——同风险级存在 pending execution_unknown。
	ErrRiskFrozen = errors.New("scheduler: 指令冻结：同风险级存在待核 execution_unknown（FR-53）")
	// ErrOrphanResult：结果到达时指令无可迁移路径（如 queued 未下发即回执；仅审计）。
	ErrOrphanResult = errors.New("scheduler: 孤儿结果：指令无可迁移路径（仅审计留痕）")
)

// Service 为统一命令管线（单连接 SQLite：所有写路径经 withTx 串行）。
type Service struct {
	QueryRetention *sqlite.QueryRetention // Set only by the synthetic candidate assembly.
	db             *sqlite.DB
	m              *statemachine.Machine
	guard          *guard
	breaker        *Breaker
	// Now 为可注入时钟（TTL 扫描/幂等窗/墓碑保留期测试用）。
	Now func() time.Time

	// cron 循环活性（W-ops /readyz 探针）：cronPeriodMs 由 RunCronScheduler 启动
	// 时登记（0=循环未启动），cronLastTickMs 每次唤醒刷新（UnixMilli）。原子读写
	// ——探针与循环 goroutine 并发。
	cronPeriodMs   atomic.Int64
	cronLastTickMs atomic.Int64

	// 结果前保留期清理的节流状态（见 sweepRetentionBeforeResult）：sweepMu 保护
	// lastSweep；节流窗以注入时钟 s.Now() 评估（测试可推进时钟解除节流）。
	sweepMu   sync.Mutex
	lastSweep time.Time
}

// New 创建管线服务。
func New(db *sqlite.DB, m *statemachine.Machine) *Service {
	s := &Service{
		db:      db,
		m:       m,
		guard:   newGuard(DefaultGuardConfig()),
		breaker: NewBreaker(DefaultBreakerConfig()),
		Now:     time.Now,
	}
	s.breaker.SetClock(func() time.Time { return s.Now().UTC() })
	return s
}

// Machine 返回底层状态机。
func (s *Service) Machine() *statemachine.Machine { return s.m }

// Breaker 透出全局熔断器（状态查询/人工复位；FR-53）。
func (s *Service) Breaker() *Breaker { return s.breaker }

// SubmitRequest 为指令提交（E01 enqueue / E02 reject 入口；REST 兼容层 T3.2 接线）。
type SubmitRequest struct {
	OwnerScope  *sqlite.CommandAdmissionScope `json:"-"` // Server authentication evidence, not payload.
	Tenant      string
	Actor       string
	Operation   string
	Key         string // 幂等四元组 key 段（空 = 不启用幂等）
	Target      string // v2 deviceId 或 v1:robotId
	CommandType int
	Payload     string // list[0] JSON 对象原文
	RiskClass   string // 空 = 按类型分级（ClassifyRisk：已实现=L0 基线、未登记→L2 fail-closed）
	// ApprovalID 为 L2 指令携带的审批号（空 = 登记待审批并返回 APPROVAL_REQUIRED；FR-53）。
	ApprovalID string
	// DryRun 为干跑标记（FR-54：不下发设备，服务端沿同一状态机产出报告）。
	DryRun bool
	// ParamsFingerprint 参与幂等“同键变参”判定的参数指纹（默认取 Payload）。
	ParamsFingerprint string
	// BatchID/ChildKey 为批量合同行标识（T3.7，docs/17 §1；空 = 非批量指令，
	// 现状语义不变）。childKey 由提交方行级生成，随行落 commands（batch_id,
	// child_key）——网络中断后同一行携原 childKey 重试 = 幂等重放返回原
	// commandId（幂等四元组 tenant|actor|batch.row|childKey），变参即 409。
	BatchID  string
	ChildKey string
}

// SubmitResult 为提交结果。
type SubmitResult struct {
	CommandID  string
	State      string
	Replay     bool   // 幂等命中（同键同参返回原响应，重试安全）
	ApprovalID string // State=awaiting_approval 时携带（L2 待审批）
}

// Submit 落一条指令：E01 enqueue（幂等键占用 + 事件/审计同事务）或 E02 reject（仅审计）。
// FR-53 门链（T3.2）：熔断 → L2 审批 → L1 白名单/限速 → 风险冻结。
func (s *Service) Submit(ctx context.Context, req SubmitRequest) (SubmitResult, error) {
	return s.submit(ctx, req, nil)
}
func (s *Service) submit(ctx context.Context, req SubmitRequest, admission *cronAdmission) (SubmitResult, error) {
	if s.db.ImmutableRobotOwnershipEnabled() {
		if !req.OwnerScope.MatchesTenant(req.Tenant) {
			return SubmitResult{}, sqlite.ErrCommandRobotOwnerCandidate
		}
		if err := s.db.ValidateCommandAdmissionScope(ctx, nil, req.OwnerScope); err != nil {
			return SubmitResult{}, err
		}
	}
	reject := func(now time.Time, reason string) (SubmitResult, error) {
		if admission == nil {
			return s.reject(ctx, now, reason)
		}
		detail, _ := json.Marshal(map[string]string{"reason": reason})
		admission.audits = append(admission.audits, cronAudit{"command_reject", "", string(detail)})
		return SubmitResult{}, &submitRejection{Err: fmt.Errorf("scheduler: 指令被拒绝（E02）: %s", reason)}
	}
	rejectGuard := func(now time.Time, ge *GuardError) (SubmitResult, error) {
		if admission == nil {
			return s.rejectGuard(ctx, now, ge)
		}
		detail, _ := json.Marshal(map[string]string{"gate": ge.Code, "reason": ge.Msg})
		admission.audits = append(admission.audits, cronAudit{"command_reject", "", string(detail)})
		return SubmitResult{}, ge
	}
	now := s.Now().UTC()
	if req.CommandType == 203 {
		var body map[string]json.RawMessage
		if json.Unmarshal([]byte(req.Payload), &body) == nil {
			if _, reserved := body[wire.OrdinarySendAuthorityField]; reserved {
				return reject(now, "ordinary send authority field is reserved")
			}
		}
	}
	if (req.CommandType == 514 || req.CommandType == 508) && !s.db.ExtendedQueryEnabled(req.CommandType) {
		return reject(now, "QUERY_RESULTS_UNAVAILABLE: controlled result retention must be explicitly enabled")
	}
	if req.CommandType == 239 && !s.db.Query239Enabled() {
		return reject(now, "QUERY239_UNAVAILABLE: attached QR retention must be explicitly enabled")
	}
	risk := req.RiskClass
	unregistered := false // 未登记类型按 L2 fail-closed（docs/01 FR-53 裁决②，CR-R1-0 收尾）
	if risk == "" {
		risk = ClassifyRisk(req.CommandType) // 恒返回 L0/L1/L2（未登记→L2）
		unregistered = riskUnregistered(req.CommandType)
	}
	// 静态校验（E02 guard：schema/约束失败即拒绝，不下发不入队）
	if req.Target == "" {
		return reject(now, "target 为空")
	}
	if err := validatePayload(req.CommandType, req.Payload); err != nil {
		return reject(now, err.Error())
	}

	idemKey := idempotencyKey(req)
	params := req.ParamsFingerprint
	if params == "" {
		params = req.Payload
	}
	paramsHash := hashHex(params)
	window := time.Duration(s.m.Policy().Idempotency.WindowHours) * time.Hour

	// 幂等重放判定先于 FR-53 门链（CR-t32-T3.2-R2，spec §5.6.1「同键同参→返回原
	// 响应」重试安全）：合法重试不得被熔断/审批消费/白名单收紧/限速计数拦截——
	// 只有**新提交**才走门链。并发窗口内的漏网者仍由下方事务内重查兜底。
	if idemKey != "" && admission == nil {
		have, prevCmd, _, createdAt, ok, err := s.db.IdempotencyGet(ctx, nil, idemKey)
		if err != nil {
			return SubmitResult{}, err
		}
		if ok && s.Now().UTC().Sub(createdAt) <= window {
			if have != paramsHash {
				return SubmitResult{}, fmt.Errorf("%w：key=%s", ErrIdempotencyConflict, idemKey)
			}
			if s.db.ImmutableRobotOwnershipEnabled() {
				if err := s.db.ValidateCommandReplayOwner(ctx, nil, prevCmd, req.OwnerScope); err != nil {
					return SubmitResult{}, err
				}
			}
			return SubmitResult{CommandID: prevCmd, State: "queued", Replay: true}, nil
		}
	}

	// FR-53 全局熔断：open 期间自动暂停——新提交一律 E02（仅审计），冷却后 half-open 放行试探
	if ok, retryAfter := s.breaker.Allow(); !ok {
		return rejectGuard(now, &GuardError{Code: ErrCodeCircuitOpen,
			Msg: fmt.Sprintf("全局熔断开启（错误率阈值触发自动暂停，FR-53），冷却剩余 %s", retryAfter.Truncate(time.Second))})
	}

	// FR-53 L2 审批门：无审批 → 登记 pending 审批并返回 APPROVAL_REQUIRED（不产生指令）
	if risk == RiskL2 && req.ApprovalID == "" {
		reason := "L2 危险指令（FR-53）自动登记待审批"
		if unregistered {
			// 未登记类型按 L2 fail-closed（裁决②）：以「未登记」为理由标记（审计 + 审批行）
			reason = fmt.Sprintf("类型 %d 未登记（docs/01 FR-53 分级裁决②：未登记默认按 L2 fail-closed，分级表登记后方可降级）", req.CommandType)
			if admission != nil {
				admission.audits = append(admission.audits, cronAudit{"risk_unregistered", req.Target, reason})
			} else if err := s.db.InsertAudit(ctx, nil, "risk_unregistered", req.Target, reason, now); err != nil {
				return SubmitResult{}, err
			}
		}
		approvalInput := ApprovalRequestInput{
			Tenant: req.Tenant, Actor: req.Actor, Target: req.Target,
			CommandType: req.CommandType, Payload: req.Payload,
			Reason: reason,
		}
		var a sqlite.Approval
		var err error
		if admission == nil {
			a, err = s.RequestApproval(ctx, approvalInput)
		} else {
			a = s.newApproval(approvalInput, now)
			admission.approval = &a
			admission.audits = append(admission.audits, cronAudit{"approval_requested", a.ApprovalID, fmt.Sprintf("actor=%s target=%s type=%d recurring=%v reason=%s", a.Actor, a.Target, a.CommandType, a.Recurring, a.Reason)})
		}
		if err != nil {
			return SubmitResult{}, err
		}
		msg := fmt.Sprintf("L2 指令须独立 approver 确认（FR-53）：审批 %s 已登记待决议", a.ApprovalID)
		if unregistered {
			msg = fmt.Sprintf("L2 指令须独立 approver 确认（FR-53，未登记类型 fail-closed，docs/01 裁决②）：审批 %s 已登记待决议", a.ApprovalID)
		}
		return SubmitResult{State: "awaiting_approval", ApprovalID: a.ApprovalID}, &GuardError{
			Code: ErrCodeApprovalNeeded,
			Msg:  msg,
		}
	}
	var l2Approval sqlite.Approval // L2 携审批提交的审批行（一次性消费在入队事务内，见下）
	if risk == RiskL2 {
		a, err := s.verifyApproval(ctx, req.ApprovalID, req)
		if err != nil {
			var ge *GuardError
			if errors.As(err, &ge) {
				return rejectGuard(now, ge)
			}
			return SubmitResult{}, err
		}
		l2Approval = a
	}

	// FR-53 接收人白名单：**所有携带收件人字段的指令**（不限风险级——P0-1 修复，
	// 2026-11-04 外部审计实锤：规范字段 203（L0）旁路）。checkWhitelist 内部对
	// 无收件人载荷直接放行（审计留痕），对形态不可识别 fail-closed；每目标限速
	// （默认 10/min）仍仅 L1。
	if err := s.checkWhitelist(ctx, req.Target, req.Payload, admission); err != nil {
		var ge *GuardError
		if errors.As(err, &ge) {
			return rejectGuard(now, ge)
		}
		return SubmitResult{}, err
	}
	if risk == RiskL1 {
		if !s.guard.allowL1Rate(req.Target, now) {
			return rejectGuard(now, &GuardError{Code: ErrCodeRateLimited,
				Msg: fmt.Sprintf("L1 指令限速：目标 %s 超出 %d 条/%s（FR-53 默认限速）",
					req.Target, s.guard.cfg.L1MaxPerTx, s.guard.cfg.L1Window)})
		}
	}

	// SR-11：外链资源域白名单（fileUrl/fileBase64 中的 URL 域名仅允许显式登记的域，
	// 默认零白名单=全拒；AUD-G 阻断项修复——docs/09 P5 预演发现）。对全部风险级生效。
	if err := s.checkFileURLDomains(ctx, req.Payload); err != nil {
		var ge *GuardError
		if errors.As(err, &ge) {
			return rejectGuard(now, ge)
		}
		return SubmitResult{}, err
	}

	// FR-53 冻结：同风险级存在 pending execution_unknown → 拒绝新提交
	if risk == RiskL1 || risk == RiskL2 {
		pending, err := s.db.PendingUnknownRisk(ctx)
		if err != nil {
			return SubmitResult{}, err
		}
		if pending[risk] > 0 {
			return SubmitResult{}, fmt.Errorf("%w：risk=%s pending=%d", ErrRiskFrozen, risk, pending[risk])
		}
	}

	commandID := wire.NewUUID()
	var replay bool
	err := s.withTx(ctx, func(tx *sql.Tx) error {
		if admission != nil {
			valid, err := s.fenceCronTx(ctx, tx, admission, s.Now().UTC())
			if err != nil || !valid {
				return err
			}
			// Recheck the approval at the final admission boundary, without a nil-tx read.
			if risk == RiskL2 && req.ApprovalID != "" {
				current, ok, err := s.db.GetApprovalTx(ctx, tx, req.ApprovalID)
				if err != nil {
					return err
				}
				if !ok {
					return &GuardError{Code: ErrCodeApprovalMismatch, Msg: "cron approval no longer exists"}
				}
				if err := validateApproval(current, req); err != nil {
					return err
				}
				if !current.Recurring {
					return &GuardError{Code: ErrCodeApprovalMismatch, Msg: "cron requires standing approval"}
				}
			}
		}
		// 并发兜底：早前重放判定与门链之间可能有同键新提交抢先入队
		//（命中即返回原响应，不再消费审批/不重复入队）。
		if idemKey != "" {
			have, prevCmd, _, createdAt, ok, err := s.db.IdempotencyGet(ctx, tx, idemKey)
			if err != nil {
				return err
			}
			if ok && s.Now().UTC().Sub(createdAt) <= window {
				if have != paramsHash {
					return ErrIdempotencyConflict
				}
				if s.db.ImmutableRobotOwnershipEnabled() {
					if err := s.db.ValidateCommandReplayOwner(ctx, tx, prevCmd, req.OwnerScope); err != nil {
						return err
					}
				}
				replay = true // 同键同参 → 返回原响应（重试安全）
				commandID = prevCmd
				if admission != nil {
					if err := s.flushCronAuditsTx(ctx, tx, admission, now); err != nil {
						return err
					}
					return s.finishCronTx(ctx, tx, admission, "committed", commandID, "idempotent_replay", s.Now().UTC())
				}
				return nil
			}
		}
		cmd := sqlite.Command{
			CommandID:   commandID,
			Target:      req.Target,
			CommandType: req.CommandType,
			Payload:     req.Payload,
			State:       "created",
			RiskClass:   risk,
			DryRun:      req.DryRun,
			CreatedAt:   now,
			BatchID:     req.BatchID,
			ChildKey:    req.ChildKey,
		}
		if s.db.ImmutableRobotOwnershipEnabled() {
			if err := s.db.InsertCommandWithRobotOwnerCandidate(ctx, tx, cmd, req.OwnerScope); err != nil {
				return err
			}
			if cmd.CommandType == 203 && !cmd.DryRun {
				if err := s.db.InsertOrdinarySendAuthority(ctx, tx, cmd, QueuedTTLDefault); err != nil {
					return err
				}
			}
		} else if err := s.db.InsertCommand(ctx, tx, cmd); err != nil {
			return err
		}
		edge, ok := s.m.EdgeFor("created", "enqueue")
		if !ok {
			return fmt.Errorf("scheduler: 边集缺 E01（created→queued）")
		}
		if err := s.applyEdge(ctx, tx, &cmd, edge, "提交入队", now); err != nil {
			return err
		}
		if idemKey != "" {
			if err := s.db.IdempotencyPut(ctx, tx, idemKey, paramsHash, commandID, "", now); err != nil {
				return err
			}
		}
		// 一次性审批消费与 E01 入队**同事务**（CR-t32-T3.2-R3）：此前独立 UPDATE 在
		// 入队前执行，后续任一步失败（同键变参/风险冻结/DB 错误）会把审批烧掉而指令
		// 未入队。入队成功才消费；整体回滚即不消费。并发抢先消费（0 行生效）fail-closed。
		if risk == RiskL2 && req.ApprovalID != "" && !l2Approval.Recurring {
			consumed, err := s.db.ConsumeApprovalTx(ctx, tx, req.ApprovalID, now)
			if err != nil {
				return err
			}
			if !consumed {
				return &GuardError{Code: ErrCodeApprovalMismatch,
					Msg: fmt.Sprintf("审批 %s 已被并发消费（FR-53 一次性审批与单次提交绑定）", req.ApprovalID)}
			}
		}
		commandID = cmd.CommandID
		if admission != nil {
			if err := s.flushCronAuditsTx(ctx, tx, admission, now); err != nil {
				return err
			}
			return s.finishCronTx(ctx, tx, admission, "committed", commandID, "enqueued", s.Now().UTC())
		}
		return nil
	})
	if err != nil {
		if admission != nil {
			var ge *GuardError
			if errors.As(err, &ge) {
				_, err = rejectGuard(now, ge)
			}
		}
		if errors.Is(err, ErrIdempotencyConflict) {
			return SubmitResult{}, fmt.Errorf("%w：key=%s", ErrIdempotencyConflict, idemKey)
		}
		return SubmitResult{}, err
	}
	if admission != nil && !admission.finished {
		return SubmitResult{}, errCronSuperseded
	}
	return SubmitResult{CommandID: commandID, State: "queued", Replay: replay}, nil
}

// submitRejection marks a completed static business rejection, not a storage error.
type submitRejection struct{ Err error }

func (e *submitRejection) Error() string { return e.Err.Error() }
func (e *submitRejection) Unwrap() error { return e.Err }

// reject 走 E02（created→failed，仅审计，不下发不入队）。
func (s *Service) reject(ctx context.Context, now time.Time, reason string) (SubmitResult, error) {
	detail, _ := json.Marshal(map[string]string{"reason": reason})
	if err := s.db.InsertAudit(ctx, nil, "command_reject", "", string(detail), now); err != nil {
		return SubmitResult{}, err
	}
	return SubmitResult{}, &submitRejection{Err: fmt.Errorf("scheduler: 指令被拒绝（E02）: %s", reason)}
}

// rejectGuard 为 FR-53 门拒绝的 E02 留痕（仅审计，不入队；类型化错误供 REST 层映射）。
func (s *Service) rejectGuard(ctx context.Context, now time.Time, ge *GuardError) (SubmitResult, error) {
	detail, _ := json.Marshal(map[string]string{"gate": ge.Code, "reason": ge.Msg})
	if err := s.db.InsertAudit(ctx, nil, "command_reject", "", string(detail), now); err != nil {
		return SubmitResult{}, err
	}
	return SubmitResult{}, ge
}

func validatePayload(commandType int, payload string) error {
	if CommandUnavailable(commandType) {
		return fmt.Errorf("COMMAND_UNAVAILABLE: type %d has no confirmed execution contract", commandType)
	}
	if commandType < 11 || commandType > 999 {
		return fmt.Errorf("commandType %d 越界（11~999）", commandType)
	}
	var probe map[string]json.RawMessage
	if err := json.Unmarshal([]byte(payload), &probe); err != nil {
		return fmt.Errorf("payload 非 JSON 对象: %w", err)
	}
	raw, ok := probe["type"]
	if !ok {
		return fmt.Errorf("payload 缺 type 字段")
	}
	var t int
	if err := json.Unmarshal(raw, &t); err != nil || t != commandType {
		return fmt.Errorf("payload.type(%d) 与 commandType(%d) 不一致", t, commandType)
	}
	return nil
}

func idempotencyKey(req SubmitRequest) string {
	if req.Key == "" {
		return ""
	}
	return strings.Join([]string{req.Tenant, req.Actor, req.Operation, req.Key}, "|")
}

func hashHex(s string) string {
	sum := sha256.Sum256([]byte(s))
	return hex.EncodeToString(sum[:])
}

// QueuedForTarget 取目标待下发指令（gateway 在会话就绪后拉取）。
func (s *Service) QueuedForTarget(ctx context.Context, target string, limit int) ([]sqlite.Command, error) {
	return s.db.QueuedForTargetSince(ctx, target, limit, s.Now().UTC().Add(-QueuedTTLDefault))
}

// MarkDispatched 落 E03（queued→dispatched）：网关已实际发送帧后调用
// （先发送后留痕：发送后崩溃 → 指令仍 queued → 新会话补发，at-least-once）。
func (s *Service) MarkDispatched(ctx context.Context, commandID string, epoch, seq int64, eventID string) error {
	now := s.Now().UTC()
	return s.withTx(ctx, func(tx *sql.Tx) error {
		cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
		if err != nil {
			return err
		}
		if !ok {
			return fmt.Errorf("scheduler: 指令 %s 不存在（dispatch）", commandID)
		}
		edge, ok := s.m.EdgeFor(cmd.State, "dispatch")
		if !ok {
			return statemachine.NewIllegalTransitionError(cmd.State, "dispatch", "MarkDispatched")
		}
		ttl := time.Duration(s.m.Policy().AckTTLSeconds) * time.Second
		cmd.Epoch = epoch
		cmd.Seq = seq
		cmd.EventID = eventID
		cmd.DispatchedAt = sql.NullTime{Time: now, Valid: true}
		cmd.AckDeadline = sql.NullTime{Time: now.Add(ttl), Valid: true}
		return s.applyEdge(ctx, tx, &cmd, edge,
			fmt.Sprintf("epoch=%d seq=%d eventId=%s ttl=%ds", epoch, seq, eventID, s.m.Policy().AckTTLSeconds), now)
	})
}

// DispatchMark 为 MarkDispatchedBatch 的一条留痕项（网关发送后持有的
// commandID ↔ epoch/seq/eventId 分配值）。
type DispatchMark struct {
	CommandID string
	Epoch     int64
	Seq       int64
	EventID   string
}

// MarkDispatchedBatch 一个事务落整批 E03（queued→dispatched）（性能审计 H3：
// 原 flushQueued 每条指令一次 MarkDispatched 事务，一批 64 条即 64 次提交；
// 此处整批单事务）。每条指令语义与 MarkDispatched 完全一致（同 E03 边、同
// detail 格式、同审计行），E03 事件/审计语义不变。
//
// 已被并发迁出 queued 的指令（如取消竞态——帧此时已实际发送）跳过不失败、仅
// 审计留痕：整批回滚会把已发送指令留在 queued 态导致下轮重发（重复投递），
// 比"逐条独立事务遇错中止"更收敛。返回跳过的 commandID 列表。
// 指令不存在（无法回配）仍整批报错回滚——commands 无删除路径，仅防御脏数据。
func (s *Service) MarkDispatchedBatch(ctx context.Context, marks []DispatchMark) ([]string, error) {
	now := s.Now().UTC()
	var skipped []string
	err := s.withTx(ctx, func(tx *sql.Tx) error {
		for _, m := range marks {
			cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, m.CommandID)
			if err != nil {
				return err
			}
			if !ok {
				return fmt.Errorf("scheduler: 指令 %s 不存在（dispatch）", m.CommandID)
			}
			edge, ok := s.m.EdgeFor(cmd.State, "dispatch")
			if !ok {
				if err := s.db.InsertAudit(ctx, tx, "dispatch_skip", m.CommandID,
					fmt.Sprintf("state=%s 不允许 dispatch（并发迁出竞态），跳过 E03（帧已发送）", cmd.State), now); err != nil {
					return err
				}
				skipped = append(skipped, m.CommandID)
				continue
			}
			ttl := time.Duration(s.m.Policy().AckTTLSeconds) * time.Second
			cmd.Epoch = m.Epoch
			cmd.Seq = m.Seq
			cmd.EventID = m.EventID
			cmd.DispatchedAt = sql.NullTime{Time: now, Valid: true}
			cmd.AckDeadline = sql.NullTime{Time: now.Add(ttl), Valid: true}
			if err := s.applyEdge(ctx, tx, &cmd, edge,
				fmt.Sprintf("epoch=%d seq=%d eventId=%s ttl=%ds", m.Epoch, m.Seq, m.EventID, s.m.Policy().AckTTLSeconds), now); err != nil {
				return err
			}
		}
		return nil
	})
	return skipped, err
}

// HandleTransportAck 落 E05（dispatched→acked；transport ack ≠ 执行许可）。
func (s *Service) HandleTransportAck(ctx context.Context, commandID, evidence string) error {
	now := s.Now().UTC()
	return s.withTx(ctx, func(tx *sql.Tx) error {
		cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
		if err != nil {
			return err
		}
		if !ok {
			return fmt.Errorf("scheduler: 指令 %s 不存在（transport_ack）", commandID)
		}
		edge, ok := s.m.EdgeFor(cmd.State, "transport_ack")
		if !ok {
			if cmd.State == "acked" {
				return nil // 幂等：重复确认无害
			}
			return statemachine.NewIllegalTransitionError(cmd.State, "transport_ack", "HandleTransportAck")
		}
		return s.applyEdge(ctx, tx, &cmd, edge, "evidence="+evidence, now)
	})
}

// HandleExecStart 落 E09（acked→running；证据=设备 journal 启动记录）。
func (s *Service) HandleExecStart(ctx context.Context, commandID, evidence string) error {
	now := s.Now().UTC()
	return s.withTx(ctx, func(tx *sql.Tx) error {
		cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
		if err != nil {
			return err
		}
		if !ok {
			return fmt.Errorf("scheduler: 指令 %s 不存在（exec_start）", commandID)
		}
		edge, ok := s.m.EdgeFor(cmd.State, "exec_start")
		if !ok {
			if cmd.State == "running" {
				return nil // 幂等
			}
			return statemachine.NewIllegalTransitionError(cmd.State, "exec_start", "HandleExecStart")
		}
		return s.applyEdge(ctx, tx, &cmd, edge, "evidence="+evidence, now)
	})
}

// HandleResult 处理执行结果（socketType=3 / 结果载荷）：
//   - dispatched：E05（结果帧即传输证据）→ E09（回执即启动证据）→ E10/E11
//   - acked：E09 → E10/E11
//   - running：直接 E10/E11
//   - execution_unknown：E12（errorCode=0）/ E14（≠0）——结果即持久证据对账离出
//   - 终态：同内容重复回执 → 幂等回执原确认，不重复副作用（§5.4.3）
//   - queued：孤儿结果（未下发先回执）→ 仅审计（ErrOrphanResult）
//
// 返回迁移后状态。
func (s *Service) HandleResult(ctx context.Context, commandID string, r *wire.ExecResult) (string, error) {
	// A terminal replay or rejected result must not defer or roll back expiry of
	// retained query copies. Execution-state errors retain their existing meaning.
	s.sweepRetentionBeforeResult(ctx, commandID)

	var state string
	err := s.withTx(ctx, func(tx *sql.Tx) error {
		var err error
		state, err = s.handleResultTx(ctx, tx, commandID, r)
		return err
	})
	return state, err
}

// handleResultTx 为 HandleResult 的事务内实现（ReconcileJournal 复用，禁止嵌套开事务）。
func (s *Service) handleResultTx(ctx context.Context, tx *sql.Tx, commandID string, r *wire.ExecResult) (string, error) {
	return s.handleResultTxMode(ctx, tx, commandID, r, true)
}

func (s *Service) handleResultTxMode(ctx context.Context, tx *sql.Tx, commandID string, r *wire.ExecResult, recordBreaker bool) (string, error) {
	now := s.Now().UTC()
	cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
	if err != nil {
		return "", err
	}
	if !ok {
		return "", fmt.Errorf("scheduler: 结果对应指令 %s 不存在", commandID)
	}
	// Bind explicit receipt types before terminal replay or state transitions.
	// Type zero retains the historical internal-call convention; transport
	// receipts still require a valid nonzero type through wire.IsExecResult.
	if r.Type != 0 && r.Type != cmd.CommandType {
		return "", errors.New("scheduler: result command type mismatch")
	}
	if cmd.CommandType == 505 {
		item, err := json.Marshal(r)
		if err != nil {
			return "", err
		}
		if err := sqlite.ValidateRecentQueryReceipt(item, commandID); err != nil {
			return "", err
		}
	}
	if s.QueryRetention != nil {
		enrolled, e := s.QueryRetention.IsEnrolledTx(ctx, tx, commandID)
		if e != nil {
			return "", e
		}
		if enrolled {
			if cmd.CommandType == 508 && ctx.Value(multi508ResultContextKey{}) != true {
				return "", errors.New("508 requires controlled actual receipt")
			}
			if cmd.CommandType == 514 && ctx.Value(log514ResultContextKey{}) != true {
				return "", errors.New("514 requires controlled actual receipt")
			}
			durable, e := s.QueryRetention.UsesQuery503ReceiptsTx(ctx, tx, commandID)
			if e != nil {
				return "", e
			}
			if durable && ctx.Value(query503DurableContextKey{}) != true {
				return "", errors.New("503 requires durable actual result confirmation")
			}
			if e = s.QueryRetention.ValidateEventOwnerTx(ctx, tx, cmd.Target, commandID); e != nil {
				return "", e
			}
		}
	}
	switch cmd.State {
	case "succeeded", "failed", "cancelled":
		if _, err := s.markQueryReceiptConflictTx(ctx, tx, cmd, r); err != nil {
			return "", err
		}
		// 2026-11-25 审计补缺：E15 人工裁决后到达的持久证据留审计——「设备离线→E17→E15→重连补报
		// 成功」是最常见时序,此前台账写 failed 而证据无痕。只对经 E15 定性的指令留痕(普通重复
		// 回执维持零副作用的幂等纪律,TestOrdinaryResultTypeBinding 锁定);只留痕不改判。
		var resolved int
		if qe := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM command_events WHERE command_id=? AND edge_id='E15'`, commandID).Scan(&resolved); qe == nil && resolved > 0 {
			if err := s.db.InsertAudit(ctx, tx, "manual_resolve_late_evidence", commandID,
				fmt.Sprintf("E15 裁决后到达结果帧 errorCode=%d reason=%q timeCost=%d（留痕不改判；台账 failed 与本证据冲突时以本证据为真相源复核）", r.ErrorCode, r.ErrorReason, r.TimeCost), now); err != nil {
				return "", err
			}
		}
		return cmd.State, nil // 幂等：重复回执不重复副作用
	case "queued":
		if err := s.db.InsertAudit(ctx, tx, "orphan_result", commandID,
			fmt.Sprintf("queued 指令收到结果 errorCode=%d（无迁移路径，仅审计）", r.ErrorCode), now); err != nil {
			return "", err
		}
		return cmd.State, ErrOrphanResult
	}

	// 证据链：结果帧蕴含传输确认（E05）与启动证据（E09）
	if cmd.State == "dispatched" {
		if e, ok := s.m.EdgeFor("dispatched", "transport_ack"); ok {
			if err := s.applyEdge(ctx, tx, &cmd, e, "result-frame-as-transport-evidence", now); err != nil {
				return "", err
			}
		}
	}
	if cmd.State == "acked" {
		if e, ok := s.m.EdgeFor("acked", "exec_start"); ok {
			if err := s.applyEdge(ctx, tx, &cmd, e, "result-frame-as-start-evidence", now); err != nil {
				return "", err
			}
		}
	}

	event := "exec_result"
	if cmd.State == "execution_unknown" {
		event = "reconcile_evidence" // 结果即持久证据（E12/E14）
	}
	targetState := "failed"
	if r.ErrorCode == 0 {
		targetState = "succeeded"
	}
	edge, ok := s.m.EdgeTo(cmd.State, event, targetState)
	if !ok {
		return "", statemachine.NewIllegalTransitionError(cmd.State, event, "HandleResult→"+targetState)
	}
	detail := fmt.Sprintf("errorCode=%d reason=%q timeCost=%d", r.ErrorCode, r.ErrorReason, r.TimeCost)
	if cmd.DryRun {
		detail = "dry-run " + detail
	}
	// For enrolled query commands, reconciliation's successful/failed server
	// terminal time is the receipt transaction time, not the earlier UNKNOWN time.
	if s.QueryRetention != nil && cmd.State == "execution_unknown" && (cmd.CommandType == 514 || cmd.CommandType == 508 || cmd.CommandType == 239 || cmd.CommandType == 503 || cmd.CommandType == 505 || cmd.CommandType == 506 || cmd.CommandType == 507) {
		cmd.TerminalAt = sql.NullTime{Time: now, Valid: true}
	}
	cmd.TerminalState = sql.NullString{String: edge.To, Valid: true}
	_, err = s.applyEdgeWithEffect(ctx, tx, &cmd, edge, detail, now, outboxEffect(s.db, &cmd, r, edge, now))
	if err != nil {
		return "", err
	}
	// FR-53 全局熔断：真实执行终态计入样本（干跑不计，防污染风控统计）；
	// 翻开/闭合迁移落审计事件（SR-12）。
	if !cmd.DryRun && recordBreaker {
		if prev, next, tripped := s.breaker.Record(now, targetState == "succeeded"); tripped {
			if err := s.db.InsertAudit(ctx, tx, "circuit_breaker_open", cmd.CommandID,
				fmt.Sprintf("%s→%s（错误率阈值触发自动暂停，FR-53；结果 errorCode=%d）", prev, next, r.ErrorCode), now); err != nil {
				return "", err
			}
		} else if prev == BreakerHalfOpen && next == BreakerClosed {
			if err := s.db.InsertAudit(ctx, tx, "circuit_breaker_closed", cmd.CommandID,
				"half_open→closed（试探期连续成功，自动恢复）", now); err != nil {
				return "", err
			}
		}
	}
	if s.QueryRetention != nil {
		if err := s.QueryRetention.ReleaseTx(ctx, tx, commandID, now); err != nil {
			// owner 被毒化（不确定提交后 fail-closed，须 reopen）时不得连带拒绝执行
			// 结果：命令终态是用户可见的事实，保留面簿记可在 reopen 后由 Sweep 对
			// 全表重算（幂等）。其余 ReleaseTx 错误维持原语义（整笔回滚）。
			if err = s.retentionPoisonTolerant(ctx, tx, commandID, "release", err); err != nil {
				return "", err
			}
		}
	}
	return edge.To, nil
}

// retentionPoisonTolerant：owner 毒化（不确定提交后 fail-closed，须 reopen）时，保留面
// 簿记步骤（ReleaseTx/anchor/terminal_conflict）的失败不阻断执行结果落库——审计留痕
// （retention_step_skipped）后返回 nil；未毒化原样返回错误。只容忍毒化这一种确定性
// 原因：其余错误（数据/约束）维持整笔回滚语义。
func (s *Service) retentionPoisonTolerant(ctx context.Context, tx *sql.Tx, commandID, step string, err error) error {
	if err == nil || s.QueryRetention == nil || !s.QueryRetention.Poisoned() {
		return err
	}
	return s.db.InsertAudit(ctx, tx, "retention_step_skipped", commandID,
		fmt.Sprintf("step=%s; retention owner poisoned (reopen required); result processed anyway: %v", step, err), s.Now().UTC())
}

// outboxEffect 为终态结果的回调 outbox 入队（与迁移同事务，不变量②；
// 仅元数据，不 echo 消息正文，docs/02 §6.1）。
func outboxEffect(db *sqlite.DB, cmd *sqlite.Command, r *wire.ExecResult, edge statemachine.Edge, now time.Time) func(*sql.Tx) error {
	return func(tx *sql.Tx) error {
		if cmd.CommandType == 514 && r.ErrorCode == 0 {
			enrolled, e := db.IsExtendedEnrolledTx(context.Background(), tx, cmd.CommandID, 514)
			if e != nil {
				return e
			}
			if enrolled {
				return nil
			}
		}
		payload := map[string]any{
			"type":        "exec_result",
			"commandId":   cmd.CommandID,
			"commandType": cmd.CommandType,
			"errorCode":   r.ErrorCode,
			"errorReason": r.ErrorReason,
			"timeCost":    r.TimeCost,
			"successList": r.SuccessList,
			"failList":    r.FailList,
			"finalState":  edge.To,
			"dryRun":      cmd.DryRun,
			"at":          now.UnixMilli(),
		}
		// Preserve the device's preview declaration independently of server dryRun.
		// This does not establish absence of effects or change command state.
		if cmd.CommandType == 203 && r.HasDeviceDryRunClaim() {
			payload["deviceDryRun"] = true
		}
		// Project only the bounded, paired 203 execution qualification. This is
		// device-claimed local evidence, never a recipient delivery acknowledgement.
		// Raw metadata (dispatch IDs, diagnostics or private fields) is not copied.
		if cmd.CommandType == 203 && !cmd.DryRun && r.HasLocalSendEvidence() {
			payload["executionEvidence"] = "LOCAL_SENT"
			payload["recipientDelivery"] = "UNKNOWN"
		}
		// apifox api-44952776 rawMsg=回执数据本体（查询类名单 JSON）——端侧携即透传
		// （2026-11-04 契约修正；此前该字段在 wire 解码层被丢弃）。
		if r.RawMsg != "" {
			payload["rawMsg"] = r.RawMsg
		}
		// P2 分页车道（契约 §三.D）：502/507 成功回执可携带 metaJson.queryPagination
		// v1（partial 恒 true + 停止原因 + 位置=观察页数）。只投影四个冻结字段的
		// 严格白名单形状；停止读取不等于完整名单，partial 不得被解读为完成。
		// 旧端不携带则键缺席、语义不变；声明了但形状非法时仅审计，不改变终态处理。
		if cmd.CommandType == 502 || cmd.CommandType == 507 {
			if claim, present, e := r.QueryPaginationClaim(); present {
				if e != nil || claim == nil {
					if ae := db.InsertAudit(context.Background(), tx, "query_pagination_invalid", cmd.CommandID,
						fmt.Sprintf("type=%d err=%v", cmd.CommandType, e), now); ae != nil {
						return ae
					}
				} else {
					payload["queryPagination"] = claim.Map()
				}
			}
		}
		return db.EnqueueOutbox(context.Background(), tx, "exec_result", cmd.CommandID, payload, now)
	}
}

// JournalEntry 为 904 JOURNAL_REPLAY 补报条目（端侧持久证据，spec §5.4.5）。
type JournalEntry struct {
	CommandID string `json:"commandId"`
	Epoch     int64  `json:"epoch"`
	Started   bool   `json:"started"`
	Outcome   string `json:"outcome"` // 词表=protocol/fixtures/journal-outcome-vocabulary.json（WP-5）
	Source    string `json:"source"`  // local（离线合并）/ durable_reliable_v1 / server
}

// journalRefusalAudit（WP-5 2026-11-17）：设备明确报告的"未执行拒绝"类 outcome →
// 专属审计键。这些是证据不是终态：不迁移状态、不自动定性（仅持久证据可定性，
// execution_unknown 语义保持），也绝不落入通用 journal_ignored 被吞。
var journalRefusalAudit = map[string]string{
	"skipped_expired":               "journal_skipped_expired",
	"refused_queue_full":            "journal_refused_queue_full",
	"unsupported_query_receipt":     "journal_unsupported_query_receipt",
	"dropped_stopped":               "journal_dropped_stopped",
	"refused_connection_superseded": "journal_refused_connection_superseded",
	"device_dry_run":                "journal_device_dry_run",
}

// ReconcileJournal 处理端侧 journal 补报（E09/E12/E13/E14，重连触发对账入口）。
// deviceID 为会话认证设备身份——条目归属的唯一依据，不采信 payload 自报；
// 空身份拒绝，与 HandleResultFromTarget 同一权威归属规则。批次维持既有
// “遇错即返”契约，不发明逐条 ACK 或批次原子性。
func (s *Service) ReconcileJournal(ctx context.Context, deviceID string, entries []JournalEntry) error {
	for _, ent := range entries {
		if err := s.reconcileOne(ctx, deviceID, ent); err != nil {
			return err
		}
	}
	return nil
}

func (s *Service) reconcileOne(ctx context.Context, deviceID string, ent JournalEntry) error {
	now := s.Now().UTC()
	return s.withTx(ctx, func(tx *sql.Tx) error {
		cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, ent.CommandID)
		if err != nil {
			return err
		}
		// 归属门：认证身份只来自会话；条目 commandId 必须属于该设备。与
		// HandleResultFromTarget 同语义——指令不存在/身份为空/目标不符折叠为
		// 同一错误，不泄露指令存在性或目标；未经授权条目在他方任务上零持久
		// 痕迹（无状态迁移、无终态、无回调、无审计）。
		if !ok || deviceID == "" || cmd.Target != deviceID {
			return ErrResultSourceTarget
		}
		// epoch 证据（端侧拒旧：旧 epoch 补报不迁移）
		if ent.Epoch > 0 && cmd.Epoch > 0 && ent.Epoch < cmd.Epoch {
			return s.db.InsertAudit(ctx, tx, "journal_stale_epoch", ent.CommandID,
				fmt.Sprintf("epoch=%d < 已分配=%d，拒旧", ent.Epoch, cmd.Epoch), now)
		}
		// Journal summaries lack both actual result fields/timeCost and the query
		// body. They cannot fabricate a 503 terminal result or its confirmation.
		if (cmd.CommandType == 239 || cmd.CommandType == 514 || cmd.CommandType == 508) && ent.Outcome != "" && s.QueryRetention != nil {
			enrolled, e := s.QueryRetention.IsEnrolledTx(ctx, tx, ent.CommandID)
			if e != nil {
				return e
			}
			if enrolled {
				return s.db.InsertAudit(ctx, tx, "query239_journal_requires_actual_receipt", ent.CommandID, "terminal summary ignored; no replay", now)
			}
		}
		if cmd.CommandType == 503 && ent.Outcome != "" {
			return s.db.InsertAudit(ctx, tx, "query503_journal_requires_actual_receipt", ent.CommandID, "terminal summary ignored; no replay", now)
		}
		switch {
		case ent.Outcome == "never_started":
			// E13：journal 证明从未启动（epoch 证据）；只凭持久证据，禁止超时推断
			edge, ok := s.m.EdgeTo(cmd.State, "reconcile_unstarted", "failed")
			if !ok {
				if s.m.IsTerminal(cmd.State) || cmd.State == "running" || cmd.State == "queued" {
					return s.db.InsertAudit(ctx, tx, "journal_unstarted_ignored", ent.CommandID,
						"state="+cmd.State+" 无 reconcile_unstarted 边（证据与状态矛盾，留痕人工核）", now)
				}
				return statemachine.NewIllegalTransitionError(cmd.State, "reconcile_unstarted", "ReconcileJournal")
			}
			cmd.TerminalState = sql.NullString{String: "failed", Valid: true}
			return s.applyEdge(ctx, tx, &cmd, edge, "never_started（journal epoch 证据）", now)
		case ent.Outcome == "success" || ent.Outcome == "failure":
			r := &wire.ExecResult{Type: cmd.CommandType, ErrorCode: 1, ErrorReason: "reconcile: journal failure evidence"}
			if ent.Outcome == "success" {
				r.ErrorCode = 0
				r.ErrorReason = ""
			}
			_, err := s.handleResultTx(ctx, tx, ent.CommandID, r)
			if errors.Is(err, ErrOrphanResult) {
				return nil
			}
			return err
		case journalRefusalAudit[ent.Outcome] != "":
			// WP-5：设备明确拒绝且未执行——逐值留痕；状态保持等待持久证据/对账。
			return s.db.InsertAudit(ctx, tx, journalRefusalAudit[ent.Outcome], ent.CommandID,
				"设备明确报告未执行："+ent.Outcome+"（证据留痕，不自动定性）", now)
		case ent.Started:
			// 仅启动证据：E05→E09 走齐（若可行），不停留在 dispatched/acked
			if ent.Outcome == "result_persisted" {
				// WP-5：可靠车道补报——结果本体经独立持久面（reliable_result_v1）落库，
				// 此处显式登记后照常作启动证据推进。
				if err := s.db.InsertAudit(ctx, tx, "journal_result_persisted", ent.CommandID,
					"可靠面已有持久结果条目；补报仅作启动证据", now); err != nil {
					return err
				}
			}
			if cmd.State == "dispatched" {
				if e, ok := s.m.EdgeFor("dispatched", "transport_ack"); ok {
					if err := s.applyEdge(ctx, tx, &cmd, e, "journal=started", now); err != nil {
						return err
					}
				}
			}
			if cmd.State == "acked" {
				if e, ok := s.m.EdgeFor("acked", "exec_start"); ok {
					if err := s.applyEdge(ctx, tx, &cmd, e, "journal=started（门禁+去重先于副作用的持久记录）", now); err != nil {
						return err
					}
				}
			}
			return nil
		default:
			if ent.Outcome == "" {
				return s.db.InsertAudit(ctx, tx, "journal_ignored", ent.CommandID, "无启动/结果字段的空条目", now)
			}
			// WP-5：词表外未知值——显式留痕，不谎称空条目。
			return s.db.InsertAudit(ctx, tx, "journal_ignored", ent.CommandID,
				"未识别 outcome="+ent.Outcome+"（词表外，留痕人工核）", now)
		}
	})
}

// ManualResolve 落 E15（人工裁决，仅当持久证据穷尽；裁决记录入审计，SR-12）。
func (s *Service) ManualResolve(ctx context.Context, commandID, resolution, adjudicator, basis string) error {
	now := s.Now().UTC()
	return s.withTx(ctx, func(tx *sql.Tx) error {
		cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
		if err != nil {
			return err
		}
		if !ok {
			return fmt.Errorf("scheduler: 指令 %s 不存在（manual_resolve）", commandID)
		}
		target := "failed"
		if resolution == "succeeded" {
			target = "succeeded"
		}
		edge, ok := s.m.EdgeTo(cmd.State, "manual_resolve", target)
		if !ok {
			return statemachine.NewIllegalTransitionError(cmd.State, "manual_resolve", "ManualResolve")
		}
		cmd.TerminalState = sql.NullString{String: target, Valid: true}
		return s.applyEdge(ctx, tx, &cmd, edge,
			fmt.Sprintf("裁决=%s 裁决人=%s 依据=%s", resolution, adjudicator, basis), now)
	})
}

// CancelBeforeDelivery 落 E04（queued→cancelled；写审计+墓碑，终态）。
func (s *Service) CancelBeforeDelivery(ctx context.Context, commandID, by string) error {
	now := s.Now().UTC()
	return s.withTx(ctx, func(tx *sql.Tx) error {
		cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
		if err != nil {
			return err
		}
		if !ok {
			return fmt.Errorf("scheduler: 指令 %s 不存在（cancel）", commandID)
		}
		edge, ok := s.m.EdgeFor(cmd.State, "cancel_before_delivery")
		if !ok {
			return statemachine.NewIllegalTransitionError(cmd.State, "cancel_before_delivery", "CancelBeforeDelivery")
		}
		cmd.TerminalState = sql.NullString{String: "cancelled", Valid: true}
		return s.applyEdge(ctx, tx, &cmd, edge, "by="+by, now)
	})
}

// CancelQueuedWithReceipt 落 E04（queued→cancelled）并把 101018 取消回执
// （outbox exec_result）写入同一事务（P3-CANCEL-QUEUE 部分成功原子性原语，
// 形态与 ScanQueuedTTL/E19 同源）：状态迁移+事件+审计+墓碑+回执要么共同
// 提交、要么整体回滚——取消成功 ⟺ 回执存在，不再存在「已取消但无回执」
// 的中间态；事务失败时指令保持 queued，条级重试幂等安全。
// reason 写入回执 errorReason（调用方注明操作来源，供回调方机读归因）。
func (s *Service) CancelQueuedWithReceipt(ctx context.Context, commandID, by, reason string) error {
	now := s.Now().UTC()
	return s.withTx(ctx, func(tx *sql.Tx) error {
		cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
		if err != nil {
			return err
		}
		if !ok {
			return fmt.Errorf("scheduler: 指令 %s 不存在（cancel）", commandID)
		}
		edge, ok := s.m.EdgeFor(cmd.State, "cancel_before_delivery")
		if !ok {
			return statemachine.NewIllegalTransitionError(cmd.State, "cancel_before_delivery", "CancelQueuedWithReceipt")
		}
		cmd.TerminalState = sql.NullString{String: "cancelled", Valid: true}
		receipt := map[string]any{
			"type": "exec_result", "commandId": cmd.CommandID, "commandType": cmd.CommandType,
			"errorCode": 101018, "errorReason": reason,
			"timeCost": 0, "finalState": "cancelled", "dryRun": cmd.DryRun,
			"at": now.UnixMilli(),
		}
		_, err = s.applyEdgeWithEffect(ctx, tx, &cmd, edge, "by="+by, now, func(tx *sql.Tx) error {
			return s.db.EnqueueOutbox(ctx, tx, "exec_result", cmd.CommandID, receipt, now)
		})
		return err
	})
}

// CancelQueuedWithReceiptIfMatch 为 CancelQueuedWithReceipt 的乐观锁条件变体
// （T3.7，docs/17 §1.4 If-Match）：同事务先以 revision 条件占用（不匹配 →
// ErrRevisionConflict + 当前行快照），再走 E04+101018 回执。revision<0 = 不带
// 条件（现状语义直通）。
func (s *Service) CancelQueuedWithReceiptIfMatch(ctx context.Context, commandID, by, reason string, ifMatchRevision int64) (sqlite.Command, error) {
	now := s.Now().UTC()
	var out sqlite.Command
	err := s.withTx(ctx, func(tx *sql.Tx) error {
		cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
		if err != nil {
			return err
		}
		if !ok {
			return fmt.Errorf("scheduler: 指令 %s 不存在（cancel）", commandID)
		}
		out = cmd
		if ifMatchRevision >= 0 {
			// 条件占用（乐观锁写门）：revision 不匹配/已迁出 queued → 冲突快照。
			claimed, cerr := s.db.ClaimQueuedRevisionTx(ctx, tx, commandID, ifMatchRevision)
			if cerr != nil {
				if errors.Is(cerr, sqlite.ErrRevisionConflict) {
					out = claimed
				}
				return cerr
			}
			cmd = claimed
		}
		edge, ok := s.m.EdgeFor(cmd.State, "cancel_before_delivery")
		if !ok {
			return statemachine.NewIllegalTransitionError(cmd.State, "cancel_before_delivery", "CancelQueuedWithReceiptIfMatch")
		}
		cmd.TerminalState = sql.NullString{String: "cancelled", Valid: true}
		receipt := map[string]any{
			"type": "exec_result", "commandId": cmd.CommandID, "commandType": cmd.CommandType,
			"errorCode": 101018, "errorReason": reason,
			"timeCost": 0, "finalState": "cancelled", "dryRun": cmd.DryRun,
			"at": now.UnixMilli(),
		}
		_, err = s.applyEdgeWithEffect(ctx, tx, &cmd, edge, "by="+by, now, func(tx *sql.Tx) error {
			return s.db.EnqueueOutbox(ctx, tx, "exec_result", cmd.CommandID, receipt, now)
		})
		return err
	})
	return out, err
}

// SetQueuePriorityIfMatch 插队（T3.7 sort_key 版）：把 queued 指令排序键抬到
// 当前队首之前（sort_key=队首-1），created_at 不改写（docs/17 §1.6.4 改写路径
// 退役）。ifMatchRevision<0 = 不带条件（现状语义直通）。返回写入的 sort_key；
// 冲突时返回 ErrRevisionConflict + 当前行快照。
func (s *Service) SetQueuePriorityIfMatch(ctx context.Context, commandID string, ifMatchRevision int64) (int64, sqlite.Command, error) {
	var cmd sqlite.Command
	err := s.withTx(ctx, func(tx *sql.Tx) error {
		cur, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
		if err != nil {
			return err
		}
		if !ok {
			return sqlite.ErrNotFound
		}
		cmd = cur
		if ifMatchRevision >= 0 && cur.Revision != ifMatchRevision {
			return sqlite.ErrRevisionConflict
		}
		if cur.State != "queued" {
			return statemachine.NewIllegalTransitionError(cur.State, "queue_priority", "SetQueuePriorityIfMatch")
		}
		key, err := s.db.SetQueueSortKeyFrontTx(ctx, tx, commandID, cur.Target, cur.Revision)
		if err != nil {
			return err
		}
		cmd.SortKey = key
		cmd.Revision++
		return nil
	})
	return cmd.SortKey, cmd, err
}

// UserTakeoverStop 落 E16（running→cancelled；用户接管 FR-52 安全断点停止）。
func (s *Service) UserTakeoverStop(ctx context.Context, commandID string) error {
	now := s.Now().UTC()
	return s.withTx(ctx, func(tx *sql.Tx) error {
		cmd, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
		if err != nil {
			return err
		}
		if !ok {
			return fmt.Errorf("scheduler: 指令 %s 不存在（takeover）", commandID)
		}
		edge, ok := s.m.EdgeFor(cmd.State, "user_takeover_stop")
		if !ok {
			return statemachine.NewIllegalTransitionError(cmd.State, "user_takeover_stop", "UserTakeoverStop")
		}
		cmd.TerminalState = sql.NullString{String: "cancelled", Valid: true}
		return s.applyEdge(ctx, tx, &cmd, edge, "用户接管（FR-52）安全断点停止", now)
	})
}

// RecoverInflight 崩溃恢复：启动时把 dispatched/acked/running（=已投递/已接收/
// 执行中）无持久结果证据的指令经 E06/E07/E08 迁入 execution_unknown。
func (s *Service) RecoverInflight(ctx context.Context) (unknowns []string, err error) {
	now := s.Now().UTC()
	byState, err := s.db.InflightStates(ctx)
	if err != nil {
		return nil, err
	}
	for _, state := range []string{"dispatched", "acked", "running"} {
		for _, c := range byState[state] {
			commandID := c.CommandID
			txErr := s.withTx(ctx, func(tx *sql.Tx) error {
				cur, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
				if err != nil {
					return err
				}
				if !ok || cur.State != state {
					return nil // 期间已被迁移（重复恢复幂等）
				}
				edge, ok := s.m.EdgeFor(state, "mark_unknown")
				if !ok {
					return fmt.Errorf("scheduler: 边集缺 mark_unknown（%s）", state)
				}
				return s.applyEdge(ctx, tx, &cur, edge,
					"服务端重启/会话丢失：无持久结果证据（E06/E07/E08 对账登记，禁止超时推断成败）", now)
			})
			if txErr != nil {
				return unknowns, txErr
			}
			unknowns = append(unknowns, commandID)
		}
	}
	return unknowns, nil
}

// ScanAckTTL 扫描 ACK TTL 到期（E17/E18）：dispatched 无 transport_ack 留痕 /
// acked 无 exec_start 留痕 → execution_unknown（只登记对账，禁止超时定性，C-10）。
func (s *Service) ScanAckTTL(ctx context.Context) (expired []string, err error) {
	now := s.Now().UTC()
	due, err := s.db.DueAckTTL(ctx, now)
	if err != nil {
		return nil, err
	}
	for _, c := range due {
		commandID := c.CommandID
		migrated := false
		txErr := s.withTx(ctx, func(tx *sql.Tx) error {
			cur, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
			if err != nil {
				return err
			}
			if !ok || (cur.State != "dispatched" && cur.State != "acked") {
				return nil // 已迁移（幂等）
			}
			evidenceEdge := edgeTransportAck
			if cur.State == "acked" {
				evidenceEdge = edgeExecStart
			}
			has, err := s.db.HasEventEdge(ctx, tx, cur.CommandID, evidenceEdge)
			if err != nil {
				return err
			}
			if has {
				return nil // 已有持久证据：TTL 到期不构成对账触发（guard 不满足）
			}
			edge, ok := s.m.EdgeFor(cur.State, "ack_ttl_expired")
			if !ok {
				return fmt.Errorf("scheduler: 边集缺 ack_ttl_expired（%s）", cur.State)
			}
			if err := s.applyEdge(ctx, tx, &cur, edge,
				fmt.Sprintf("ACK TTL %ds 到期且无 %s 持久证据（只登记对账，禁止超时定性成败，AUD-03 C-10）",
					s.m.Policy().AckTTLSeconds, evidenceEdge), now); err != nil {
				return err
			}
			migrated = true
			return nil
		})
		if txErr != nil {
			return expired, txErr
		}
		if migrated {
			expired = append(expired, commandID)
		}
	}
	return expired, nil
}

// ScanQueuedTTL 扫描排队超期（E19，2026-11-04 所有者反馈修复）：queued 态超过
// 排队 TTL（默认 24h）仍无投递 → cancelled（离线积压清理；从未下发不涉成败推定）。
// 与 E17/E18 不同：queued 从未出服务端，无对账歧义，可直接终态化。
// B4 修复：迁移同事务落 101018 exec_result outbox 回执（CSV E19 effect「回执含
// 取消原因」；与 admin enqueueAdminCancelReceipt 同形态）——openapi 提交方/回调
// 订阅方据此感知取消，不再永远等结果。
func (s *Service) ScanQueuedTTL(ctx context.Context, ttl time.Duration) (cancelled []string, err error) {
	now := s.Now().UTC()
	rows, err := s.db.QueryDump(ctx, `SELECT command_id FROM commands WHERE state='queued' AND created_at < ?`,
		now.Add(-ttl).UnixMilli())
	if err != nil {
		return nil, err
	}
	for _, r := range rows {
		commandID := r[0]
		migrated := false
		txErr := s.withTx(ctx, func(tx *sql.Tx) error {
			cur, ok, err := s.db.GetCommandForUpdate(ctx, tx, commandID)
			if err != nil {
				return err
			}
			if !ok || cur.State != "queued" {
				return nil // 已迁移（幂等）
			}
			edge, found := s.m.EdgeFor("queued", "queue_ttl_expired")
			if !found {
				return fmt.Errorf("scheduler: 边集缺 queued/queue_ttl_expired（E19）")
			}
			if err := s.applyEdge(ctx, tx, &cur, edge,
				fmt.Sprintf("排队 TTL %s 到期无投递（设备离线积压清理；从未下发，可重新提交）", ttl), now); err != nil {
				return err
			}
			// 取消回执与迁移同事务（不变量②）；errorReason 注明 queue_ttl_expired 供
			// 回调方机读归因。101018=指令被取消（与 admin/api 回执同码）。
			receipt := map[string]any{
				"type": "exec_result", "commandId": cur.CommandID, "commandType": cur.CommandType,
				"errorCode": 101018, "errorReason": "排队超期未投递（queue_ttl_expired，离线积压清理；可重新提交新指令）",
				"timeCost": 0, "finalState": edge.To, "dryRun": cur.DryRun,
				"at": now.UnixMilli(),
			}
			if err := s.db.EnqueueOutbox(ctx, tx, "exec_result", cur.CommandID, receipt, now); err != nil {
				return err
			}
			migrated = true
			return nil
		})
		if txErr != nil {
			return cancelled, txErr
		}
		if migrated {
			cancelled = append(cancelled, commandID)
		}
	}
	return cancelled, nil
}

// QueuedTTLDefault 排队超期默认值（24h；部署可配归 config 车道）。
const QueuedTTLDefault = 24 * time.Hour

// RunAckTTLScanner 周期扫描（UNKNOWN 对账任务入口之一：周期扫描；另一入口=重连触发）。
func (s *Service) RunAckTTLScanner(ctx context.Context, interval time.Duration) error {
	t := time.NewTicker(interval)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-t.C:
			if _, err := s.ScanAckTTL(ctx); err != nil {
				return err
			}
			if _, err := s.ScanQueuedTTL(ctx, QueuedTTLDefault); err != nil {
				return err
			}
			// L-3（安全审计 TOP5）：顺带清理过期/已用配对码（TTL 过 24h 即删，
			// sqlite.PairingCodeRetain）。错误与同级扫描一致上抛——main.go 侧
			// TTL 扫描器容错重启，瞬时 SQLITE_BUSY 不致停摆。
			if _, err := s.db.CleanupPairingCodes(ctx, s.Now().UTC()); err != nil {
				return err
			}
		}
	}
}

// applyEdge 在事务内落一条迁移：状态更新 + command_events 留痕 + 审计 +
// （终态时）墓碑（仅元数据）——不变量①②。
func (s *Service) applyEdge(ctx context.Context, tx *sql.Tx, cmd *sqlite.Command, edge statemachine.Edge, detail string, now time.Time) error {
	_, err := s.applyEdgeWithEffect(ctx, tx, cmd, edge, detail, now, nil)
	return err
}

// applyEdgeWithEffect 为 applyEdge 的带终态副作用版本（副作用与迁移同事务）。
func (s *Service) applyEdgeWithEffect(ctx context.Context, tx *sql.Tx, cmd *sqlite.Command, edge statemachine.Edge,
	detail string, now time.Time, effect func(*sql.Tx) error) (string, error) {
	from := cmd.State
	cmd.State = edge.To
	if s.m.IsTerminal(edge.To) {
		if !cmd.TerminalAt.Valid {
			cmd.TerminalAt = sql.NullTime{Time: now, Valid: true}
		}
		if !cmd.TerminalState.Valid {
			cmd.TerminalState = sql.NullString{String: edge.To, Valid: true}
		}
	}
	if err := s.db.UpdateCommandState(ctx, tx, *cmd); err != nil {
		return "", err
	}
	if err := s.db.InsertEvent(ctx, tx, sqlite.CommandEvent{
		CommandID: cmd.CommandID, EdgeID: edge.ID, FromState: from, ToState: edge.To,
		Event: edge.Event, Detail: detail, At: now,
	}); err != nil {
		return "", err
	}
	if err := s.db.InsertAudit(ctx, tx, "command_transition", cmd.CommandID,
		fmt.Sprintf("%s %s→%s (%s)", edge.ID, from, edge.To, detail), now); err != nil {
		return "", err
	}
	if s.m.IsTerminal(edge.To) {
		if err := s.db.InsertTombstone(ctx, tx, sqlite.Tombstone{
			CommandID:  cmd.CommandID,
			EventID:    cmd.EventID,
			FinalState: edge.To,
			TerminalAt: now,
			PurgeAfter: now.Add(time.Duration(s.m.Policy().TombstoneMinDays) * 24 * time.Hour),
		}); err != nil {
			return "", err
		}
	}
	if effect != nil {
		if err := effect(tx); err != nil {
			return "", err
		}
	}
	return edge.To, nil
}

func (s *Service) withTx(ctx context.Context, fn func(tx *sql.Tx) error) error {
	tx, err := s.db.Tx(ctx)
	if err != nil {
		return err
	}
	if err := fn(tx); err != nil {
		if rollback := tx.Rollback(); rollback != nil && !errors.Is(rollback, sql.ErrTxDone) {
			if s.QueryRetention != nil {
				s.QueryRetention.MarkCommitUncertain()
			}
			return errors.Join(err, rollback)
		}
		return err
	}
	err = tx.Commit()
	if err != nil && s.QueryRetention != nil {
		s.QueryRetention.MarkCommitUncertain()
	}
	return err
}
