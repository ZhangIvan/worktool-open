// L5a（W4，I-11 硬前置）：PUT /api/v1/admin/cron-jobs/{jobId} 更新端点锁测。
// 覆盖：部分更新生效（只传变更字段，未传字段不动）/timezone 更新（IANA 校验拒
// Local/乱串，v9 语义；时区切换 next_fire 按新区本地墙钟重算）/非法输入拒/
// 并发（编辑与 TickCron 竞态——expectedNextFireMs 乐观锁令牌 → 409；无令牌时
// 事务内读-改-写合并，两次编辑不丢更新）/鉴权与审计留痕。
package admin

import (
	"context"
	"encoding/json"
	"net/http"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
)

// mustCreateCronJobForUpdate 经创建面落一条 L0 任务（type 503，UTC 缺省时区）。
func mustCreateCronJobForUpdate(t *testing.T, f *fixture, body string) string {
	t.Helper()
	st, b := f.call(t, http.MethodPost, "/api/v1/admin/cron-jobs", body, true)
	if st != http.StatusCreated {
		t.Fatalf("创建应 201，got %d %v", st, b)
	}
	job, _ := b["job"].(map[string]any)
	if job == nil || job["jobId"] == "" {
		t.Fatalf("创建响应缺 job.jobId：%v", b)
	}
	id, _ := job["jobId"].(string)
	return id
}

func TestCronJobUpdatePartialAndTimezone(t *testing.T) {
	f := newFixture(t)
	jobID := mustCreateCronJobForUpdate(t, f,
		`{"name":"每日巡检","target":"v1:robot-cron","type":503,"params":{},"cronExpr":"0 9 * * *"}`)
	path := "/api/v1/admin/cron-jobs/" + jobID
	// 基线 next：now=2026-11-03T12:00Z、UTC → 2026-11-04T09:00Z。
	baseNext := time.Date(2026, 11, 4, 9, 0, 0, 0, time.UTC).UnixMilli()

	// 时区切换（部分更新只传 timezone）：next_fire 按新区本地墙钟重算——
	// 上海 09:00（+08:00）= 01:00Z；投影回显本地墙钟。
	st, b := f.call(t, http.MethodPut, path, `{"timezone":"Asia/Shanghai"}`, true)
	if st != http.StatusOK {
		t.Fatalf("时区更新应 200，got %d %v", st, b)
	}
	job, _ := b["job"].(map[string]any)
	if job == nil || job["timezone"] != "Asia/Shanghai" {
		t.Fatalf("更新后投影须带新时区：%v", job)
	}
	if ms, _ := job["nextFireMs"].(float64); int64(ms) != time.Date(2026, 11, 4, 1, 0, 0, 0, time.UTC).UnixMilli() {
		t.Fatalf("时区切换后 next_fire 须按新区重算（上海 09:00=01:00Z），got %v", job["nextFireMs"])
	}
	if local, _ := job["nextFireLocal"].(string); local != "2026-11-04T09:00:00+08:00" {
		t.Fatalf("本地墙钟投影须为上海 09:00，got %q", local)
	}
	// name 语义保持：原 name 未传 → 不变（部分更新不覆盖未传字段）。
	if job["name"] != "每日巡检" {
		t.Fatalf("未传字段不得被覆盖：name=%v", job["name"])
	}

	// 非调度字段更新（name only）：next_fire 不重算（调度面未被触碰）。
	st, b = f.call(t, http.MethodPut, path, `{"name":"改名巡检"}`, true)
	if st != http.StatusOK {
		t.Fatalf("改名应 200，got %d %v", st, b)
	}
	job, _ = b["job"].(map[string]any)
	if job["name"] != "改名巡检" || job["timezone"] != "Asia/Shanghai" {
		t.Fatalf("改名后投影错：%v", job)
	}
	if ms, _ := job["nextFireMs"].(float64); int64(ms) != time.Date(2026, 11, 4, 1, 0, 0, 0, time.UTC).UnixMilli() {
		t.Fatalf("非调度字段更新不得重算 next_fire，got %v", job["nextFireMs"])
	}

	// 表达式更新：按任务时区（上海）重算 → 08:30+08:00 = 00:30Z。
	st, b = f.call(t, http.MethodPut, path, `{"cronExpr":"30 8 * * *"}`, true)
	if st != http.StatusOK {
		t.Fatalf("表达式更新应 200，got %d %v", st, b)
	}
	job, _ = b["job"].(map[string]any)
	if job["cronExpr"] != "30 8 * * *" || job["name"] != "改名巡检" {
		t.Fatalf("表达式更新不得动其他字段：%v", job)
	}
	if ms, _ := job["nextFireMs"].(float64); int64(ms) != time.Date(2026, 11, 4, 0, 30, 0, 0, time.UTC).UnixMilli() {
		t.Fatalf("表达式更新后 next_fire 须按新表达式重算（上海 08:30=00:30Z），got %v", job["nextFireMs"])
	}
	_ = baseNext

	// 审计留痕：每次成功更新 cron_job_updated + admin_cron_job_updated 各一。
	rows, err := f.db.QueryDump(context.Background(),
		`SELECT (SELECT COUNT(*) FROM audit_log WHERE kind='cron_job_updated'), (SELECT COUNT(*) FROM audit_log WHERE kind='admin_cron_job_updated')`)
	if err != nil || len(rows) != 1 || rows[0][0] != "3" || rows[0][1] != "3" {
		t.Fatalf("三次更新须各留两类审计各 3 条，got %v err=%v", rows, err)
	}
}

