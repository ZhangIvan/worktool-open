package admin

import (
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"cn.worktool.open/server/internal/api"
	"cn.worktool.open/server/internal/scheduler"
)

// 管理台直提型 6 条（102/301/302/305/306/307，2026-11-28 补目录）的三面锁定：
//  1. 目录条目契约：风险级/必填/分组/示例字段逐型对照设备执行器实际读取路径
//     （feature:executor IntentNormalizer）——example 键集 ⊆ 执行器读取字段 ∪ type，
//     多一键即幻影字段（2026-11-05 契约冻结车道「字段幻影/缺漏」同型缺陷）；
//  2. 风险级 = protocol/risk-levels.json 口径：102/301/302/306/307 在 L0 表；305
//     不在任何级（= 未登记 fail-closed L2，REV-SRV-05「305 同 304 L2 门」）；
//  3. 提交面（handleCommandSubmit）：L0 五型最小合法载荷 → 201 queued（详情/台账
//     读回类型、状态、风险级、载荷）；305 → 202 awaiting_approval + 审批行（不产生
//     指令），独立 approver 决议后携 approvalId 重交 → 201 queued（riskClass=L2）；
//     非法载荷（type 不一致 / 305 缺或空白 originalContent / 伪造 approvalId）被拒。

// consoleOnlySpec 为一型的目录契约期望。allowKeys = example 允许出现的键
// （= 执行器实际读取字段 ∪ type）；required = 端侧必填口径（nil=无必填）。
type consoleOnlySpec struct {
	risk      string
	required  []string
	group     string
	allowKeys []string
}

var consoleOnlyExpected = map[int]consoleOnlySpec{
	// ConsoleToastExecutor：errorCode(Int?)/errorReason(String?)——Beans.kt intOrNull/stringOrNull。
	102: {"L0", nil, "运维", []string{"type", "errorCode", "errorReason"}},
	// RobotLogExecutorBase：log(String? 可选，缺省=尾部快照)——normalizeRobotLog。
	301: {"L0", nil, "运维", []string{"type", "log"}},
	302: {"L0", nil, "运维", []string{"type", "log"}},
	// RobotQueueRemoveExecutor：originalContent 必填（normalizeQueueRemove 缺省即 invalid）；
	// messageIds 为端侧兼容别名，提交面要求 canonical（不入示例，同 203 titleList 口径）。
	305: {"L2", []string{"originalContent"}, "队列", []string{"type", "originalContent"}},
	// RobotQueueGetExecutor：showMessageHistory（**字符串** "true"，JSON 布尔被忽略）。
	306: {"L0", nil, "队列", []string{"type", "showMessageHistory"}},
	// RobotConfigUpdatedExecutor：载荷忽略。
	307: {"L0", nil, "设备配置", []string{"type"}},
}

func consoleOnlyEntry(t *testing.T, typ int) adminCommandEntry {
	t.Helper()
	for _, c := range adminCommandCatalog {
		if c.Type == typ {
			return c
		}
	}
	t.Fatalf("目录缺管理台直提型 %d", typ)
	return adminCommandEntry{}
}

