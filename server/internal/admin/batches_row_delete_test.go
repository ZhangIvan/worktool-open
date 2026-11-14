// W5-T1（M3-1 批量编辑器）服务端件锁测：
//   - I-2 DELETE /api/v1/admin/batches/{batchId}/rows/{childKey}（删未提交草稿行；
//     owner 审计与 rows_json CAS 同事务；幂等——重复删除按已删除如实 404）；
//   - I-3 行操作 If-Match 草稿版本乐观锁（新端点与 PUT 行同模式：携带且不匹配 →
//     409 REVISION_CONFLICT + 当前草稿快照；不携带 = 现状语义）；
//   - D-DEL-6 七桶聚合计数（inFlight 独立桶、execution_unknown 不并入失败）。
// 红前：端点/头语义现不存在（DELETE 405、draftRevision 未投影）——天然红。
package admin

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"testing"
)

// callHdr 发起携带自定义请求头的管理面请求（If-Match 乐观锁用）。
func callHdr(t *testing.T, f *fixture, method, path, body, header, headerVal string) (int, map[string]any) {
	t.Helper()
	var rd io.Reader
	if body != "" {
		rd = strings.NewReader(body)
	}
	req, err := http.NewRequest(method, f.srv.URL+path, rd)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+f.token)
	if header != "" {
		req.Header.Set(header, headerVal)
	}
	if body != "" {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	out := map[string]any{}
	_ = json.Unmarshal(raw, &out)
	return resp.StatusCode, out
}

// batchDetailGet 读批次聚合读响应。
func batchDetailGet(f *fixture, t *testing.T, batchID string) map[string]any {
	t.Helper()
	st, out := f.call(t, http.MethodGet, "/api/v1/admin/batches/"+batchID, "", true)
	if st != http.StatusOK {
		t.Fatalf("聚合读失败 status=%d body=%v", st, out)
	}
	return out
}

// draftRevOf 取聚合读投影的草稿版本（If-Match 锚）。
func draftRevOf(f *fixture, t *testing.T, batchID string) string {
	t.Helper()
	out := batchDetailGet(f, t, batchID)
	rev, _ := out["draftRevision"].(string)
	if len(rev) != 16 {
		t.Fatalf("draftRevision 须为 16 位十六进制指纹: %v", out["draftRevision"])
	}
	return rev
}

// auditCountOf 统计指定 kind+subject 的审计行数（owner 审计同事务性核验）。
func auditCountOf(f *fixture, t *testing.T, kind, subject string) int {
	t.Helper()
	rows, err := f.db.QueryDump(context.Background(), `SELECT COUNT(*) FROM audit_log WHERE kind=? AND subject=?`, kind, subject)
	if err != nil || len(rows) != 1 {
		t.Fatalf("审计读失败: %v %v", rows, err)
	}
	n := 0
	if _, err := fmt.Sscanf(strings.TrimSpace(rows[0][0]), "%d", &n); err != nil {
		t.Fatalf("审计计数解析失败: %v", rows[0][0])
	}
	return n
}