func TestCronJobUpdateInvalidRejects(t *testing.T) {
	f := newFixture(t)
	jobID := mustCreateCronJobForUpdate(t, f,
		`{"name":"每日巡检","target":"v1:robot-cron","type":503,"params":{},"cronExpr":"0 9 * * *"}`)
	path := "/api/v1/admin/cron-jobs/" + jobID
	snapshot := func() string {
		rows, err := f.db.QueryDump(context.Background(),
			`SELECT name, target, command_type, payload, cron_expr, timezone, next_fire_ms FROM cron_jobs WHERE job_id=?`, jobID)
		if err != nil || len(rows) != 1 {
			t.Fatalf("任务行读取失败: %v %v", rows, err)
		}
		raw, _ := json.Marshal(rows[0])
		return string(raw)
	}
	before := snapshot()

	// 时区非法（v9 语义）：Local / 乱串 → 400，不落库不重算。
	for _, bad := range []string{`{"timezone":"Local"}`, `{"timezone":"Not/AZone"}`, `{"timezone":"北京时间"}`} {
		st, out := f.call(t, http.MethodPut, path, bad, true)
		if st != http.StatusBadRequest {
			t.Fatalf("timezone 非法须 400（%s），got %d %v", bad, st, out)
		}
	}
	// 表达式非法 / 空表达式 → 400。
	for _, bad := range []string{`{"cronExpr":"99 * * * *"}`, `{"cronExpr":""}`} {
		st, out := f.call(t, http.MethodPut, path, bad, true)
		if st != http.StatusBadRequest {
			t.Fatalf("cronExpr 非法须 400（%s），got %d %v", bad, st, out)
		}
	}
	// riskClass 未知字段 → 400（防降级绕审批纪律，与创建面同）。
	if st, out := f.call(t, http.MethodPut, path, `{"riskClass":"L0"}`, true); st != http.StatusBadRequest {
		t.Fatalf("riskClass 须被拒 400，got %d %v", st, out)
	}
	// name/target 置空 → 400（置空非部分更新语义）。
	if st, _ := f.call(t, http.MethodPut, path, `{"name":""}`, true); st != http.StatusBadRequest {
		t.Fatalf("空 name 须 400")
	}
	if st, _ := f.call(t, http.MethodPut, path, `{"target":"  "}`, true); st != http.StatusBadRequest {
		t.Fatalf("空白 target 须 400")
	}
	// 不存在任务 → 404；无鉴权 → 401。
	if st, _ := f.call(t, http.MethodPut, "/api/v1/admin/cron-jobs/missing-job", `{"name":"x"}`, true); st != http.StatusNotFound {
		t.Fatalf("不存在任务须 404")
	}
	if st, _ := f.call(t, http.MethodPut, path, `{"name":"x"}`, false); st != http.StatusUnauthorized {
		t.Fatalf("无鉴权须 401")
	}
	// 全部拒绝后：行零变化、无 cron_job_updated 审计。
	if got := snapshot(); got != before {
		t.Fatalf("被拒请求不得改行：%s != %s", got, before)
	}
	rows, _ := f.db.QueryDump(context.Background(), `SELECT COUNT(*) FROM audit_log WHERE kind='cron_job_updated'`)
	if len(rows) != 1 || rows[0][0] != "0" {
		t.Fatalf("被拒请求不得落更新审计，got %v", rows)
	}
}

