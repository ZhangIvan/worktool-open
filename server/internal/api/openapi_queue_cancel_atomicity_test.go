// Q7（W6-AUDIT-P3 LOW-1 勘误后真实坐标）OpenAPI 取消面同构测试：真 SQLite +
// 真管线 httptest，无接口 mock。对齐 P3-CANCEL-QUEUE 测试手法
// （admin/queue_partial_cancel_test.go + scheduler/reliability_storage_fault_test.go）：
//   - 每条取消原子：复用 CancelQueuedWithReceipt（E04 状态+事件+审计+墓碑+101018
//     回执同事务），注入单条回执写失败（SQLite 触发器 RAISE(ABORT) 仅命中该条
//     command_id）→ 整条回滚（指令保持 queued、零回执、无 E04 事件），其余条目
//     正常取消——真实部分成功场景；触发器移除后重试可恢复；
//   - 部分成功机读报告一致性：{attempted,cleared,skipped,failed,results[]} 与
//     admin clears 形态对齐，且既有契约字段（operationId/cleared/commandIds 及
//     指定取消面的 status/errorCode/errorCodeName）原样保留、语义不变；
//   - 指定取消（305）单条：回执写失败 → 整体回滚 500（无「已取消无回执」半提交），
//     恢复后携新审批重试成功；
//   - 分类（并发迁出 not_queued / 不存在 not_found）与 admin cancelQueuedOne 同构。
package api

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

// seedOpenAPIQueued 经真实 REST 面提交 n 条排队指令（203 无设备连接即留 queued，
// 载荷逐条唯一避开 101014 去重），返回 FIFO 序 commandId。
func seedOpenAPIQueued(t *testing.T, f *openapiFixture, room string, n int) []string {
	t.Helper()
	ids := []string{}
	for i := 0; i < n; i++ {
		status, env := f.post(t,
			`{"type":203,"targetRoom":"`+room+`","receivedContent":"q7-`+string(rune('a'+i))+`"}`, nil)
		if status != http.StatusOK || codeOf(t, env) != 0 {
			t.Fatalf("排队提交 %d 应 200/0，got %d %v", i, status, env)
		}
		ids = append(ids, dataMap(t, env)["commandId"].(string))
	}
	return ids
}

// openapiQueueItemState 读指令现行状态（直查库——断言以真实落库为准）。
func openapiQueueItemState(t *testing.T, f *openapiFixture, commandID string) string {
	t.Helper()
	rows, err := f.db.QueryDump(context.Background(),
		`SELECT state FROM commands WHERE command_id = ?`, commandID)
	if err != nil || len(rows) != 1 {
		t.Fatalf("读状态失败 %s: rows=%v err=%v", commandID, rows, err)
	}
	return rows[0][0]
}

// openapiOutboxReceipts 数指令的 exec_result 回执载荷（cancelled ⟺ 恰 1 条 101018）。
func openapiOutboxReceipts(t *testing.T, f *openapiFixture, commandID string) []string {
	t.Helper()
	rows, err := f.db.QueryDump(context.Background(),
		`SELECT payload FROM outbox WHERE command_id = ? AND kind = 'exec_result'`, commandID)
	if err != nil {
		t.Fatal(err)
	}
	out := []string{}
	for _, r := range rows {
		out = append(out, r[0])
	}
	return out
}

