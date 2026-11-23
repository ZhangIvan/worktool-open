// E15 人工裁决管理面回归（2026-11-23 R15；权威件 state-transitions.csv:16：
// execution_unknown→failed，「仅当持久证据穷尽后；裁决记录入审计；解除同类冻结」）。
//
// 背景：FR-53 冻结（同风险级存在 execution_unknown 即拒新 L1/L2）此前**无合规
// 解冻出口**——派发进死 socket 的指令永无端侧证据，冻结永续（2026-11-23 事故：
// 2 行 102 execution_unknown 冻结整个 A 批本地型，abatch/incident-2026-11-23-freeze.md）。
// 调度器 ManualResolve 自 T3.2 在册，本文件锁其管理面入口的门与副作用。
package admin

import (
	"context"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"testing"

	"cn.worktool.open/server/internal/scheduler"
)

// newUnknownCommand 经管线直提一条 L0 指令并置 execution_unknown（模拟 ACK TTL 到期
// 后的待核行；risk_class 改 L2 以复现「未登记型冻结全部 L2」的事故形态）。
func newUnknownCommand(t *testing.T, f *fixture, target string, risk string) string {
	t.Helper()
	ctx := context.Background()
	res, err := f.s.pipeline.Submit(ctx, scheduler.SubmitRequest{
		Tenant: "default", Actor: "admin-token:seed", Target: target,
		CommandType: 506, Payload: `{"type":506}`,
	})
	if err != nil {
		t.Fatal(err)
	}
	if res.State != "queued" {
		t.Fatalf("种子指令须入队，got %s", res.State)
	}
	if _, err := f.db.Exec(ctx, `UPDATE commands SET state='execution_unknown', risk_class=? WHERE command_id=?`, risk, res.CommandID); err != nil {
		t.Fatal(err)
	}
	return res.CommandID
}

func auditCount(t *testing.T, f *fixture, kind, subject string) int {
	t.Helper()
	rows, err := f.db.QueryDump(context.Background(),
		`SELECT COUNT(*) FROM audit_log WHERE kind=? AND subject=?`, kind, subject)
	if err != nil || len(rows) != 1 {
		t.Fatalf("audit 计数失败: %v %v", rows, err)
	}
	return atoiDefault(rows[0][0])
}

