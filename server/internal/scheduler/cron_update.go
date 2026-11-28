// cron 任务更新（W4 L5a，I-11 硬前置）：PUT /api/v1/admin/cron-jobs/{jobId}
// 的调度内核侧实现。部分更新（nil 指针=不改）+ 与创建同链校验（表达式/时区
// v9 语义/载荷/QUERY 可用性门/L2 常设审批指纹绑定）+ 乐观锁并发防护：
//   - 编辑与 TickCron 竞态：TickCron 每次触发都推进 next_fire_ms，故条件写
//     「WHERE job_id=? AND next_fire_ms=<期望值>」即等效乐观锁（与
//     AdvanceCronJobFireTx 同型）；期望值默认取本事务内观察值（writer 锁下
//     读-改-写原子，无夹缝），调用方可传客户端持有的令牌（expectedNextFireMs）
//     拒绝已过期视图 → ErrCronJobConcurrentUpdate（409）。
//   - 事务容器 = WithAuthorizedAdminMutation（writer 锁 + 管理凭据复验 +
//     全部写与审计同事务回滚）。
//   - 审计：cron_job_updated（字段级明细）+ admin_cron_job_updated（管理面
//     来源标记），调度面变更首次重算遇 DST 缺口/歧义另落 cron_dst_*（与创建
//     同型）。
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

// CronJobPatch 为部分更新输入（nil = 不改该字段；payload 为最终 JSON 字符串）。
// 无 riskClass——恒按类型分级（管理面纪律，与创建面同源）。
type CronJobPatch struct {
	Name        *string
	Target      *string
	CommandType *int
	Payload     *string
	CronExpr    *string
	ApprovalID  *string
	Timezone    *string
}

// ErrCronJobConcurrentUpdate 为乐观锁冲突：任务行已被并发修改（TickCron 推进/
// 并发编辑），调用方应重读后重试（HTTP 面 409）。
var ErrCronJobConcurrentUpdate = errors.New("scheduler/cron: 任务行已被并发修改（期望 next_fire 失配；请重读后重试）")

