// T3.7 批量执行合同端到端锁测（docs/17 §1.7 M1+M2）：childKey 幂等重放/变参
// 409、部分受理不回滚、revision 乐观锁 409 带快照、sort_key 插队不改
// created_at、批次摘要未知不并入失败。
package admin

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
)

// batchTestSubmit 经管理面提交单条指令（构造排队行用）。
func batchTestSubmit(f *fixture, t *testing.T, target string, typ int) string {
	t.Helper()
	st, out := f.call(t, http.MethodPost, "/api/v1/admin/commands",
		fmt.Sprintf(`{"target":%q,"type":%d,"params":{}}`, target, typ), true)
	if st != http.StatusCreated && st != http.StatusAccepted {
		t.Fatalf("提交失败 status=%d body=%v", st, out)
	}
	id, _ := out["commandId"].(string)
	if id == "" {
		t.Fatalf("无 commandId: %v", out)
	}
	return id
}

func batchCreate(f *fixture, t *testing.T, body string) (int, map[string]any) {
	t.Helper()
	return f.call(t, http.MethodPost, "/api/v1/admin/batches", body, true)
}

// TestBatchChildKeyIdempotentResubmit M1：断网重试同 childKey 返回原
// commandId（replay=true）；同键变参 → 409 幂等冲突（载荷不可变）。
func TestBatchChildKeyIdempotentResubmit(t *testing.T) {
	f := newFixture(t)
	st, out := batchCreate(f, t, `{"note":"批1","rows":[
		{"childKey":"k1","target":"dev-batch-0001","type":303,"params":{}},
		{"childKey":"k2","target":"dev-batch-0002","type":303,"params":{}}]}`)
	if st != http.StatusCreated {
		t.Fatalf("建批失败 status=%d body=%v", st, out)
	}
	batchID, _ := out["batchId"].(string)
	if batchID == "" {
		t.Fatalf("无 batchId: %v", out)
	}
	// 重复 childKey 建批即 409。
	st, out = batchCreate(f, t, `{"rows":[{"childKey":"dup","target":"a","type":303},{"childKey":"dup","target":"b","type":303}]}`)
	if st != http.StatusConflict || !strings.Contains(fmt.Sprint(out), "CHILD_KEY_DUPLICATE") {
		t.Fatalf("重复 childKey 须 409: %d %v", st, out)
	}

	st, out = f.call(t, http.MethodPost, "/api/v1/admin/batches/"+batchID+"/submit", "", true)
	if st != http.StatusOK {
		t.Fatalf("提交失败 status=%d body=%v", st, out)
	}
	first := map[string]string{}
	for _, raw := range out["results"].([]any) {
		res := raw.(map[string]any)
		first[res["childKey"].(string)], _ = res["commandId"].(string)
	}
	if first["k1"] == "" || first["k2"] == "" || first["k1"] == first["k2"] {
		t.Fatalf("两行须各自受理: %v", first)
	}

	// 同 childKey 重试（整批重提）= 幂等重放，返回原 commandId，不换新键。
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/batches/"+batchID+"/submit", "", true)
	if st != http.StatusOK {
		t.Fatalf("重提失败 status=%d body=%v", st, out)
	}
	for _, raw := range out["results"].([]any) {
		res := raw.(map[string]any)
		k := res["childKey"].(string)
		if res["commandId"] != first[k] || res["replay"] != true {
			t.Fatalf("重试须幂等重放原 commandId: %v（首提 %v）", res, first)
		}
	}

	// 同键变参 → 管线幂等冲突 409 口径（childKey↔payloadDigest 绑定）。
	actor := scopedIdentity("admin-token:", sha256HexForTest(f.token), "")
	_, err := f.s.pipeline.Submit(context.Background(), scheduler.SubmitRequest{
		Tenant: "default", Actor: actor, Operation: "batch.row", Key: batchID + ":k1",
		Target: "dev-batch-0001", CommandType: 303, Payload: `{"type":303,"changed":true}`,
		BatchID: batchID, ChildKey: "k1",
	})
	if err == nil || !strings.Contains(err.Error(), "幂等键冲突") {
		t.Fatalf("同 childKey 变参须幂等冲突，got: %v", err)
	}

	// 受理后行不可改（载荷不可变；改参须删旧增新换 childKey）。
	st, out = f.call(t, http.MethodPut, "/api/v1/admin/batches/"+batchID+"/rows/k1",
		`{"target":"dev-batch-0001","type":303,"params":{"x":1}}`, true)
	if st != http.StatusConflict || !strings.Contains(fmt.Sprint(out), "ROW_IMMUTABLE") {
		t.Fatalf("已受理行编辑须 409 ROW_IMMUTABLE: %d %v", st, out)
	}
}