func TestE15ManualResolveContract(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	cid := newUnknownCommand(t, f, "device-e15-0001", "L2")
	path := "/api/v1/admin/commands/" + cid + "/resolve"
	good := `{"resolution":"failed","approver":"ops-a","basis":"事故台账 incident-2026-11-23-freeze.md：派发进死 socket，端侧 journal 零证据"}`

	// ---- 鉴权：无令牌 401；admin 令牌 403 APPROVER_SCOPE_REQUIRED（裁决人≠申请主体）。
	if st, _ := f.callTok(t, http.MethodPost, path, good, ""); st != http.StatusUnauthorized {
		t.Fatalf("无令牌裁决应 401，got %d", st)
	}
	if st, b := f.call(t, http.MethodPost, path, good, true); st != http.StatusForbidden || b["error"] != "APPROVER_SCOPE_REQUIRED" {
		t.Fatalf("admin 令牌裁决应 403 APPROVER_SCOPE_REQUIRED，got %d %v", st, b)
	}

	// ---- 载荷门：succeeded 拒（不得伪造成败）；basis 空拒；未知字段拒。
	for name, body := range map[string]string{
		"succeeded":  `{"resolution":"succeeded","basis":"x"}`,
		"no-basis":   `{"resolution":"failed","basis":"   "}`,
		"long-basis": `{"resolution":"failed","basis":"` + strings.Repeat("b", 513) + `"}`,
		"extra":      `{"resolution":"failed","basis":"x","force":true}`,
	} {
		if st, _ := f.callTok(t, http.MethodPost, path, body, f.approverToken); st != http.StatusBadRequest {
			t.Fatalf("%s 应 400，got %d", name, st)
		}
	}

	// ---- 状态门：不存在 404；非 execution_unknown 409 STATE_NOT_UNKNOWN。
	if st, b := f.callTok(t, http.MethodPost, "/api/v1/admin/commands/absent-e15/resolve", good, f.approverToken); st != http.StatusNotFound || b["error"] != "COMMAND_NOT_FOUND" {
		t.Fatalf("不存在指令应 404 COMMAND_NOT_FOUND，got %d %v", st, b)
	}
	queued, err := f.s.pipeline.Submit(ctx, scheduler.SubmitRequest{Tenant: "default", Actor: "a", Target: "device-e15-0001", CommandType: 506, Payload: `{"type":506}`})
	if err != nil {
		t.Fatal(err)
	}
	if st, b := f.callTok(t, http.MethodPost, "/api/v1/admin/commands/"+queued.CommandID+"/resolve", good, f.approverToken); st != http.StatusConflict || b["error"] != "STATE_NOT_UNKNOWN" {
		t.Fatalf("非 execution_unknown 应 409 STATE_NOT_UNKNOWN，got %d %v", st, b)
	}

	// ---- 冻结期：L2 带已批审批重交必 409（复现事故形态）。
	l2 := scheduler.SubmitRequest{Tenant: "default", Actor: "admin-token:seed", Target: "device-e15-0001", CommandType: 219, Payload: `{"type":219,"targetRoom":"G1"}`}
	ap, aerr := f.s.pipeline.Submit(ctx, l2)
	if aerr == nil || ap.State != "awaiting_approval" || ap.ApprovalID == "" {
		t.Fatalf("L2 首提应 awaiting_approval，got %+v %v", ap, aerr)
	}
	if err := f.s.pipeline.DecideApproval(ctx, ap.ApprovalID, "approver-token:seed", true, "回归"); err != nil {
		t.Fatal(err)
	}
	l2.ApprovalID = ap.ApprovalID
	if _, err := f.s.pipeline.Submit(ctx, l2); !errors.Is(err, scheduler.ErrRiskFrozen) {
		t.Fatalf("冻结期 L2 重交应 ErrRiskFrozen，got %v", err)
	}

	// ---- 决议成功：200 + 落 failed + E15 事件 + 审计；身份=令牌派生（展示后缀拼入）。
	st, b := f.callTok(t, http.MethodPost, path, good, f.approverToken)
	if st != http.StatusOK || b["state"] != "failed" || b["edge"] != "E15" {
		t.Fatalf("E15 决议应 200 failed，got %d %v", st, b)
	}
	adj, _ := b["adjudicator"].(string)
	if !strings.HasPrefix(adj, "approver-token:") || !strings.HasSuffix(adj, " (ops-a)") {
		t.Fatalf("裁决人身份须为令牌派生+展示后缀，got %q", adj)
	}
	if auditCount(t, f, "admin_manual_resolve", cid) != 1 {
		t.Fatalf("E15 须留审计 admin_manual_resolve 1 行")
	}
	st, d := f.call(t, http.MethodGet, "/api/v1/admin/commands/"+cid, "", true)
	if st != http.StatusOK {
		t.Fatalf("详情应 200，got %d", st)
	}
	if c := d["command"].(map[string]any); c["state"] != "failed" || c["terminalState"] != "failed" {
		t.Fatalf("E15 后指令须 failed 终态，got %v", c)
	}
	sawE15 := false
	for _, raw := range d["events"].([]any) {
		if e := raw.(map[string]any); e["edge"] == "E15" && e["toState"] == "failed" {
			sawE15 = true
			if det := e["detail"].(string); !strings.Contains(det, "裁决人=") || !strings.Contains(det, "依据=") {
				t.Fatalf("E15 事件 detail 须含裁决人/依据，got %q", det)
			}
		}
	}
	if !sawE15 {
		t.Fatalf("事件流须含 E15→failed：%v", d["events"])
	}

	// ---- 重复决议 409（终态不可再裁决）。
	if st, b := f.callTok(t, http.MethodPost, path, good, f.approverToken); st != http.StatusConflict || b["error"] != "STATE_NOT_UNKNOWN" {
		t.Fatalf("重复决议应 409 STATE_NOT_UNKNOWN，got %d %v", st, b)
	}

	// ---- 冻结解除：同一已批审批重交 → 入队（审批未因冻结期失败被烧）。
	after, err := f.s.pipeline.Submit(ctx, l2)
	if err != nil || after.State != "queued" {
		t.Fatalf("E15 后 L2 重交应入队（同类冻结解除、审批未烧），got %+v %v", after, err)
	}

	// ---- 证据门：outbox 已有结果行（含「迟到证据已落库、状态机未消费」形态）→ 409
	// EVIDENCE_PRESENT，且该行仍计入同类冻结（不得借 E15 掩盖结果对账缺口）。
	withEvidence := newUnknownCommand(t, f, "device-e15-0002", "L2")
	if err := f.db.EnqueueOutbox(ctx, nil, "query_result", withEvidence, map[string]any{"type": 513}, *f.now); err != nil {
		t.Fatal(err)
	}
	if st, b := f.callTok(t, http.MethodPost, "/api/v1/admin/commands/"+withEvidence+"/resolve", good, f.approverToken); st != http.StatusConflict || b["error"] != "EVIDENCE_PRESENT" {
		t.Fatalf("有持久证据应 409 EVIDENCE_PRESENT，got %d %v", st, b)
	}
	if auditCount(t, f, "admin_manual_resolve", withEvidence) != 0 {
		t.Fatalf("被拒决议不得留审计")
	}
	if pending, err := f.db.PendingUnknownRisk(ctx); err != nil || pending["L2"] != 1 {
		t.Fatalf("被拒行须仍计入 L2 待核（冻结保持），got %v %v", pending, err)
	}
}

// TestE15RegisteredLocalTypesAreL0：R15 A 批五个本地型（102/283/301/302/306）此前
// 未登记 → L2 fail-closed（逐发审批 + 任一行 execution_unknown 冻结全部 L2）；
// 登记后按 FR-53 裁决③「已实现=L0」，管理台可直提、不受冻结门限制。305 刻意
// 不登记（REV-SRV-05「305 同 304 L2 门」，队列操作须审批）。
func TestE15RegisteredLocalTypesAreL0(t *testing.T) {
	for _, typ := range []int{102, 283, 301, 302, 306} {
		if got := scheduler.ClassifyRisk(typ); got != scheduler.RiskL0 {
			t.Fatalf("type=%d 登记后应 L0，got %s", typ, got)
		}
	}
	// 未登记反例保持 fail-closed（裁决②不因本次登记放松）；305=队列操作 L2 门。
	for _, typ := range []int{215, 231, 305, 999} {
		if got := scheduler.ClassifyRisk(typ); got != scheduler.RiskL2 {
			t.Fatalf("未登记 type=%d 应 L2，got %s", typ, got)
		}
	}
	f := newFixture(t)
	newUnknownCommand(t, f, "device-e15-0003", "L2")
	for _, typ := range []int{102, 306} {
		res, err := f.s.pipeline.Submit(context.Background(), scheduler.SubmitRequest{
			Tenant: "default", Actor: "a", Target: "device-e15-0003", CommandType: typ,
			Payload: `{"type":` + strconv.Itoa(typ) + `}`,
		})
		if err != nil || res.State != "queued" {
			t.Fatalf("冻结期已登记本地型 type=%d 应直提入队（L0 不受冻结门限制），got %+v %v", typ, res, err)
		}
	}
}