// TestCatalogConsoleOnlyEntries：六型条目字段齐全且与执行器读取字段一致。
func TestCatalogConsoleOnlyEntries(t *testing.T) {
	if len(consoleOnlyExpected) != len(consoleOnlyCatalogTypes) {
		t.Fatalf("期望表 %d 型 ≠ consoleOnlyCatalogTypes %d 型（两处同步维护）", len(consoleOnlyExpected), len(consoleOnlyCatalogTypes))
	}
	for typ, spec := range consoleOnlyExpected {
		if !consoleOnlyCatalogTypes[typ] {
			t.Fatalf("type=%d 在期望表却不在 consoleOnlyCatalogTypes", typ)
		}
		c := consoleOnlyEntry(t, typ)
		if c.Name == "" {
			t.Fatalf("type=%d 缺中文名", typ)
		}
		if c.Risk != spec.risk {
			t.Fatalf("type=%d risk=%s ≠ 期望 %s", typ, c.Risk, spec.risk)
		}
		if got := scheduler.ClassifyRisk(typ); got != spec.risk {
			t.Fatalf("type=%d 目录 risk=%s ≠ ClassifyRisk=%s（目录漂移=管理台展示与提交管线分级不一致）", typ, spec.risk, got)
		}
		if got := strings.Join(c.Required, ","); got != strings.Join(spec.required, ",") {
			t.Fatalf("type=%d required=[%s] ≠ 执行器必填口径 [%s]", typ, got, strings.Join(spec.required, ","))
		}
		if c.Group != spec.group {
			t.Fatalf("type=%d group=%q ≠ %q", typ, c.Group, spec.group)
		}
		if c.Status != StatusImplemented {
			t.Fatalf("type=%d status=%s ≠ implemented（verified 集={501,502,513}；305 真机无回执、307 仅链级验收）", typ, c.Status)
		}
		if api.OpenAPIIntent(typ) != "" {
			t.Fatalf("type=%d 不得进入 REST 兼容面注册表（排除集 REV-SRV-03/05 维持不收）", typ)
		}
		// example：合法 JSON 对象、type 一致、键集 ⊆ 执行器读取字段 ∪ type、必填路径有值。
		var ex map[string]json.RawMessage
		if err := json.Unmarshal([]byte(c.Example), &ex); err != nil {
			t.Fatalf("type=%d example 非法 JSON: %v", typ, err)
		}
		if tf := ex["type"]; string(tf) != strconv.Itoa(typ) {
			t.Fatalf("type=%d example 的 type 字段 ≠ 编号: %s", typ, c.Example)
		}
		allowed := map[string]bool{}
		for _, k := range spec.allowKeys {
			allowed[k] = true
		}
		for k := range ex {
			if !allowed[k] {
				t.Fatalf("type=%d example 含执行器不读取的幻影字段 %q（读取字段=%v）: %s", typ, k, spec.allowKeys, c.Example)
			}
		}
		for _, p := range c.Required {
			if _, ok := rawAtPath(ex, p); !ok {
				t.Fatalf("type=%d 必填 %q 在 example 中无值", typ, p)
			}
		}
		// 逐型形态断言（端侧解析口径）。
		switch typ {
		case 102:
			if k := jsonKindAtPath(ex, "errorCode"); k != "number" {
				t.Fatalf("102 errorCode 须为 JSON 数字（Beans.kt intOrNull），got %q", k)
			}
			if k := jsonKindAtPath(ex, "errorReason"); k != "string" {
				t.Fatalf("102 errorReason 须为字符串（stringOrNull），got %q", k)
			}
		case 305:
			var s string
			if err := json.Unmarshal(ex["originalContent"], &s); err != nil || strings.TrimSpace(s) == "" {
				t.Fatalf("305 originalContent 须为非空字符串（messageId，逗号分隔）: %s", c.Example)
			}
		case 306:
			// 关键坑：IntentNormalizer 以 extraString 读取后 lowercase()=="true"——JSON 布尔不是
			// 字符串原语，会被静默当成 false。示例必须是字符串形态。
			if k := jsonKindAtPath(ex, "showMessageHistory"); k != "string" {
				t.Fatalf("306 showMessageHistory 须为字符串 \"true\"（布尔会被端侧忽略），got %q", k)
			}
			var s string
			_ = json.Unmarshal(ex["showMessageHistory"], &s)
			if s != "true" {
				t.Fatalf("306 showMessageHistory 示例值须为 \"true\"，got %q", s)
			}
		}
	}
	// ?withSchema=1：六型均附 schema.required（管理台发送页据此生成类型化输入项）。
	f := newFixture(t)
	code, out := f.call(t, http.MethodGet, "/api/v1/admin/catalog?withSchema=1", "", true)
	if code != http.StatusOK {
		t.Fatalf("catalog?withSchema=1 应 200，got %d", code)
	}
	cmds, _ := out["commands"].([]any)
	seen := map[int]map[string]any{}
	for _, raw := range cmds {
		item, _ := raw.(map[string]any)
		typ, _ := item["type"].(float64)
		seen[int(typ)] = item
	}
	for typ, spec := range consoleOnlyExpected {
		item, ok := seen[typ]
		if !ok {
			t.Fatalf("catalog 响应缺 type=%d", typ)
		}
		schema, _ := item["schema"].(map[string]any)
		types, _ := schema["required"].(map[string]any)
		if len(types) != len(spec.required) {
			t.Fatalf("type=%d schema.required=%v 覆盖 ≠ required %v", typ, types, spec.required)
		}
		for _, p := range spec.required {
			if k, _ := types[p].(string); k == "" {
				t.Fatalf("type=%d schema.required[%q] 缺类型", typ, p)
			}
		}
		if item["runtimeAvailable"] == false {
			t.Fatalf("type=%d 不应被 runtimeAvailable 挡住（仅 508/514/239 有运行时门）", typ)
		}
	}
}