// TestBatchRowDeleteDraftLifecycle I-2 主线：删未提交草稿行 → 行消失、rowCount
// 收敛、owner 审计落账；重复删除幂等（已删行如实 404，不再产生副作用/审计）。
func TestBatchRowDeleteDraftLifecycle(t *testing.T) {
	f := newFixture(t)
	st, out := batchCreate(f, t, `{"note":"删除生命周期","rows":[
		{"childKey":"d1","target":"dev-del-0001","type":303,"params":{}},
		{"childKey":"d2","target":"dev-del-0002","type":303,"params":{}}]}`)
	if st != http.StatusCreated {
		t.Fatalf("建批失败 status=%d body=%v", st, out)
	}
	batchID, _ := out["batchId"].(string)

	// 未鉴权 → 401（管理面强制鉴权面）。
	st, out = f.call(t, http.MethodDelete, "/api/v1/admin/batches/"+batchID+"/rows/d1", "", false)
	if st != http.StatusUnauthorized {
		t.Fatalf("未鉴权 DELETE 须 401: %d %v", st, out)
	}

	// 删草稿行 d1 → 200；响应投影删后行数与新草稿版本。
	st, out = callHdr(t, f, http.MethodDelete, "/api/v1/admin/batches/"+batchID+"/rows/d1", "", "", "")
	if st != http.StatusOK {
		t.Fatalf("删草稿行须 200: %d %v", st, out)
	}
	if out["childKey"] != "d1" || out["state"] != "deleted" {
		t.Fatalf("删行回执投影: %v", out)
	}
	if rc, _ := out["rowCount"].(float64); rc != 1 {
		t.Fatalf("删后 rowCount 须 1: %v", out["rowCount"])
	}

	// 聚合读：仅剩 d2、未提交桶=1；rowCount 同步。
	detail := batchDetailGet(f, t, batchID)
	if rc, _ := detail["rowCount"].(float64); rc != 1 {
		t.Fatalf("聚合读 rowCount 须 1: %v", detail["rowCount"])
	}
	rowKeys := map[string]bool{}
	for _, raw := range detail["rows"].([]any) {
		rowKeys[raw.(map[string]any)["childKey"].(string)] = true
	}
	if rowKeys["d1"] || !rowKeys["d2"] {
		t.Fatalf("删除后行清单须只剩 d2: %v", rowKeys)
	}
	summary := detail["summary"].(map[string]any)
	if summary["unsubmitted"] != float64(1) {
		t.Fatalf("未提交桶须 1: %v", summary)
	}

	// owner 审计（同事务）：admin_batch_row_deleted 恰 1 行。
	if n := auditCountOf(f, t, "admin_batch_row_deleted", batchID); n != 1 {
		t.Fatalf("删除审计须恰 1 行（owner 审计同事务）: %d", n)
	}

	// 幂等重放：再次删除 d1 → 404 ROW_NOT_FOUND（行已不在草稿中，无新副作用）。
	st, out = callHdr(t, f, http.MethodDelete, "/api/v1/admin/batches/"+batchID+"/rows/d1", "", "", "")
	if st != http.StatusNotFound || out["error"] != "ROW_NOT_FOUND" {
		t.Fatalf("重复删除须 404 ROW_NOT_FOUND: %d %v", st, out)
	}
	if n := auditCountOf(f, t, "admin_batch_row_deleted", batchID); n != 1 {
		t.Fatalf("重复删除不得再落审计: %d", n)
	}

	// 只读面鉴权口径：readonly 令牌写操作 403 READONLY_SCOPE（L5a 门复用面）。
	roSt, roIssue := f.call(t, http.MethodPost, "/api/v1/admin/robots/ro-del-test/openapi-tokens", `{"tenant":"default","scope":"readonly"}`, true)
	if roSt != http.StatusCreated {
		t.Fatalf("readonly 令牌签发失败: %d %v", roSt, roIssue)
	}
	roTok, _ := roIssue["token"].(string)
	st, out = f.callTok(t, http.MethodDelete, "/api/v1/admin/batches/"+batchID+"/rows/d2", "", roTok)
	if st != http.StatusForbidden || out["error"] != "READONLY_SCOPE" {
		t.Fatalf("readonly DELETE 须 403 READONLY_SCOPE: %d %v", st, out)
	}
}