// TestBatchSubmitPartialAcceptance M2：风控/门拒绝一行不回滚已受理行；批次
// 摘要逐桶计数、未知不并入失败。
func TestBatchSubmitPartialAcceptance(t *testing.T) {
	f := newFixture(t)
	st, out := batchCreate(f, t, `{"rows":[
		{"childKey":"ok1","target":"dev-batch-0001","type":303,"params":{}},
		{"childKey":"bad1","target":"dev-batch-0002","type":215,"params":{}},
		{"childKey":"l2row","target":"dev-batch-0003","type":219,"params":{"groupName":"g"}}]}`)
	if st != http.StatusCreated {
		t.Fatalf("建批失败 status=%d body=%v", st, out)
	}
	batchID, _ := out["batchId"].(string)

	st, out = f.call(t, http.MethodPost, "/api/v1/admin/batches/"+batchID+"/submit", "", true)
	if st != http.StatusOK {
		t.Fatalf("提交失败 status=%d body=%v", st, out)
	}
	if out["partialAcceptance"] != true {
		t.Fatalf("部分受理须如实标记: %v", out)
	}
	byKey := map[string]map[string]any{}
	for _, raw := range out["results"].([]any) {
		res := raw.(map[string]any)
		byKey[res["childKey"].(string)] = res
	}
	if byKey["ok1"]["state"] != "queued" || byKey["ok1"]["commandId"] == "" {
		t.Fatalf("ok1 须受理入队: %v", byKey["ok1"])
	}
	if byKey["bad1"]["state"] != "rejected" {
		t.Fatalf("bad1（不可用类型）须逐行拒绝: %v", byKey["bad1"])
	}
	if byKey["l2row"]["state"] != "awaiting_approval" || byKey["l2row"]["approvalId"] == "" {
		t.Fatalf("l2row 须登记待审批: %v", byKey["l2row"])
	}

	// 已受理行不回滚：ok1 的指令行仍在队列。
	ctx := context.Background()
	if cmds, err := f.db.BatchCommands(ctx, batchID); err != nil || len(cmds) != 1 ||
		cmds[0].ChildKey != "ok1" || cmds[0].State != "queued" {
		t.Fatalf("部分失败不得回滚已受理行: %v %v", cmds, err)
	}

	// 聚合读摘要：queued=1 / failed=1（rejected）/ awaitingApproval=1。
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches/"+batchID, "", true)
	if st != http.StatusOK {
		t.Fatalf("聚合读失败: %d %v", st, out)
	}
	summary := out["summary"].(map[string]any)
	if summary["queued"] != float64(1) || summary["failed"] != float64(1) ||
		summary["awaitingApproval"] != float64(1) || summary["unsubmitted"] != float64(0) {
		t.Fatalf("摘要计数不符: %v", summary)
	}
	okCmd, _, _ := f.db.CommandByChildKey(ctx, batchID, "ok1")
	// 未知不并入失败：把 ok1 推入 execution_unknown 后 unknown=1、failed 仍 1。
	if _, err := f.db.Exec(ctx, `UPDATE commands SET state='execution_unknown' WHERE command_id=?`, okCmd.CommandID); err != nil {
		t.Fatal(err)
	}
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches/"+batchID, "", true)
	if st != http.StatusOK {
		t.Fatal(st)
	}
	summary = out["summary"].(map[string]any)
	if summary["unknown"] != float64(1) || summary["queued"] != float64(0) || summary["failed"] != float64(1) {
		t.Fatalf("未知须独立计数不并入失败: %v", summary)
	}
}