// TestCatalogConsoleOnlyRiskFixture：风险级以 protocol/risk-levels.json 为唯一事实源。
func TestCatalogConsoleOnlyRiskFixture(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join("..", "..", "..", "protocol", "risk-levels.json"))
	if err != nil {
		t.Fatalf("read fixture: %v", err)
	}
	var rawLevels map[string]json.RawMessage
	if err := json.Unmarshal(raw, &rawLevels); err != nil {
		t.Fatalf("parse fixture: %v", err)
	}
	levels := map[string][]int{}
	for level, r := range rawLevels {
		if level == "_comment" {
			continue
		}
		var xs []int
		if err := json.Unmarshal(r, &xs); err != nil {
			t.Fatalf("parse %s: %v", level, err)
		}
		levels[level] = xs
	}
	in := func(level string, typ int) bool {
		for _, x := range levels[level] {
			if x == typ {
				return true
			}
		}
		return false
	}
	for _, typ := range []int{102, 301, 302, 306, 307} {
		if !in("L0", typ) || in("L1", typ) || in("L2", typ) {
			t.Fatalf("type=%d 应恰在夹具 L0（got L0=%v L1=%v L2=%v）", typ, in("L0", typ), in("L1", typ), in("L2", typ))
		}
	}
	// 305：刻意不在夹具任何级 → 服务端判「未登记」L2 fail-closed；端侧执行器自报 L2 同级。
	if in("L0", 305) || in("L1", 305) || in("L2", 305) {
		t.Fatalf("305 不得出现在 risk-levels.json（登记即拆 L2 门，REV-SRV-05）")
	}
	if got := scheduler.ClassifyRisk(305); got != scheduler.RiskL2 {
		t.Fatalf("ClassifyRisk(305)=%s，须 L2 fail-closed", got)
	}
}

// TestCommandSubmitConsoleOnlyL0：五个 L0 直提型经 handleCommandSubmit 以最小合法载荷
// 提交 → 201 queued；按管理台发送页同一形态（params=目录 example 原对象）提交，
// 再从服务端详情与台账（?type= 过滤）读回：类型、状态、风险级、载荷逐键一致。
func TestCommandSubmitConsoleOnlyL0(t *testing.T) {
	f := newFixture(t)
	const target = "dev-console-0001"
	for _, typ := range []int{102, 301, 302, 306, 307} {
		c := consoleOnlyEntry(t, typ)
		body, _ := json.Marshal(map[string]any{"target": target, "type": typ, "params": json.RawMessage(c.Example), "dryRun": false})
		st, b := f.call(t, http.MethodPost, "/api/v1/admin/commands", string(body), true)
		if st != http.StatusCreated || b["state"] != "queued" {
			t.Fatalf("type=%d 最小合法载荷应 201 queued，got %d %v", typ, st, b)
		}
		id, _ := b["commandId"].(string)
		if id == "" || b["dryRun"] != false {
			t.Fatalf("type=%d 响应缺 commandId 或 dryRun 异常: %v", typ, b)
		}
		// 详情读回。
		st, d := f.call(t, http.MethodGet, "/api/v1/admin/commands/"+id, "", true)
		if st != http.StatusOK {
			t.Fatalf("type=%d 详情应 200，got %d", typ, st)
		}
		cmd, _ := d["command"].(map[string]any)
		if cmd["type"] != float64(typ) || cmd["state"] != "queued" || cmd["riskClass"] != "L0" || cmd["dryRun"] != false {
			t.Fatalf("type=%d 详情读回不符: %v", typ, cmd)
		}
		var want map[string]any
		_ = json.Unmarshal([]byte(c.Example), &want)
		var got map[string]any
		if err := json.Unmarshal([]byte(cmd["payload"].(string)), &got); err != nil {
			t.Fatalf("type=%d 落库载荷非法 JSON: %v", typ, err)
		}
		wb, _ := json.Marshal(want)
		gb, _ := json.Marshal(got)
		if string(wb) != string(gb) {
			t.Fatalf("type=%d 落库载荷 ≠ 提交载荷:\nwant=%s\ngot =%s", typ, wb, gb)
		}
		// 台账读回（发送页提交后 onDone 刷新的就是这条列表）。
		st, l := f.call(t, http.MethodGet, "/api/v1/admin/commands?type="+strconv.Itoa(typ)+"&target="+target+"&limit=50", "", true)
		if st != http.StatusOK {
			t.Fatalf("type=%d 台账应 200，got %d", typ, st)
		}
		items, _ := l["commands"].([]any)
		found := false
		for _, raw := range items {
			m, _ := raw.(map[string]any)
			if m["commandId"] == id && m["type"] == float64(typ) && m["state"] == "queued" && m["riskClass"] == "L0" {
				found = true
			}
		}
		if !found {
			t.Fatalf("type=%d 台账 ?type= 过滤未读回该指令: %v", typ, l)
		}
	}
}