// TestOpenAPIQueueClearPartialSuccessAtomicity 批内单条回执写失败（触发器仅命中
// 该条 command_id）→ 部分成功：其余条目取消成功且各恰一条 101018 回执（回执
// errorReason 携操作 operationId，归因机读一致）；失败条目整体回滚保持 queued
// （零回执、无 E04 事件）；HTTP 200 逐条机读结果如实且既有契约字段原样；聚合
// 审计 detail 机读 JSON；触发器移除后重试清空 → 失败条目取消成功（可恢复，幂等）。
func TestOpenAPIQueueClearPartialSuccessAtomicity(t *testing.T) {
	f := newOpenAPIFixture(t)
	ctx := context.Background()
	ids := seedOpenAPIQueued(t, f, "q7-部分成功群", 3)

	// 仅 ids[1] 的 outbox 插入失败（同一事务内 → 整条取消回滚）。
	// SQLite 触发器 DDL 不接受参数绑定：commandId 为服务端生成 UUID（hex+-），
	// 校验后内联（防注入面不放宽；与 P3 admin 测试同手法）。
	if strings.ContainsAny(ids[1], "'\";") {
		t.Fatalf("合成 commandId 形态异常：%s", ids[1])
	}
	if _, err := f.db.Exec(ctx,
		`CREATE TRIGGER q7_synth_fail BEFORE INSERT ON outbox WHEN NEW.command_id = '`+ids[1]+`' BEGIN SELECT RAISE(ABORT,'synthetic storage failure'); END`); err != nil {
		t.Fatal(err)
	}

	// L2 审批门（REV-SRV-05）：未携审批 → 202 登记；决议后携号执行。
	status, env := f.rest(t, http.MethodDelete, "queue", "", nil)
	if status != http.StatusAccepted || codeOf(t, env) != openapiCodeApprovalRequired {
		t.Fatalf("清空未携审批应 202/%d: %d %v", openapiCodeApprovalRequired, status, env)
	}
	clearApproval := f.approveQueueOp(t, env)
	status, env = f.queueOpWithApproval(t, http.MethodDelete, "queue", clearApproval)
	if status != http.StatusOK || codeOf(t, env) != 0 {
		t.Fatalf("部分完成应 200（逐条结果），got %d %v", status, env)
	}
	d := dataMap(t, env)
	opID, _ := d["operationId"].(string)
	if opID == "" {
		t.Fatalf("既有契约字段 operationId 应保留: %v", d)
	}
	// 部分成功机读计数（与 admin clears 形态对齐）。
	if d["attempted"].(float64) != 3 || d["cleared"].(float64) != 2 ||
		d["failed"].(float64) != 1 || d["skipped"].(float64) != 0 {
		t.Fatalf("计数应 attempted=3 cleared=2 failed=1 skipped=0：%v", d)
	}
	if d["truncated"] != false {
		t.Fatalf("3 条不应截断：%v", d)
	}
	// 逐条结果机读一致性。
	results, _ := d["results"].([]any)
	if len(results) != 3 {
		t.Fatalf("逐条结果应 3 条：%v", results)
	}
	byStatus := map[string]string{}
	for _, r := range results {
		m := r.(map[string]any)
		byStatus[m["commandId"].(string)] = m["status"].(string)
		if m["commandId"] == ids[1] {
			if m["status"] != "failed" || !strings.Contains(m["error"].(string), "synthetic storage failure") {
				t.Fatalf("失败条目应带错误串：%v", m)
			}
		}
	}
	if byStatus[ids[0]] != "cancelled" || byStatus[ids[2]] != "cancelled" || byStatus[ids[1]] != "failed" {
		t.Fatalf("逐条结果错误：%v", byStatus)
	}
	// 既有契约字段语义不变：cleared=成功取消条数、commandIds=成功取消清单（FIFO）。
	cmdIDs, _ := d["commandIds"].([]any)
	if len(cmdIDs) != 2 || cmdIDs[0] != ids[0] || cmdIDs[1] != ids[2] {
		t.Fatalf("commandIds 应恰为成功取消清单（FIFO）：%v", cmdIDs)
	}

	// 原子性落库断言：成功条 ⟹ cancelled + 恰 1 条 101018（errorReason 携
	// operationId 归因）；失败条 ⟹ 仍 queued、零回执、无 E04 事件（不存在
	// 「已取消无回执」中间态）。
	for _, id := range []string{ids[0], ids[2]} {
		if got := openapiQueueItemState(t, f, id); got != "cancelled" {
			t.Fatalf("%s 应 cancelled，got %s", id, got)
		}
		rc := openapiOutboxReceipts(t, f, id)
		if len(rc) != 1 || !strings.Contains(rc[0], `"errorCode":101018`) {
			t.Fatalf("%s 应恰 1 条 101018 回执：%v", id, rc)
		}
		if !strings.Contains(rc[0], opID) {
			t.Fatalf("%s 回执 errorReason 应携操作 operationId=%s：%s", id, opID, rc[0])
		}
	}
	if got := openapiQueueItemState(t, f, ids[1]); got != "queued" {
		t.Fatalf("失败条目应保持 queued（整条回滚），got %s", got)
	}
	if rc := openapiOutboxReceipts(t, f, ids[1]); len(rc) != 0 {
		t.Fatalf("失败条目不应有回执：%v", rc)
	}
	evRows, err := f.db.QueryDump(ctx, `SELECT edge_id FROM command_events WHERE command_id = ?`, ids[1])
	if err != nil || len(evRows) != 1 || evRows[0][0] != "E01" {
		t.Fatalf("失败条目应只有 E01（无 E04）：%v err=%v", evRows, err)
	}

	// 聚合审计机读化：openapi_v1_queue_clear detail JSON 可解析，既有字段保留 +
	// 部分成功增量（attempted/cancelled/failed）。
	auditRows, err := f.db.QueryDump(ctx,
		`SELECT detail FROM audit_log WHERE kind='openapi_v1_queue_clear' AND subject=?`, f.robot)
	if err != nil || len(auditRows) != 1 {
		t.Fatalf("应恰 1 条聚合审计：%v err=%v", auditRows, err)
	}
	var detail struct {
		OperationID string   `json:"operationId"`
		Cleared     int      `json:"cleared"`
		Attempted   int      `json:"attempted"`
		Cancelled   []string `json:"cancelled"`
		Failed      []struct {
			CommandID string `json:"commandId"`
			Error     string `json:"error"`
		} `json:"failed"`
	}
	if err := json.Unmarshal([]byte(auditRows[0][0]), &detail); err != nil {
		t.Fatalf("审计 detail 应为机读 JSON：%v ← %s", err, auditRows[0][0])
	}
	if detail.OperationID != opID || detail.Cleared != 2 || detail.Attempted != 3 ||
		len(detail.Cancelled) != 2 || detail.Cancelled[0] != ids[0] || detail.Cancelled[1] != ids[2] ||
		len(detail.Failed) != 1 || detail.Failed[0].CommandID != ids[1] ||
		!strings.Contains(detail.Failed[0].Error, "synthetic storage failure") {
		t.Fatalf("审计 detail 内容错误：%+v", detail)
	}

	// 触发器移除 → 重试清空（一次性审批已消费，须走新审批）：失败条目本次取消
	// 成功（可恢复），队列清空；新操作回执归因新 operationId。
	if _, err := f.db.Exec(ctx, `DROP TRIGGER q7_synth_fail`); err != nil {
		t.Fatal(err)
	}
	status, env = f.rest(t, http.MethodDelete, "queue", "", nil)
	if status != http.StatusAccepted {
		t.Fatalf("已消费审批后再清须重新登记审批（202）: %d %v", status, env)
	}
	clearApproval2 := f.approveQueueOp(t, env)
	status, env = f.queueOpWithApproval(t, http.MethodDelete, "queue", clearApproval2)
	if status != http.StatusOK || codeOf(t, env) != 0 {
		t.Fatalf("重试清空应 200: %d %v", status, env)
	}
	d = dataMap(t, env)
	if d["cleared"].(float64) != 1 || d["failed"].(float64) != 0 || d["attempted"].(float64) != 1 {
		t.Fatalf("重试应清余 1 条（可恢复）：%v", d)
	}
	if got := openapiQueueItemState(t, f, ids[1]); got != "cancelled" {
		t.Fatalf("重试后应 cancelled，got %s", got)
	}
	rc := openapiOutboxReceipts(t, f, ids[1])
	if len(rc) != 1 || !strings.Contains(rc[0], `"errorCode":101018`) {
		t.Fatalf("重试后应恰 1 条 101018：%v", rc)
	}
	if !strings.Contains(rc[0], d["operationId"].(string)) {
		t.Fatalf("重试回执应归因新 operationId：%v", d)
	}
	_, env = f.rest(t, http.MethodGet, "queue", "", nil)
	if dataMap(t, env)["count"].(float64) != 0 {
		t.Fatalf("清空后队列应空：%v", env)
	}
}