// TestBatchRowDeleteGuards I-2 守卫面：已受理行 409 ROW_IMMUTABLE（对齐 PUT 行
// 口径）、受理门未知行（submitting/submission_unknown）不可删、closed 批不可删、
// 批次/行不存在 404。
func TestBatchRowDeleteGuards(t *testing.T) {
	f := newFixture(t)
	st, out := batchCreate(f, t, `{"rows":[
		{"childKey":"adm","target":"dev-g-0001","type":303,"params":{}},
		{"childKey":"unk","target":"dev-g-0002","type":303,"params":{}},
		{"childKey":"keep","target":"dev-g-0003","type":303,"params":{}}]}`)
	if st != http.StatusCreated {
		t.Fatalf("建批失败: %d %v", st, out)
	}
	batchID, _ := out["batchId"].(string)

	// 批次不存在 → 404 BATCH_NOT_FOUND。
	st, out = callHdr(t, f, http.MethodDelete, "/api/v1/admin/batches/no-such-batch/rows/x", "", "", "")
	if st != http.StatusNotFound || out["error"] != "BATCH_NOT_FOUND" {
		t.Fatalf("批次不存在须 404 BATCH_NOT_FOUND: %d %v", st, out)
	}

	// 已受理行（提交 adm → queued）→ 409 ROW_IMMUTABLE，行保留。
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/batches/"+batchID+"/submit?only=adm", "", true)
	if st != http.StatusOK {
		t.Fatalf("提交失败: %d %v", st, out)
	}
	st, out = callHdr(t, f, http.MethodDelete, "/api/v1/admin/batches/"+batchID+"/rows/adm", "", "", "")
	if st != http.StatusConflict || out["error"] != "ROW_IMMUTABLE" {
		t.Fatalf("已受理行删除须 409 ROW_IMMUTABLE: %d %v", st, out)
	}
	detail := batchDetailGet(f, t, batchID)
	stillThere := false
	for _, raw := range detail["rows"].([]any) {
		if raw.(map[string]any)["childKey"] == "adm" {
			stillThere = true
		}
	}
	if !stillThere {
		t.Fatal("已受理行不得被删除（409 后行须保留）")
	}

	// 受理门未知行（receipt=submission_unknown、无 commands 行——持久化边界复现，
	// 与 W3A claim 对账测试同构造）→ 409 ROW_IMMUTABLE（不可编辑、不可删除）。
	batch, _, err := f.db.GetBatch(context.Background(), batchID)
	if err != nil {
		t.Fatal(err)
	}
	rows, err := parseBatchRows(batch.RowsJSON)
	if err != nil {
		t.Fatal(err)
	}
	for i := range rows {
		if rows[i].ChildKey == "unk" {
			rows[i].Receipt = &batchRowReceipt{State: "submission_unknown", SubmittedMs: 1}
		}
	}
	if err := f.s.updateBatchRows(context.Background(), batchID, batch.RowsJSON, rows, batch.Status); err != nil {
		t.Fatal(err)
	}
	st, out = callHdr(t, f, http.MethodDelete, "/api/v1/admin/batches/"+batchID+"/rows/unk", "", "", "")
	if st != http.StatusConflict || out["error"] != "ROW_IMMUTABLE" {
		t.Fatalf("受理未知行删除须 409 ROW_IMMUTABLE: %d %v", st, out)
	}

	// 不存在的行键 → 404 ROW_NOT_FOUND。
	st, out = callHdr(t, f, http.MethodDelete, "/api/v1/admin/batches/"+batchID+"/rows/nope", "", "", "")
	if st != http.StatusNotFound || out["error"] != "ROW_NOT_FOUND" {
		t.Fatalf("行不存在须 404 ROW_NOT_FOUND: %d %v", st, out)
	}

	// closed 批（全部行终态）→ 409 BATCH_CLOSED（与 PUT 行同口径）。上一批含
	// submission_unknown 行（未知非终态——正确地不收敛 closed），另起一批构造
	// 纯终态批：提交唯一行 → 取消 → closed。
	st, out = batchCreate(f, t, `{"rows":[{"childKey":"only","target":"dev-g-0009","type":303,"params":{}}]}`)
	if st != http.StatusCreated {
		t.Fatalf("建批失败: %d %v", st, out)
	}
	closedID, _ := out["batchId"].(string)
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/batches/"+closedID+"/submit", "", true)
	if st != http.StatusOK {
		t.Fatalf("提交失败: %d %v", st, out)
	}
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/batches/"+closedID+"/cancel", "", true)
	if st != http.StatusOK {
		t.Fatalf("取消失败: %d %v", st, out)
	}
	if detail := batchDetailGet(f, t, closedID); detail["status"] != "closed" {
		t.Fatalf("全部行终态须投影 closed: %v", detail["status"])
	}
	st, out = callHdr(t, f, http.MethodDelete, "/api/v1/admin/batches/"+closedID+"/rows/only", "", "", "")
	if st != http.StatusConflict || out["error"] != "BATCH_CLOSED" {
		t.Fatalf("closed 批删除须 409 BATCH_CLOSED: %d %v", st, out)
	}
}

