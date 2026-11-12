// P3-CANCEL-QUEUE 部分成功原子性测试（真 SQLite + 真管线 httptest，无接口 mock）：
//   - 每条取消原子：状态迁移+事件+审计+墓碑+101018 回执同事务，注入回执写
//     失败（SQLite 触发器 RAISE(ABORT)，与 reliability_storage_fault_test.go 同
//     手法）→ 整条回滚（指令保持 queued、无回执、无 E04 事件），重试可恢复；
//   - 批量清空部分成功：单条失败不中断批次，HTTP 200 携带逐条结果；
//   - 对账读回：GET /api/v1/admin/queue/clears 投影机读审计（含 legacy 旧格式）；
//   - 空队列 ≠ 成功：判断依据只有读回的服务端记录。
package admin

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"
)

// seedQueued 提交 n 条真实排队指令（503 L0，无设备连接即留 queued），返回 FIFO 序 ID。
func seedQueued(t *testing.T, f *fixture, target string, n int) []string {
	t.Helper()
	ids := []string{}
	for i := 0; i < n; i++ {
		*f.now = f.now.Add(time.Second)
		st, b := f.call(t, http.MethodPost, "/api/v1/admin/commands",
			`{"target":"`+target+`","type":503,"params":{"receivedContent":"p3-`+string(rune('a'+i))+`"}}`, true)
		if st != http.StatusCreated {
			t.Fatalf("排队提交 %d 应 201，got %d %v", i, st, b)
		}
		ids = append(ids, b["commandId"].(string))
	}
	return ids
}

// queueItemState 读指令现行状态（直查库——断言以真实落库为准）。
func queueItemState(t *testing.T, f *fixture, commandID string) string {
	t.Helper()
	rows, err := f.db.QueryDump(context.Background(),
		`SELECT state FROM commands WHERE command_id = ?`, commandID)
	if err != nil || len(rows) != 1 {
		t.Fatalf("读状态失败 %s: rows=%v err=%v", commandID, rows, err)
	}
	return rows[0][0]
}