// TestQueueRevisionConflict M2：并发 remove/priority——If-Match 不匹配 → 0 行
// 生效 → 409 REVISION_CONFLICT 带当前行快照；匹配则正常生效。
func TestQueueRevisionConflict(t *testing.T) {
	f := newFixture(t)
	base := time.Date(2026, 11, 3, 12, 0, 0, 0, time.UTC)
	*f.now = base
	cmd1 := batchTestSubmit(f, t, "dev-rev-0001", 303)
	*f.now = base.Add(time.Minute)
	cmd2 := batchTestSubmit(f, t, "dev-rev-0001", 303)

	// 排队行 revision（enqueue 边迁移已 +1）。
	st, out := f.call(t, http.MethodGet, "/api/v1/admin/queue?target=dev-rev-0001", "", true)
	if st != http.StatusOK {
		t.Fatal(st)
	}
	revs := map[string]float64{}
	for _, raw := range out["queue"].([]any) {
		item := raw.(map[string]any)
		revs[item["commandId"].(string)] = item["revision"].(float64)
	}
	if revs[cmd1] != 1 || revs[cmd2] != 1 {
		t.Fatalf("初始 revision 须为 1（enqueue 迁移 +1）: %v", revs)
	}

	// 优先操作携过期 If-Match → 409 带快照。
	req, _ := http.NewRequest(http.MethodPost, f.srv.URL+"/api/v1/admin/queue/"+cmd2+"/priority", strings.NewReader(""))
	req.Header.Set("Authorization", "Bearer "+f.token)
	req.Header.Set("If-Match", "0") // 过期（实际 1）
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var conflict map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&conflict)
	if resp.StatusCode != http.StatusConflict || conflict["error"] != "REVISION_CONFLICT" {
		t.Fatalf("过期 If-Match 须 409 REVISION_CONFLICT: %d %v", resp.StatusCode, conflict)
	}
	if conflict["revision"] != float64(1) || conflict["commandId"] != cmd2 {
		t.Fatalf("409 须带当前行快照: %v", conflict)
	}

	// 匹配的 If-Match 优先成功（revision 推进）。
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/queue/"+cmd2+"/priority", "", true)
	if st != http.StatusOK || out["adjusted"] != true {
		t.Fatalf("插队失败: %d %v", st, out)
	}
	cur, _, _ := f.db.GetCommand(context.Background(), cmd2)
	if cur.Revision != 2 {
		t.Fatalf("插队后 revision 须推进到 2: %d", cur.Revision)
	}

	// remove 携过期 If-Match（1，实际 2）→ 409 快照；cmd2 保持 queued。
	req, _ = http.NewRequest(http.MethodDelete, f.srv.URL+"/api/v1/admin/queue/"+cmd2, nil)
	req.Header.Set("Authorization", "Bearer "+f.token)
	req.Header.Set("If-Match", "1")
	resp2, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp2.Body.Close()
	var conflict2 map[string]any
	_ = json.NewDecoder(resp2.Body).Decode(&conflict2)
	if resp2.StatusCode != http.StatusConflict || conflict2["error"] != "REVISION_CONFLICT" ||
		conflict2["revision"] != float64(2) || conflict2["state"] != "queued" {
		t.Fatalf("remove 过期 If-Match 须 409 带快照: %d %v", resp2.StatusCode, conflict2)
	}
	if cur, _, _ := f.db.GetCommand(context.Background(), cmd2); cur.State != "queued" {
		t.Fatalf("冲突时不得取消: %s", cur.State)
	}
	// 正确 If-Match → 取消成功。
	req2, _ := http.NewRequest(http.MethodDelete, f.srv.URL+"/api/v1/admin/queue/"+cmd2, nil)
	req2.Header.Set("Authorization", "Bearer "+f.token)
	req2.Header.Set("If-Match", "2")
	resp3, err := http.DefaultClient.Do(req2)
	if err != nil {
		t.Fatal(err)
	}
	defer resp3.Body.Close()
	if resp3.StatusCode != http.StatusOK {
		t.Fatalf("匹配 If-Match 取消须成功: %d", resp3.StatusCode)
	}
}

// TestQueueSortKeyPreservesCreatedAt M2：插队改 sort_key、created_at 不可变；
// 派发序按 sort_key 优先。
func TestQueueSortKeyPreservesCreatedAt(t *testing.T) {
	f := newFixture(t)
	base := time.Date(2026, 11, 3, 12, 0, 0, 0, time.UTC)
	*f.now = base
	cmd1 := batchTestSubmit(f, t, "dev-sort-0001", 303)
	*f.now = base.Add(time.Minute)
	cmd2 := batchTestSubmit(f, t, "dev-sort-0001", 303)
	*f.now = base.Add(2 * time.Minute)
	cmd3 := batchTestSubmit(f, t, "dev-sort-0001", 303)

	orig, _, _ := f.db.GetCommand(context.Background(), cmd3)
	st, out := f.call(t, http.MethodPost, "/api/v1/admin/queue/"+cmd3+"/priority", "", true)
	if st != http.StatusOK || out["adjusted"] != true || out["previousPosition"] != float64(3) {
		t.Fatalf("插队失败: %d %v", st, out)
	}
	cur, _, _ := f.db.GetCommand(context.Background(), cmd3)
	if !cur.CreatedAt.Equal(orig.CreatedAt) {
		t.Fatalf("created_at 不可改写（耗时统计恢复真实）: %v != %v", cur.CreatedAt, orig.CreatedAt)
	}
	if cur.SortKey >= 0 {
		t.Fatalf("插队 sort_key 须为负（队首前）: %d", cur.SortKey)
	}

	// 派发序：cmd3 最先，其余按 created_at FIFO。
	queued, err := f.s.pipeline.QueuedForTarget(context.Background(), "dev-sort-0001", 10)
	if err != nil || len(queued) != 3 {
		t.Fatalf("队列行数: %v %v", queued, err)
	}
	if queued[0].CommandID != cmd3 || queued[1].CommandID != cmd1 || queued[2].CommandID != cmd2 {
		order := []string{queued[0].CommandID, queued[1].CommandID, queued[2].CommandID}
		t.Fatalf("派发序须插队优先+其余 FIFO: %v", order)
	}

	// 队列视图带 revision/sortKey 投影；未重排行 sortKey=0。
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/queue?target=dev-sort-0001", "", true)
	if st != http.StatusOK {
		t.Fatal(st)
	}
	sawSortKey := false
	for _, raw := range out["queue"].([]any) {
		item := raw.(map[string]any)
		if item["commandId"] == cmd3 {
			sawSortKey = true
			if item["sortKey"].(float64) >= 0 || item["position"] != float64(1) {
				t.Fatalf("插队行投影: %v", item)
			}
		}
	}
	if !sawSortKey {
		t.Fatal("队列视图缺插队行")
	}
}