// TestBatchRowDeleteIfMatchConflict I-3：DELETE 携 If-Match（草稿版本指纹）——
// 过期 → 409 REVISION_CONFLICT + 当前草稿快照、零副作用零审计；匹配 → 删除成功；
// 不携带 = 现状语义直通。
func TestBatchRowDeleteIfMatchConflict(t *testing.T) {
	f := newFixture(t)
	st, out := batchCreate(f, t, `{"rows":[
		{"childKey":"m1","target":"dev-m-0001","type":303,"params":{}},
		{"childKey":"m2","target":"dev-m-0002","type":303,"params":{}}]}`)
	if st != http.StatusCreated {
		t.Fatalf("建批失败: %d %v", st, out)
	}
	batchID, _ := out["batchId"].(string)
	rev1 := draftRevOf(f, t, batchID)

	// 并发草稿变更：PUT m2 改目标 → 草稿版本推进。
	st, out = f.call(t, http.MethodPut, "/api/v1/admin/batches/"+batchID+"/rows/m2",
		`{"target":"dev-m-0009","type":303,"params":{"x":1},"approvalId":"","dryRun":false}`, true)
	if st != http.StatusOK {
		t.Fatalf("PUT 失败: %d %v", st, out)
	}
	rev2 := draftRevOf(f, t, batchID)
	if rev1 == rev2 {
		t.Fatalf("草稿变更后 draftRevision 须推进: %s == %s", rev1, rev2)
	}

	// 过期 If-Match（rev1）删 m1 → 409 REVISION_CONFLICT + 快照（当前版本/行数），
	// 行保留、零审计。
	st, out = callHdr(t, f, http.MethodDelete, "/api/v1/admin/batches/"+batchID+"/rows/m1", "", "If-Match", rev1)
	if st != http.StatusConflict || out["error"] != "REVISION_CONFLICT" {
		t.Fatalf("过期 If-Match 须 409 REVISION_CONFLICT: %d %v", st, out)
	}
	if out["draftRevision"] != rev2 {
		t.Fatalf("409 须带当前草稿版本快照: %v（want %s）", out["draftRevision"], rev2)
	}
	if rc, _ := out["rowCount"].(float64); rc != 2 {
		t.Fatalf("409 快照 rowCount 须 2: %v", out["rowCount"])
	}
	detail := batchDetailGet(f, t, batchID)
	if rc, _ := detail["rowCount"].(float64); rc != 2 {
		t.Fatalf("冲突时行不得被删: %v", detail["rowCount"])
	}
	if n := auditCountOf(f, t, "admin_batch_row_deleted", batchID); n != 0 {
		t.Fatalf("冲突路径不得落删除审计（owner 审计同事务=事务未提交审计不得出现）: %d", n)
	}

	// 匹配 If-Match（rev2）→ 删除成功，草稿版本再推进。
	st, out = callHdr(t, f, http.MethodDelete, "/api/v1/admin/batches/"+batchID+"/rows/m1", "", "If-Match", rev2)
	if st != http.StatusOK {
		t.Fatalf("匹配 If-Match 删除须 200: %d %v", st, out)
	}
	rev3, _ := out["draftRevision"].(string)
	if rev3 == rev2 || len(rev3) != 16 {
		t.Fatalf("删除成功须回新草稿版本: %v", out["draftRevision"])
	}
	if draftRevOf(f, t, batchID) != rev3 {
		t.Fatal("删除后聚合读版本须与回执一致")
	}

	// 不携带 If-Match = 现状语义直通（m2 直接可删）。
	st, out = callHdr(t, f, http.MethodDelete, "/api/v1/admin/batches/"+batchID+"/rows/m2", "", "", "")
	if st != http.StatusOK {
		t.Fatalf("无 If-Match 删除须直通: %d %v", st, out)
	}
}