// outboxReceipts 数指令的 101018 exec_result 回执行数（cancelled ⟺ 恰 1 条）。
func outboxReceipts(t *testing.T, f *fixture, commandID string) []string {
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

// TestQueueClearPartialSuccessAtomicity 批内单条回执写失败（触发器仅命中该条
// command_id）→ 部分成功：其余条目取消成功且各恰有一条 101018 回执；失败条目
// 整体回滚保持 queued（无回执、无 E04 事件）；HTTP 200 逐条结果如实；触发器
// 移除后重试清空 → 失败条目取消成功（可恢复，幂等）。
func TestQueueClearPartialSuccessAtomicity(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	const target = "dev-p3-part-001"
	ids := seedQueued(t, f, target, 3)

	// 仅 ids[1] 的 outbox 插入失败（同一事务内 → 整条取消回滚）。
	// SQLite 触发器 DDL 不接受参数绑定：commandId 为服务端生成 UUID（hex+-），
	// 校验后内联（防注入面不放宽）。
	if strings.ContainsAny(ids[1], "'\";") {
		t.Fatalf("合成 commandId 形态异常：%s", ids[1])
	}
	if _, err := f.db.Exec(ctx,
		`CREATE TRIGGER p3_synth_fail BEFORE INSERT ON outbox WHEN NEW.command_id = '`+ids[1]+`' BEGIN SELECT RAISE(ABORT,'synthetic storage failure'); END`); err != nil {
		t.Fatal(err)
	}

	st, b := f.call(t, http.MethodDelete, "/api/v1/admin/queue?target="+target, "", true)
	if st != http.StatusOK {
		t.Fatalf("部分完成应 200（逐条结果），got %d %v", st, b)
	}
	if b["attempted"].(float64) != 3 || b["cleared"].(float64) != 2 || b["failed"].(float64) != 1 || b["skipped"].(float64) != 0 {
		t.Fatalf("计数应 attempted=3 cleared=2 failed=1 skipped=0：%v", b)
	}
	if b["truncated"] != false {
		t.Fatalf("3 条不应截断：%v", b)
	}
	results, _ := b["results"].([]any)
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
	cmdIDs, _ := b["commandIds"].([]any)
	if len(cmdIDs) != 2 || cmdIDs[0] != ids[0] || cmdIDs[1] != ids[2] {
		t.Fatalf("commandIds 应恰为成功取消清单（FIFO）：%v", cmdIDs)
	}

	// 原子性落库断言：成功条 ⟹ cancelled + 恰 1 条 101018；失败条 ⟹ 仍 queued、
	// 0 回执、0 条 E04 事件（不存在「已取消无回执」中间态）。
	for _, id := range []string{ids[0], ids[2]} {
		if got := queueItemState(t, f, id); got != "cancelled" {
			t.Fatalf("%s 应 cancelled，got %s", id, got)
		}
		rc := outboxReceipts(t, f, id)
		if len(rc) != 1 || !strings.Contains(rc[0], "101018") {
			t.Fatalf("%s 应恰 1 条 101018 回执：%v", id, rc)
		}
	}
	if got := queueItemState(t, f, ids[1]); got != "queued" {
		t.Fatalf("失败条目应保持 queued（整条回滚），got %s", got)
	}
	if rc := outboxReceipts(t, f, ids[1]); len(rc) != 0 {
		t.Fatalf("失败条目不应有回执：%v", rc)
	}
	evRows, err := f.db.QueryDump(ctx,
		`SELECT edge_id FROM command_events WHERE command_id = ?`, ids[1])
	if err != nil || len(evRows) != 1 || evRows[0][0] != "E01" {
		t.Fatalf("失败条目应只有 E01（无 E04）：%v err=%v", evRows, err)
	}

	// 聚合审计机读化：admin_queue_cleared detail JSON 可解析且含失败清单。
	auditRows, err := f.db.QueryDump(ctx,
		`SELECT detail FROM audit_log WHERE kind='admin_queue_cleared' AND subject=?`, target)
	if err != nil || len(auditRows) != 1 {
		t.Fatalf("应恰 1 条聚合审计：%v err=%v", auditRows, err)
	}
	var detail struct {
		Attempted int      `json:"attempted"`
		Cancelled []string `json:"cancelled"`
		Failed    []struct {
			CommandID string `json:"commandId"`
			Error     string `json:"error"`
		} `json:"failed"`
	}
	if err := json.Unmarshal([]byte(auditRows[0][0]), &detail); err != nil {
		t.Fatalf("审计 detail 应为机读 JSON：%v ← %s", err, auditRows[0][0])
	}
	if detail.Attempted != 3 || len(detail.Cancelled) != 2 || len(detail.Failed) != 1 ||
		detail.Failed[0].CommandID != ids[1] || !strings.Contains(detail.Failed[0].Error, "synthetic storage failure") {
		t.Fatalf("审计 detail 内容错误：%+v", detail)
	}

	// 对账读回：跨刷新恢复证据源。
	st, b = f.call(t, http.MethodGet, "/api/v1/admin/queue/clears?target="+target, "", true)
	if st != http.StatusOK {
		t.Fatalf("clears status=%d %v", st, b)
	}
	clears, _ := b["clears"].([]any)
	if len(clears) != 1 {
		t.Fatalf("clears 应 1 条：%v", clears)
	}
	c0 := clears[0].(map[string]any)
	if c0["clearedCount"].(float64) != 2 || c0["failedCount"].(float64) != 1 {
		t.Fatalf("clears 计数错误：%v", c0)
	}
	fi, _ := c0["failedItems"].([]any)
	if len(fi) != 1 || fi[0].(map[string]any)["commandId"] != ids[1] {
		t.Fatalf("clears 失败清单错误：%v", fi)
	}

	// 触发器移除 → 重试清空（可恢复）：失败条目本次取消成功，队列清空。
	if _, err := f.db.Exec(ctx, `DROP TRIGGER p3_synth_fail`); err != nil {
		t.Fatal(err)
	}
	st, b = f.call(t, http.MethodDelete, "/api/v1/admin/queue?target="+target, "", true)
	if st != http.StatusOK || b["cleared"].(float64) != 1 || b["failed"].(float64) != 0 {
		t.Fatalf("重试应清余 1 条（可恢复）：got %d %v", st, b)
	}
	if got := queueItemState(t, f, ids[1]); got != "cancelled" {
		t.Fatalf("重试后应 cancelled，got %s", got)
	}
	if rc := outboxReceipts(t, f, ids[1]); len(rc) != 1 {
		t.Fatalf("重试后应恰 1 条 101018：%v", rc)
	}
	st, b = f.call(t, http.MethodGet, "/api/v1/admin/queue?target="+target, "", true)
	if b["count"].(float64) != 0 {
		t.Fatalf("队列应空：%v", b)
	}
}

// TestQueueRemoveAtomicityRollback 单条移除：回执写失败 → 整体回滚（500 但状态
// 未生效——不再有「已取消无回执」半提交）；恢复后移除成功并落单条操作审计。
func TestQueueRemoveAtomicityRollback(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	const target = "dev-p3-rm-00001"
	ids := seedQueued(t, f, target, 1)

	if _, err := f.db.Exec(ctx,
		`CREATE TRIGGER p3_synth_fail_all BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT,'synthetic storage failure'); END`); err != nil {
		t.Fatal(err)
	}
	st, b := f.call(t, http.MethodDelete, "/api/v1/admin/queue/"+ids[0], "", true)
	if st != http.StatusInternalServerError {
		t.Fatalf("回执写失败应 500，got %d %v", st, b)
	}
	if got := queueItemState(t, f, ids[0]); got != "queued" {
		t.Fatalf("失败必须整体回滚保持 queued（旧实现会半提交 cancelled），got %s", got)
	}
	if rc := outboxReceipts(t, f, ids[0]); len(rc) != 0 {
		t.Fatalf("不应有回执：%v", rc)
	}

	if _, err := f.db.Exec(ctx, `DROP TRIGGER p3_synth_fail_all`); err != nil {
		t.Fatal(err)
	}
	st, b = f.call(t, http.MethodDelete, "/api/v1/admin/queue/"+ids[0], "", true)
	if st != http.StatusOK || b["status"] != "cancelled" {
		t.Fatalf("恢复后移除应 cancelled，got %d %v", st, b)
	}
	if rc := outboxReceipts(t, f, ids[0]); len(rc) != 1 || !strings.Contains(rc[0], "101018") {
		t.Fatalf("应恰 1 条 101018：%v", rc)
	}
	// 单条操作审计（admin_queue_removed，机读 JSON）。
	rows, err := f.db.QueryDump(ctx,
		`SELECT detail FROM audit_log WHERE kind='admin_queue_removed' AND subject=?`, ids[0])
	if err != nil || len(rows) != 1 {
		t.Fatalf("应落单条移除审计：%v err=%v", rows, err)
	}
	if !strings.Contains(rows[0][0], `"attempted":1`) || !strings.Contains(rows[0][0], ids[0]) {
		t.Fatalf("移除审计 detail 应机读：%s", rows[0][0])
	}
}

// TestQueueCancelClassification 并发迁出分类：cancelQueuedOne 对非 queued 指令
// 归 not_queued（携带现行状态），不判失败——重试清空时跳过而非报错。
func TestQueueCancelClassification(t *testing.T) {
	f := newFixture(t)
	const target = "dev-p3-cls-0001"
	ids := seedQueued(t, f, target, 1)
	// 快照后并发迁出（等价竞态）：直接推进状态机外显状态 dispatched。
	if _, err := f.db.Exec(context.Background(),
		`UPDATE commands SET state='dispatched' WHERE command_id = ?`, ids[0]); err != nil {
		t.Fatal(err)
	}
	out := f.s.cancelQueuedOne(context.Background(), ids[0])
	if out.Status != "not_queued" || out.State != "dispatched" {
		t.Fatalf("非 queued 应分类 not_queued/dispatched：%+v", out)
	}
	// 不存在的指令（防御路径）。
	out = f.s.cancelQueuedOne(context.Background(), "no-such-cmd")
	if out.Status != "not_found" {
		t.Fatalf("不存在应分类 not_found：%+v", out)
	}
	// 清空含 dispatched 条目：快照只含 queued，dispatched 不在尝试范围。
	ids2 := seedQueued(t, f, target, 2)
	st, b := f.call(t, http.MethodDelete, "/api/v1/admin/queue?target="+target, "", true)
	if st != http.StatusOK || b["cleared"].(float64) != 2 || b["attempted"].(float64) != 2 {
		t.Fatalf("应只尝试快照内 2 条 queued：%d %v", st, b)
	}
	if got := queueItemState(t, f, ids[0]); got != "dispatched" {
		t.Fatalf("dispatched 不应被清空触碰：%s", got)
	}
	if got := queueItemState(t, f, ids2[1]); got != "cancelled" {
		t.Fatalf("queued 应取消：%s", got)
	}
}

// TestQueueClearsListSurface 对账读回接口面：鉴权/参数/空记录/legacy 旧格式。
func TestQueueClearsListSurface(t *testing.T) {
	f := newFixture(t)
	const target = "dev-p3-rec-00001"
	// 无鉴权 → 401。
	if st, _ := f.call(t, http.MethodGet, "/api/v1/admin/queue/clears?target="+target, "", false); st != http.StatusUnauthorized {
		t.Fatalf("无鉴权应 401，got %d", st)
	}
	// 缺 target → 400。
	if st, _ := f.call(t, http.MethodGet, "/api/v1/admin/queue/clears", "", true); st != http.StatusBadRequest {
		t.Fatalf("缺 target 应 400，got %d", st)
	}
	// 无记录 → 200 空清单（没有服务端清队证据 ≠ 原请求成功）。
	st, b := f.call(t, http.MethodGet, "/api/v1/admin/queue/clears?target="+target, "", true)
	if st != http.StatusOK || b["count"].(float64) != 0 {
		t.Fatalf("无记录应 200 count=0：%d %v", st, b)
	}
	// 存量人类句子格式（升级前部署库）→ legacy=true 原样，不猜。
	if err := f.db.InsertAudit(context.Background(), nil, "admin_queue_cleared", target,
		"清空待执行队列 2 条（101018 逐条回执）", *f.now); err != nil {
		t.Fatal(err)
	}
	st, b = f.call(t, http.MethodGet, "/api/v1/admin/queue/clears?target="+target, "", true)
	if st != http.StatusOK {
		t.Fatalf("clears status=%d", st)
	}
	clears, _ := b["clears"].([]any)
	if len(clears) != 1 {
		t.Fatalf("legacy 行应返回：%v", clears)
	}
	c0 := clears[0].(map[string]any)
	if c0["legacy"] != true || !strings.Contains(c0["rawDetail"].(string), "清空待执行队列 2 条") {
		t.Fatalf("legacy 行应原样返回：%v", c0)
	}
	// 不同目标互不可见（subject 隔离）。
	st, b = f.call(t, http.MethodGet, "/api/v1/admin/queue/clears?target=dev-other", "", true)
	if st != http.StatusOK || b["count"].(float64) != 0 {
		t.Fatalf("其他目标应无记录：%d %v", st, b)
	}
}