// UpdateAuthorizedAdminCronJob 更新任务（管理面授权路径）。返回更新后任务行与
// 变更字段名列表。expectedNextFireMs>0 时作为乐观锁令牌（客户端持有的行版本，
// 失配即 ErrCronJobConcurrentUpdate）；=0 时用本事务内观察值（等效防护，编辑
// 与 TickCron 不会交错丢失更新）。
func (s *Service) UpdateAuthorizedAdminCronJob(ctx context.Context, jobID string, patch CronJobPatch, expectedNextFireMs int64, adminHash string) (sqlite.CronJob, []string, error) {
	var out sqlite.CronJob
	var changed []string
	err := s.db.WithAuthorizedAdminMutation(ctx, adminHash, func(tx *sql.Tx) error {
		cur, ok, err := s.db.GetCronJobTx(ctx, tx, jobID)
		if err != nil {
			return err
		}
		if !ok {
			return sqlite.ErrNotFound
		}
		merged := cur
		if patch.Name != nil {
			merged.Name = *patch.Name
			changed = append(changed, "name")
		}
		if patch.Target != nil {
			merged.Target = *patch.Target
			changed = append(changed, "target")
		}
		if patch.CommandType != nil {
			merged.CommandType = *patch.CommandType
			changed = append(changed, "type")
		}
		if patch.Payload != nil {
			merged.Payload = *patch.Payload
			changed = append(changed, "payload")
		}
		if patch.CronExpr != nil {
			merged.CronExpr = *patch.CronExpr
			changed = append(changed, "cronExpr")
		}
		if patch.ApprovalID != nil {
			merged.ApprovalID = *patch.ApprovalID
			changed = append(changed, "approvalId")
		}
		if patch.Timezone != nil {
			merged.Timezone = *patch.Timezone
			changed = append(changed, "timezone")
		}
		// type 变更而载荷未显式提供：把现有载荷 JSON 的 type 键改写为新值
		//（与创建面 {type:N, ...params} 合成形态一致；validatePayload 要求
		// payload.type == commandType）。现有载荷非对象（手工改库）→ 输入错。
		if patch.CommandType != nil && patch.Payload == nil {
			var obj map[string]json.RawMessage
			if err := json.Unmarshal([]byte(cur.Payload), &obj); err != nil {
				return &CronInputError{Err: fmt.Errorf("scheduler/cron: type 变更须改写载荷 type 键，但现有 payload 非对象（请显式传 payload）: %w", err)}
			}
			if obj == nil {
				// 字面量 null 能被成功解码成 nil map，随后 obj["type"]=… 会 panic（与 console.go / batches_admin.go 同款守卫）。
				return &CronInputError{Err: errors.New("scheduler/cron: type 变更须改写载荷 type 键，但现有 payload 是 JSON null（请显式传 payload）")}
			}
			typeRaw, merr := json.Marshal(*patch.CommandType)
			if merr != nil {
				return &CronInputError{Err: merr}
			}
			obj["type"] = typeRaw
			rewritten, merr := json.Marshal(obj)
			if merr != nil {
				return &CronInputError{Err: merr}
			}
			merged.Payload = string(rewritten)
			if changed[len(changed)-1] != "payload" {
				changed = append(changed, "payload")
			}
		}
		// —— 校验链（与 prepareCronJob 同源）——
		expr, err := ParseCron(merged.CronExpr)
		if err != nil {
			return &CronInputError{Err: err}
		}
		timezone, err := ValidateCronTimezone(merged.Timezone)
		if err != nil {
			return &CronInputError{Err: err}
		}
		merged.Timezone = timezone
		if patch.CommandType != nil {
			if (merged.CommandType == 508 || merged.CommandType == 514) && !s.db.ExtendedQueryEnabled(merged.CommandType) {
				return &CronInputError{Err: fmt.Errorf("QUERY_RESULTS_UNAVAILABLE")}
			}
			if merged.CommandType == 239 && !s.db.Query239Enabled() {
				return &CronInputError{Err: fmt.Errorf("QUERY239_UNAVAILABLE: attached QR retention must be explicitly enabled")}
			}
		}
		if err := validatePayload(merged.CommandType, merged.Payload); err != nil {
			return &CronInputError{Err: err}
		}
		merged.RiskClass = ClassifyRisk(merged.CommandType)
		loc, lerr := time.LoadLocation(timezone)
		if lerr != nil {
			return &CronInputError{Err: fmt.Errorf("scheduler/cron: timezone %q 加载失败: %w", timezone, lerr)}
		}
		// —— L2 常设审批门（与 insertCronJob 同链，按合并后值复验指纹）——
		if merged.RiskClass == RiskL2 {
			if merged.ApprovalID == "" {
				return &GuardError{Code: ErrCodeApprovalNeeded,
					Msg: "L2 定时任务须绑定常设审批（Recurring=true）——更新后参数仍受审批指纹绑定（FR-53）"}
			}
			a, ok, err := s.db.GetApprovalTx(ctx, tx, merged.ApprovalID)
			if err != nil {
				return err
			}
			if !ok || a.Status != "approved" || !a.Recurring {
				return &GuardError{Code: ErrCodeApprovalMismatch,
					Msg: fmt.Sprintf("绑定审批 %s 须为 approved 且常设（Recurring）", merged.ApprovalID)}
			}
			if a.ParamsDigest != ApprovalDigest(merged.Target, merged.CommandType, merged.Payload) {
				return &GuardError{Code: ErrCodeApprovalMismatch,
					Msg: "绑定审批参数指纹与更新后任务参数不一致（审批与参数绑定，防审批 A 提交 B）"}
			}
		}
		// —— 调度面变更（表达式/时区）→ next_fire 自当前时刻按新表达式新区
		//    重算（NextWithDST：DST 缺口顺延/重复取首次）；其余变更不动调度。
		now := s.Now().UTC()
		next := cur.NextFireAt
		var dstNote string
		if (patch.CronExpr != nil && merged.CronExpr != cur.CronExpr) || (patch.Timezone != nil && timezone != cur.Timezone) {
			var has bool
			next, dstNote, has = expr.NextWithDST(now.In(loc))
			if !has {
				return &CronInputError{Err: fmt.Errorf("scheduler/cron: 表达式 %q 在 8 个日历年内无可触发时刻", merged.CronExpr)}
			}
			changed = append(changed, "schedule")
		}
		// —— 乐观锁条件写（等效乐观锁：TickCron 推进必改 next_fire_ms）——
		expected := cur.NextFireAt.UnixMilli()
		if expectedNextFireMs > 0 {
			expected = expectedNextFireMs
		}
		res, err := tx.ExecContext(ctx, `
UPDATE cron_jobs SET name=?, target=?, command_type=?, payload=?, cron_expr=?, risk_class=?, approval_id=?, timezone=?, next_fire_ms=?
WHERE job_id=? AND next_fire_ms=?`,
			merged.Name, merged.Target, merged.CommandType, merged.Payload, merged.CronExpr, merged.RiskClass,
			merged.ApprovalID, timezone, next.UnixMilli(), jobID, expected)
		if err != nil {
			return err
		}
		n, err := res.RowsAffected()
		if err != nil {
			return err
		}
		if n == 0 {
			return ErrCronJobConcurrentUpdate
		}
		merged.NextFireAt = next
		// —— 审计（两行：内核留痕 + 管理面来源）——
		detail := fmt.Sprintf("fields=[%s] name=%s target=%s type=%d expr=%s risk=%s tz=%s next=%s",
			joinFields(changed), merged.Name, merged.Target, merged.CommandType, merged.CronExpr, merged.RiskClass, merged.Timezone, next.UTC().Format(time.RFC3339))
		if err := s.db.InsertAudit(ctx, tx, "cron_job_updated", jobID, detail, now); err != nil {
			return err
		}
		if dstNote != "" {
			if err := s.insertDSTAudit(ctx, tx, jobID, dstNote, now); err != nil {
				return err
			}
		}
		if err := s.db.InsertAudit(ctx, tx, "admin_cron_job_updated", jobID,
			"管理面更新定时任务 fields=["+joinFields(changed)+"]", now); err != nil {
			return err
		}
		out = merged
		return nil
	})
	if err != nil {
		return sqlite.CronJob{}, nil, err
	}
	return out, changed, nil
}

func joinFields(fields []string) string {
	out := ""
	for i, f := range fields {
		if i > 0 {
			out += ","
		}
		out += f
	}
	return out
}