// TestCommandSubmitConsoleOnly305ApprovalGate：305 为 L2（未登记 fail-closed，刻意）——
// 无审批提交 → 202 awaiting_approval + 审批行（reason 标「未登记」、riskClass=L2），
// **不产生指令**；独立 approver 决议后携 approvalId 重交 → 201 queued（riskClass=L2）。
// 审批行决议前台账 ?type=305 为空。
func TestCommandSubmitConsoleOnly305ApprovalGate(t *testing.T) {
	f := newFixture(t)
	const target = "dev-console-305"
	params := `{"type":305,"originalContent":"cmd-a,cmd-b"}`
	st, b := f.call(t, http.MethodPost, "/api/v1/admin/commands",
		`{"target":"`+target+`","type":305,"params":`+params+`,"dryRun":false}`, true)
	if st != http.StatusAccepted || b["state"] != "awaiting_approval" {
		t.Fatalf("305 无审批应 202 awaiting_approval，got %d %v", st, b)
	}
	aid, _ := b["approvalId"].(string)
	if aid == "" {
		t.Fatalf("305 应携带 approvalId: %v", b)
	}
	st, ap := f.call(t, http.MethodGet, "/api/v1/admin/approvals?status=pending", "", true)
	if st != http.StatusOK {
		t.Fatalf("审批列表应 200，got %d", st)
	}
	items, _ := ap["approvals"].([]any)
	var row map[string]any
	for _, raw := range items {
		m, _ := raw.(map[string]any)
		if m["approvalId"] == aid {
			row = m
		}
	}
	if row == nil || row["type"] != float64(305) || row["riskClass"] != "L2" || row["status"] != "pending" {
		t.Fatalf("305 审批行缺失或字段不符: %v", row)
	}
	if reason, _ := row["reason"].(string); !strings.Contains(reason, "未登记") {
		t.Fatalf("305 审批 reason 应标「未登记」（fail-closed 口径），got %q", reason)
	}
	st, l := f.call(t, http.MethodGet, "/api/v1/admin/commands?type=305&limit=50", "", true)
	if st != http.StatusOK || l["total"] != float64(0) {
		t.Fatalf("305 未审批前不得产生指令: %v", l)
	}
	// 伪造 approvalId → 409 APPROVAL_MISMATCH。
	st, b = f.call(t, http.MethodPost, "/api/v1/admin/commands",
		`{"target":"`+target+`","type":305,"params":`+params+`,"dryRun":false,"approvalId":"no-such-approval"}`, true)
	if st != http.StatusConflict || b["error"] != "APPROVAL_MISMATCH" {
		t.Fatalf("305 伪造 approvalId 应 409 APPROVAL_MISMATCH，got %d %v", st, b)
	}
	// 独立 approver 决议（approver 令牌）→ 携 approvalId 重交 → 201 queued。
	if st, _ := f.callTok(t, http.MethodPost, "/api/v1/admin/approvals/"+aid+"/decision",
		`{"approver":"member-b","decision":"approve","reason":"E2E 队列移除演练"}`, f.approverToken); st != http.StatusOK {
		t.Fatalf("305 审批决议应 200，got %d", st)
	}
	st, b = f.call(t, http.MethodPost, "/api/v1/admin/commands",
		`{"target":"`+target+`","type":305,"params":`+params+`,"dryRun":false,"approvalId":"`+aid+`"}`, true)
	if st != http.StatusCreated || b["state"] != "queued" {
		t.Fatalf("305 携已批审批应 201 queued，got %d %v", st, b)
	}
	id, _ := b["commandId"].(string)
	st, d := f.call(t, http.MethodGet, "/api/v1/admin/commands/"+id, "", true)
	cmd, _ := d["command"].(map[string]any)
	if st != http.StatusOK || cmd["type"] != float64(305) || cmd["state"] != "queued" || cmd["riskClass"] != "L2" {
		t.Fatalf("305 详情读回不符: %v", cmd)
	}
	if !strings.Contains(cmd["payload"].(string), `"originalContent":"cmd-a,cmd-b"`) {
		t.Fatalf("305 落库载荷缺 originalContent: %v", cmd["payload"])
	}
}