// TestBatchRowPutIfMatchConflict I-3（PUT 行同模式，additive 头）：过期 If-Match →
// 409 REVISION_CONFLICT + 快照、载荷不变；不携带 = 现状语义。
func TestBatchRowPutIfMatchConflict(t *testing.T) {
	f := newFixture(t)
	st, out := batchCreate(f, t, `{"rows":[
		{"childKey":"p1","target":"dev-p-0001","type":303,"params":{"a":1}}]}`)
	if st != http.StatusCreated {
		t.Fatalf("建批失败: %d %v", st, out)
	}
	batchID, _ := out["batchId"].(string)
	rev1 := draftRevOf(f, t, batchID)

	// 过期 If-Match → 409 + 快照，行载荷不变。
	body := `{"target":"dev-p-0002","type":303,"params":{"a":2},"approvalId":"","dryRun":false}`
	st, out = callHdr(t, f, http.MethodPut, "/api/v1/admin/batches/"+batchID+"/rows/p1", body, "If-Match", "deadbeefdeadbeef")
	if st != http.StatusConflict || out["error"] != "REVISION_CONFLICT" {
		t.Fatalf("过期 If-Match PUT 须 409 REVISION_CONFLICT: %d %v", st, out)
	}
	if out["draftRevision"] != rev1 {
		t.Fatalf("409 须带当前草稿版本: %v", out["draftRevision"])
	}
	detail := batchDetailGet(f, t, batchID)
	row := detail["rows"].([]any)[0].(map[string]any)
	if row["target"] != "dev-p-0001" {
		t.Fatalf("冲突时载荷不得被改写: %v", row["target"])
	}

	// 匹配 If-Match → 200（现状成功语义不变）。
	st, out = callHdr(t, f, http.MethodPut, "/api/v1/admin/batches/"+batchID+"/rows/p1", body, "If-Match", rev1)
	if st != http.StatusOK {
		t.Fatalf("匹配 If-Match PUT 须 200: %d %v", st, out)
	}

	// 不携带 = 现状语义直通。
	st, out = f.call(t, http.MethodPut, "/api/v1/admin/batches/"+batchID+"/rows/p1",
		`{"target":"dev-p-0003","type":303,"params":{"a":3},"approvalId":"","dryRun":false}`, true)
	if st != http.StatusOK {
		t.Fatalf("无 If-Match PUT 须现状语义 200: %d %v", st, out)
	}
}

// TestBatchDraftRevisionStability 草稿版本指纹稳定性：同草稿两次读一致；任何
// 草稿写（PUT/DELETE）后推进——UI If-Match 锚的正确性前提。
func TestBatchDraftRevisionStability(t *testing.T) {
	f := newFixture(t)
	st, out := batchCreate(f, t, `{"rows":[{"childKey":"s1","target":"dev-s-0001","type":303,"params":{}}]}`)
	if st != http.StatusCreated {
		t.Fatalf("建批失败: %d %v", st, out)
	}
	batchID, _ := out["batchId"].(string)
	r1, r2 := draftRevOf(f, t, batchID), draftRevOf(f, t, batchID)
	if r1 != r2 {
		t.Fatalf("只读不推进版本: %s != %s", r1, r2)
	}
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/batches/"+batchID+"/submit", "", true)
	if st != http.StatusOK {
		t.Fatalf("提交失败: %d %v", st, out)
	}
	r3 := draftRevOf(f, t, batchID)
	if r3 == r1 {
		t.Fatalf("提交回执登记须推进草稿版本: %s", r3)
	}
}