func TestCronJobUpdateConcurrentNoLostUpdate(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	jobID := mustCreateCronJobForUpdate(t, f,
		`{"name":"并发任务","target":"v1:robot-cron","type":503,"params":{},"cronExpr":"0 9 * * *"}`)
	path := "/api/v1/admin/cron-jobs/" + jobID

	// 编辑 A（name）与编辑 B（cronExpr）先后落：最终行两者并存（无丢更）。
	if st, b := f.call(t, http.MethodPut, path, `{"name":"并发A"}`, true); st != http.StatusOK {
		t.Fatalf("编辑A应 200，got %d %v", st, b)
	}
	st, b := f.call(t, http.MethodPut, path, `{"cronExpr":"30 8 * * *"}`, true)
	if st != http.StatusOK {
		t.Fatalf("编辑B应 200，got %d %v", st, b)
	}
	job, _ := b["job"].(map[string]any)
	if job["name"] != "并发A" || job["cronExpr"] != "30 8 * * *" {
		t.Fatalf("两次编辑须并存（不丢更）：%v", job)
	}
	afterB, _ := job["nextFireMs"].(float64)

	// 携令牌编辑（令牌=当前 next_fire）→ 200（令牌吻合）。
	st, b = f.call(t, http.MethodPut, path,
		`{"name":"并发C","expectedNextFireMs":`+itoa64(int64(afterB))+`}`, true)
	if st != http.StatusOK {
		t.Fatalf("吻合令牌编辑应 200，got %d %v", st, b)
	}

	// TickCron 推进（编辑与调度竞态）：时钟推进到触发后 → next_fire 前移
	//（本任务 UTC、B 后 next=2026-11-04T08:30Z；09:00Z 已到）。
	*f.now = time.Date(2026, 11, 4, 9, 0, 0, 0, time.UTC)
	if _, err := f.s.pipeline.TickCron(ctx); err != nil {
		t.Fatalf("TickCron 失败: %v", err)
	}
	row, ok, err := f.s.pipeline.GetCronJob(ctx, jobID)
	if err != nil || !ok {
		t.Fatalf("任务读取失败: %v %v", ok, err)
	}
	if !row.NextFireAt.After(time.UnixMilli(int64(afterB))) {
		t.Fatalf("TickCron 后 next_fire 应前移，got %v", row.NextFireAt)
	}
	// 过期令牌（编辑与 TickCron 竞态的乐观锁防护）→ 409，行不被半改。
	st, b = f.call(t, http.MethodPut, path,
		`{"name":"并发D","expectedNextFireMs":`+itoa64(int64(afterB))+`}`, true)
	if st != http.StatusConflict {
		t.Fatalf("过期令牌编辑须 409，got %d %v", st, b)
	}
	cur, _, _ := f.s.pipeline.GetCronJob(ctx, jobID)
	if cur.Name != "并发C" {
		t.Fatalf("409 编辑不得落半改：name=%s", cur.Name)
	}
	// 无令牌编辑（服务端事务内新鲜读）→ 200，适配上TickCron 后的行。
	if st, b = f.call(t, http.MethodPut, path, `{"name":"并发E"}`, true); st != http.StatusOK {
		t.Fatalf("无令牌编辑应 200，got %d %v", st, b)
	}
	cur, _, _ = f.s.pipeline.GetCronJob(ctx, jobID)
	if cur.Name != "并发E" || !cur.NextFireAt.Equal(row.NextFireAt) {
		t.Fatalf("无令牌编辑不得重算调度：%+v", cur)
	}
}