// TestOpenAPIQueueCancelOneAtomicityRollback 指定取消（305）单条：回执写失败 →
// 整体回滚（500 但状态未生效——不再有两段式「已取消无回执」半提交）；恢复后携
// 新审批重试成功，既有契约响应形状（status/errorCode/errorCodeName/operationId）
// 原样保留。
func TestOpenAPIQueueCancelOneAtomicityRollback(t *testing.T) {
	f := newOpenAPIFixture(t)
	ctx := context.Background()
	ids := seedOpenAPIQueued(t, f, "q7-单条回滚群", 1)

	if _, err := f.db.Exec(ctx,
		`CREATE TRIGGER q7_synth_fail_all BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT,'synthetic storage failure'); END`); err != nil {
		t.Fatal(err)
	}
	status, env := f.rest(t, http.MethodDelete, "queue/"+ids[0], "", nil)
	if status != http.StatusAccepted || codeOf(t, env) != openapiCodeApprovalRequired {
		t.Fatalf("指定取消未携审批应 202/%d: %d %v", openapiCodeApprovalRequired, status, env)
	}
	cancelApproval := f.approveQueueOp(t, env)
	status, env = f.queueOpWithApproval(t, http.MethodDelete, "queue/"+ids[0], cancelApproval)
	if status != http.StatusInternalServerError || codeOf(t, env) != 101001 {
		t.Fatalf("回执写失败应 500/101001，got %d %v", status, env)
	}
	if got := openapiQueueItemState(t, f, ids[0]); got != "queued" {
		t.Fatalf("失败必须整体回滚保持 queued（旧两段式实现会半提交 cancelled），got %s", got)
	}
	if rc := openapiOutboxReceipts(t, f, ids[0]); len(rc) != 0 {
		t.Fatalf("失败不应有回执：%v", rc)
	}
	evRows, err := f.db.QueryDump(ctx, `SELECT edge_id FROM command_events WHERE command_id = ?`, ids[0])
	if err != nil || len(evRows) != 1 || evRows[0][0] != "E01" {
		t.Fatalf("失败应只有 E01（无 E04 取消事件）：%v err=%v", evRows, err)
	}

	// 恢复 → 新审批重试（一次性审批已在执行前消费）：取消成功 + 恰 1 条 101018。
	if _, err := f.db.Exec(ctx, `DROP TRIGGER q7_synth_fail_all`); err != nil {
		t.Fatal(err)
	}
	status, env = f.rest(t, http.MethodDelete, "queue/"+ids[0], "", nil)
	if status != http.StatusAccepted {
		t.Fatalf("审批已烧须重新登记（202）: %d %v", status, env)
	}
	cancelApproval2 := f.approveQueueOp(t, env)
	status, env = f.queueOpWithApproval(t, http.MethodDelete, "queue/"+ids[0], cancelApproval2)
	if status != http.StatusOK || codeOf(t, env) != 0 {
		t.Fatalf("恢复后重试应 200: %d %v", status, env)
	}
	d := dataMap(t, env)
	// 既有契约字段逐一保留（冻结面不动）。
	if d["commandId"] != ids[0] || d["status"] != "cancelled" ||
		d["errorCode"].(float64) != openapiUpstreamInstrCancelled || d["errorCodeName"] != "指令取消" {
		t.Fatalf("指定取消响应既有字段应原样：%v", d)
	}
	opID, _ := d["operationId"].(string)
	if opID == "" {
		t.Fatalf("operationId 应保留：%v", d)
	}
	rc := openapiOutboxReceipts(t, f, ids[0])
	if len(rc) != 1 || !strings.Contains(rc[0], `"errorCode":101018`) || !strings.Contains(rc[0], opID) {
		t.Fatalf("应恰 1 条 101018 且归因 operationId：%v", rc)
	}
	if got := openapiQueueItemState(t, f, ids[0]); got != "cancelled" {
		t.Fatalf("重试后应 cancelled，got %s", got)
	}
	rows, err := f.db.QueryDump(ctx,
		`SELECT detail FROM audit_log WHERE kind='openapi_v1_queue_cancel' AND subject=?`, f.robot)
	if err != nil || len(rows) != 1 || !strings.Contains(rows[0][0], ids[0]) {
		t.Fatalf("应落指定取消审计：%v err=%v", rows, err)
	}
}