// TestBatchesListProjection W3A：批次列表根投影（分页/排序/鉴权；根 status
// 与详情同源；行级状态不在列表重复计算）。
func TestBatchesListProjection(t *testing.T) {
	f := newFixture(t)
	// 未鉴权 → 401。
	st, out := f.call(t, http.MethodGet, "/api/v1/admin/batches", "", false)
	if st != http.StatusUnauthorized {
		t.Fatalf("未鉴权须 401: %d %v", st, out)
	}
	// 空库 → 空列表（不是错误、不是 nil）。
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches", "", true)
	if st != http.StatusOK {
		t.Fatalf("空列表须 200: %d %v", st, out)
	}
	if len(out["batches"].([]any)) != 0 || out["total"].(float64) != 0 || out["hasMore"] != false {
		t.Fatalf("空列表投影: %v", out)
	}
	// 建两批（不同 note/行数）。
	ids := make([]string, 0, 2)
	for _, note := range []string{"list-a", "list-b"} {
		st, out = batchCreate(f, t, `{"note":"`+note+`","rows":[
			{"childKey":"k1","target":"dev-list-0001","type":303,"params":{}}]}`)
		if st != http.StatusCreated {
			t.Fatalf("建批失败: %d %v", st, out)
		}
		id, _ := out["batchId"].(string)
		if id == "" {
			t.Fatal("无 batchId")
		}
		ids = append(ids, id)
	}
	// 列表：total=2、字段齐、created_ms 倒序（后建在前）。
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches", "", true)
	if st != http.StatusOK {
		t.Fatal(st)
	}
	items := out["batches"].([]any)
	if len(items) != 2 || out["total"].(float64) != 2 || out["hasMore"] != false {
		t.Fatalf("列表投影: %v", out)
	}
	first := items[0].(map[string]any)
	if first["batchId"] != ids[1] || first["note"] != "list-b" || first["status"] != "open" ||
		first["rowCount"].(float64) != 1 || first["createdAtMs"].(float64) <= 0 {
		t.Fatalf("列表行字段: %v", first)
	}
	// 分页：limit=1 → 首页 1 条 hasMore；offset=1 → 次页 1 条。
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches?limit=1", "", true)
	if st != http.StatusOK || len(out["batches"].([]any)) != 1 || out["hasMore"] != true {
		t.Fatalf("limit=1 投影: %d %v", st, out)
	}
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches?limit=1&offset=1", "", true)
	if st != http.StatusOK || len(out["batches"].([]any)) != 1 || out["hasMore"] != false ||
		out["batches"].([]any)[0].(map[string]any)["batchId"] != ids[0] {
		t.Fatalf("offset=1 投影: %d %v", st, out)
	}
	// 越界参数拒绝。
	for _, q := range []string{"?limit=0", "?limit=201", "?limit=abc", "?offset=-1", "?offset=x"} {
		st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches"+q, "", true)
		if st != http.StatusBadRequest {
			t.Fatalf("非法参数须 400 %s: %d %v", q, st, out)
		}
	}
	// 提交后列表 status 推进（与详情同源同值）。
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/batches/"+ids[0]+"/submit", "", true)
	if st != http.StatusOK {
		t.Fatalf("提交失败: %d %v", st, out)
	}
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches", "", true)
	if st != http.StatusOK {
		t.Fatal(st)
	}
	statuses := map[string]string{}
	for _, raw := range out["batches"].([]any) {
		item := raw.(map[string]any)
		statuses[item["batchId"].(string)] = item["status"].(string)
	}
	if statuses[ids[0]] != "submitted" || statuses[ids[1]] != "open" {
		t.Fatalf("列表 status 与根行不同步: %v", statuses)
	}
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches/"+ids[0], "", true)
	if st != http.StatusOK || out["status"] != "submitted" {
		t.Fatalf("详情 status 须与列表同源: %d %v", st, out["status"])
	}

	// W6 独审第 3 项（状态同源）：全部行终态后，列表与详情共用同一读侧推导
	//（batchProjectedStatus）同显 closed——根行持久值仍 submitted（不回写），
	// 两处呈现不允许漂移。
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/batches/"+ids[0]+"/cancel", "", true)
	if st != http.StatusOK {
		t.Fatalf("取消失败: %d %v", st, out)
	}
	if cancelled, _ := out["cancelled"].(float64); cancelled < 1 {
		t.Fatalf("须至少取消一行（排队行）: %v", out)
	}
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches", "", true)
	if st != http.StatusOK {
		t.Fatal(st)
	}
	listStatus := ""
	for _, raw := range out["batches"].([]any) {
		item := raw.(map[string]any)
		if item["batchId"] == ids[0] {
			listStatus = item["status"].(string)
		}
	}
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches/"+ids[0], "", true)
	if st != http.StatusOK {
		t.Fatal(st)
	}
	detailStatus, _ := out["status"].(string)
	if listStatus != "closed" || detailStatus != "closed" {
		t.Fatalf("全部行终态后列表/详情须同显 closed（同源推导）: list=%s detail=%s", listStatus, detailStatus)
	}
	root, okRoot, rerr := f.db.GetBatch(context.Background(), ids[0])
	if rerr != nil || !okRoot {
		t.Fatalf("读根行失败: %v %v", rerr, okRoot)
	}
	if root.Status == "closed" {
		t.Fatalf("根行不应被回写 closed（closed 为读侧投影）: %s", root.Status)
	}
}