func TestCronJobUpdateL2ApprovalRebinding(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	// 常设审批（219 解散群，L2）——payload 与管理面 params 合成形态一致
	//（json.Marshal 排序键：{"groupName":...,"type":219}）。
	p1, _ := json.Marshal(map[string]any{"type": 219, "groupName": "交付群"})
	ap1, err := f.s.pipeline.RequestApproval(ctx, approvalReq("op-1", "v1:robot-l2", 219, string(p1)))
	if err != nil {
		t.Fatal(err)
	}
	if err := f.s.pipeline.DecideApproval(ctx, ap1.ApprovalID, "approver-x", true, "常设放行"); err != nil {
		t.Fatal(err)
	}
	jobID := mustCreateCronJobForUpdate(t, f,
		`{"name":"高危任务","target":"v1:robot-l2","type":219,"params":{"groupName":"交付群"},"cronExpr":"0 3 * * *","approvalId":"`+ap1.ApprovalID+`"}`)
	path := "/api/v1/admin/cron-jobs/" + jobID

	// payload 变更而审批指纹未跟随 → 409 APPROVAL_MISMATCH（FR-53 审批与参数绑定）。
	if st, out := f.call(t, http.MethodPut, path, `{"params":{"groupName":"另一群"}}`, true); st != http.StatusConflict {
		t.Fatalf("指纹不一致须 409，got %d %v", st, out)
	}
	// 换绑匹配新 payload 的常设审批 → 200。
	p2, _ := json.Marshal(map[string]any{"type": 219, "groupName": "另一群"})
	ap2, err := f.s.pipeline.RequestApproval(ctx, approvalReq("op-1", "v1:robot-l2", 219, string(p2)))
	if err != nil {
		t.Fatal(err)
	}
	if err := f.s.pipeline.DecideApproval(ctx, ap2.ApprovalID, "approver-x", true, "常设放行二"); err != nil {
		t.Fatal(err)
	}
	st, b := f.call(t, http.MethodPut, path,
		`{"params":{"groupName":"另一群"},"approvalId":"`+ap2.ApprovalID+`"}`, true)
	if st != http.StatusOK {
		t.Fatalf("换绑审批更新应 200，got %d %v", st, b)
	}
	cur, _, _ := f.s.pipeline.GetCronJob(ctx, jobID)
	if cur.ApprovalID != ap2.ApprovalID || cur.Payload != string(p2) {
		t.Fatalf("更新后审批/载荷错：%+v", cur)
	}
	// type 变更到 L0（204）+ payload 同步：L2 门不再适用（无需审批绑定）。
	st, b = f.call(t, http.MethodPut, path, `{"type":204,"params":{"titleList":["成员甲"],"receivedName":"发送人昵称","originalContent":"原文","receivedContent":"收到"}}`, true)
	if st != http.StatusOK {
		t.Fatalf("type 降级更新应 200，got %d %v", st, b)
	}
	cur, _, _ = f.s.pipeline.GetCronJob(ctx, jobID)
	if cur.CommandType != 204 || cur.RiskClass != "L0" {
		t.Fatalf("type 变更须重分级：%+v", cur)
	}
	var probe map[string]any
	if err := json.Unmarshal([]byte(cur.Payload), &probe); err != nil || int(probe["type"].(float64)) != 204 {
		t.Fatalf("type 变更后载荷 type 键须同步：%s", cur.Payload)
	}
}

// approvalReq 为 L2 审批登记的便捷构造（常设）。
func approvalReq(actor, target string, typ int, payload string) scheduler.ApprovalRequestInput {
	return scheduler.ApprovalRequestInput{Actor: actor, Target: target, CommandType: typ, Payload: payload, Recurring: true}
}

func itoa64(v int64) string {
	b, _ := json.Marshal(v)
	return string(b)
}