// TestOpenAPICancelQueuedOneClassification 分类同构（与 admin
// TestQueueCancelClassification 对齐）：并发迁出归 not_queued（携现行状态，不判
// 失败——重试语义为跳过）；不存在归 not_found（防御路径）。
func TestOpenAPICancelQueuedOneClassification(t *testing.T) {
	f := newOpenAPIFixture(t)
	ctx := context.Background()
	ids := seedOpenAPIQueued(t, f, "q7-分类群", 1)
	// 快照后并发迁出（等价竞态）：直接推进状态机外显状态 dispatched。
	if _, err := f.db.Exec(ctx,
		`UPDATE commands SET state='dispatched' WHERE command_id = ?`, ids[0]); err != nil {
		t.Fatal(err)
	}
	out := f.api.cancelQueuedOne(ctx, ids[0], "openapi:"+f.robot, "q7-分类")
	if out.Status != "not_queued" || out.State != "dispatched" {
		t.Fatalf("非 queued 应分类 not_queued/dispatched：%+v", out)
	}
	if got := openapiQueueItemState(t, f, ids[0]); got != "dispatched" {
		t.Fatalf("dispatched 不应被取消触碰：%s", got)
	}
	out = f.api.cancelQueuedOne(ctx, "no-such-cmd", "openapi:"+f.robot, "q7-分类")
	if out.Status != "not_found" {
		t.Fatalf("不存在应分类 not_found：%+v", out)
	}
}