// TestBatchSummarySevenBucketsDDEL6 ④：聚合读摘要七桶（D-DEL-6）——成功/失败/
// 未知/排队/待审批/未提交/在途；在途独立于排队；execution_unknown 不并入失败；
// cancelled 计入失败桶（既有口径：失败含拒收/超期/取消）。
func TestBatchSummarySevenBucketsDDEL6(t *testing.T) {
	f := newFixture(t)
	st, out := batchCreate(f, t, `{"rows":[
		{"childKey":"b-succ","target":"dev-7b-0001","type":303,"params":{}},
		{"childKey":"b-fail","target":"dev-7b-0002","type":215,"params":{}},
		{"childKey":"b-can","target":"dev-7b-0003","type":303,"params":{}},
		{"childKey":"b-unk","target":"dev-7b-0004","type":303,"params":{}},
		{"childKey":"b-inf","target":"dev-7b-0005","type":303,"params":{}},
		{"childKey":"b-q","target":"dev-7b-0006","type":303,"params":{}},
		{"childKey":"b-l2","target":"dev-7b-0007","type":219,"params":{"groupName":"g"}},
		{"childKey":"b-un","target":"dev-7b-0008","type":303,"params":{}}]}`)
	if st != http.StatusCreated {
		t.Fatalf("建批失败: %d %v", st, out)
	}
	batchID, _ := out["batchId"].(string)

	st, out = f.call(t, http.MethodPost, "/api/v1/admin/batches/"+batchID+"/submit?only=b-succ,b-fail,b-can,b-unk,b-inf,b-q,b-l2", "", true)
	if st != http.StatusOK {
		t.Fatalf("提交失败: %d %v", st, out)
	}
	// 直接置命令行状态构造七桶全态（与既有摘要测试同 DB 直写法）。
	set := func(child, state, terminal string) {
		t.Helper()
		cmd, ok, err := f.db.CommandByChildKey(context.Background(), batchID, child)
		if err != nil || !ok {
			t.Fatalf("行 %s 未受理: %v %v", child, cmd, err)
		}
		var res sql.Result
		var terr error
		if terminal != "" {
			res, terr = f.db.Exec(context.Background(),
				`UPDATE commands SET state=?, terminal_state=? WHERE command_id=?`, state, terminal, cmd.CommandID)
		} else {
			res, terr = f.db.Exec(context.Background(),
				`UPDATE commands SET state=? WHERE command_id=?`, state, cmd.CommandID)
		}
		if terr != nil {
			t.Fatal(terr)
		}
		if n, _ := res.RowsAffected(); n != 1 {
			t.Fatalf("状态置写未生效: %s", child)
		}
	}
	set("b-succ", "succeeded", "succeeded")
	set("b-can", "cancelled", "cancelled")
	set("b-unk", "execution_unknown", "")
	set("b-inf", "dispatched", "")

	detail := batchDetailGet(f, t, batchID)
	summary := detail["summary"].(map[string]any)
	want := map[string]float64{
		"succeeded": 1,          // b-succ
		"failed": 2,             // b-fail(rejected) + b-can(cancelled)——失败含拒收/超期/取消
		"unknown": 1,            // b-unk(execution_unknown)——未知不并入失败
		"queued": 1,             // b-q
		"awaitingApproval": 1,   // b-l2
		"unsubmitted": 1,        // b-un
		"inFlight": 1,           // b-inf(dispatched)——在途独立桶（D-DEL-6）
	}
	if len(summary) != 7 {
		t.Fatalf("摘要须恰七桶: %v", summary)
	}
	for k, v := range want {
		if summary[k] != v {
			t.Fatalf("桶 %s = %v（want %v）全量: %v", k, summary[k], v, summary)
		}
	}
	if summary["unknown"] == summary["failed"] && want["unknown"] != want["failed"] {
		t.Fatal("未知并入失败（口径回归）")
	}
}