// TestBatchGetDraftEchoAndSubmitMs W3A：聚合读回显草稿字段（params/payload/
// draftApprovalId）与最近提交尝试时刻（submittedMs）——行编辑整行覆写须有回显，
// 对账面板须有提交时刻证据。
func TestBatchGetDraftEchoAndSubmitMs(t *testing.T) {
	f := newFixture(t)
	st, out := batchCreate(f, t, `{"note":"echo","rows":[
		{"childKey":"k1","target":"dev-echo-0001","type":303,"params":{"text":"hi"},"approvalId":"ap-draft-1"},
		{"childKey":"k2","target":"dev-echo-0002","type":303,"payload":{"type":303,"custom":true}}]}`)
	if st != http.StatusCreated {
		t.Fatalf("建批失败: %d %v", st, out)
	}
	batchID, _ := out["batchId"].(string)
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches/"+batchID, "", true)
	if st != http.StatusOK {
		t.Fatalf("聚合读失败: %d %v", st, out)
	}
	rows := out["rows"].([]any)
	byKey := map[string]map[string]any{}
	for _, raw := range rows {
		item := raw.(map[string]any)
		byKey[item["childKey"].(string)] = item
	}
	if p, ok := byKey["k1"]["params"].(map[string]any); !ok || p["text"] != "hi" {
		t.Fatalf("k1 params 须回显: %v", byKey["k1"])
	}
	if byKey["k1"]["draftApprovalId"] != "ap-draft-1" {
		t.Fatalf("k1 draftApprovalId 须回显: %v", byKey["k1"])
	}
	if p, ok := byKey["k2"]["payload"].(map[string]any); !ok || p["custom"] != true {
		t.Fatalf("k2 payload 须回显: %v", byKey["k2"])
	}
	if _, has := byKey["k1"]["submittedMs"]; has {
		t.Fatalf("未提交行不应有 submittedMs: %v", byKey["k1"])
	}
	// 提交（目标不存在/管线门拒绝或受理皆可能）后须出现 submittedMs 证据。
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/batches/"+batchID+"/submit", "", true)
	if st != http.StatusOK {
		t.Fatalf("提交失败: %d %v", st, out)
	}
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/batches/"+batchID, "", true)
	if st != http.StatusOK {
		t.Fatal(st)
	}
	rows = out["rows"].([]any)
	for _, raw := range rows {
		item := raw.(map[string]any)
		if ms, ok := item["submittedMs"].(float64); !ok || ms <= 0 {
			t.Fatalf("提交后行须回显 submittedMs: %v", item)
		}
	}
}