// TestCommandSubmitConsoleOnlyRejectsIllegalPayload：非法载荷被拒——
//   - 六型 payload.type 与请求 type 不一致 → 400（管线静态校验）；
//   - 305 缺 originalContent / 空白 / 非字符串 → 400 INVALID_PAYLOAD（管理台直提型
//     必填 fail-fast，与端侧 normalizeQueueRemove 同口径；此前服务端放行、端侧才 101001）；
//   - 其余五型无必填字段：空参数形态合法（301 为例 → 201），证明 fail-fast 只拦必填缺失
//     而非把直提型整体收紧。
func TestCommandSubmitConsoleOnlyRejectsIllegalPayload(t *testing.T) {
	f := newFixture(t)
	const target = "dev-console-neg"
	for typ := range consoleOnlyExpected {
		st, b := f.call(t, http.MethodPost, "/api/v1/admin/commands",
			`{"target":"`+target+`","type":`+strconv.Itoa(typ)+`,"payload":{"type":999},"dryRun":false}`, true)
		if st != http.StatusBadRequest {
			t.Fatalf("type=%d payload.type 不一致应 400，got %d %v", typ, st, b)
		}
	}
	for _, p := range []string{`{}`, `{"type":305}`, `{"type":305,"originalContent":""}`, `{"type":305,"originalContent":"  "}`, `{"type":305,"originalContent":["a"]}`} {
		st, b := f.call(t, http.MethodPost, "/api/v1/admin/commands",
			`{"target":"`+target+`","type":305,"payload":`+p+`,"dryRun":false}`, true)
		if st != http.StatusBadRequest || b["error"] != "INVALID_PAYLOAD" {
			t.Fatalf("305 非法载荷 %s 应 400 INVALID_PAYLOAD，got %d %v", p, st, b)
		}
		if msg, _ := b["message"].(string); !strings.Contains(msg, "originalContent") {
			t.Fatalf("305 拒绝信息应点名 originalContent，got %q", msg)
		}
	}
	// 305 被拒后不得留下审批行（fail-fast 先于 FR-53 门链）。
	st, ap := f.call(t, http.MethodGet, "/api/v1/admin/approvals?status=pending", "", true)
	if st != http.StatusOK || ap["count"] != float64(0) {
		t.Fatalf("305 非法载荷不应登记审批: %v", ap)
	}
	st, b := f.call(t, http.MethodPost, "/api/v1/admin/commands",
		`{"target":"`+target+`","type":301,"params":{"type":301},"dryRun":false}`, true)
	if st != http.StatusCreated || b["state"] != "queued" {
		t.Fatalf("301 空参数形态应 201 queued（无必填字段不被收紧），got %d %v", st, b)
	}
}
