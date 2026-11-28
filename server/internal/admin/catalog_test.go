package admin

import (
	"encoding/json"
	"os"
	"strconv"
	"strings"
	"testing"
)

// TestAdminCommandCatalogData（S8 回归，2026-11-04 review）：目录常量是管理台
// 表单与示例的唯一数据源（index.html 直接 JSON.parse(example)、按 required 生成
// 输入项），数据缺陷会静默破坏前端——本测试锁三条纪律：
//  1. example 必须是合法 JSON 且 "type" 与条目编号一致（防 {"type":511",...} 复发）；
//  2. required 只能是真实参数路径（防 ["messageId 或时间段"] 伪必填复发——
//     伪字段会生成一个不可能填对的输入框）；
//  3. 中文名与编号非零（防占位行混入）。
func TestAdminCommandCatalogData(t *testing.T) {
	seen := map[int]bool{}
	for _, c := range adminCommandCatalog {
		if c.Type == 0 || c.Name == "" {
			t.Fatalf("条目缺编号或中文名: %+v", c)
		}
		if seen[c.Type] {
			t.Fatalf("type=%d 重复", c.Type)
		}
		seen[c.Type] = true

		var ex map[string]any
		if err := json.Unmarshal([]byte(c.Example), &ex); err != nil {
			t.Fatalf("type=%d example 非法 JSON（%v）: %s", c.Type, err, c.Example)
		}
		if tf, ok := ex["type"].(float64); !ok || int(tf) != c.Type {
			t.Fatalf("type=%d example 的 type 字段缺失或不一致: %s", c.Type, c.Example)
		}
		for _, req := range c.Required {
			if strings.ContainsAny(req, " ") || strings.Contains(req, "或") {
				t.Fatalf("type=%d required 含伪字段 %q（须为真实参数路径，「二选一」类说明入 example）", c.Type, req)
			}
		}
	}
	if len(adminCommandCatalog) != 53+len(consoleOnlyCatalogTypes) {
		t.Fatalf("目录应为 openapi 注册表 53 条（52 冻结基线+601 追加）+ 管理台直提型 %d 条，实际 %d", len(consoleOnlyCatalogTypes), len(adminCommandCatalog))
	}
}

// TestCatalogExamplesFixtureInSync（2026-11-05 契约冻结车道）：目录中**注册表 53 条**
// example（52 冻结基线+601 M3-4 追加）与跨语言交换夹具 protocol/fixtures/
// admin-command-examples.json 逐字节一致。
// 夹具是 Kotlin 侧 CatalogExampleContractTest（每条 example 经端侧执行器载荷解析
// 路径 IntentNormalizer 断言可消费）的唯一数据源——本测试锁「catalog 即夹具」，
// 防两端各改一份后目录示例再次漂移出端侧可消费面。type 集合相等 + example 字节
// 级相等 + name 一致（夹具仅承载展示名，防目录改名未同步）。
//
// 2026-11-28 起显式例外：管理台直提型（consoleOnlyCatalogTypes，102/301/302/305/306/
// 307）**不入冻结夹具**（protocol/fixtures 冻结目录不动；端侧 App 目录镜像三份字节锁
// 亦不动）——断言面改为「夹具 = 目录 − 直提型集合」：夹具条数恰为 53、夹具 ⊆ 目录且
// 逐字节一致、目录去掉直提型后 ⊆ 夹具；直提型出现在夹具即红（防有人绕过冻结目录把
// 6 型塞进 Kotlin 消费面）。直提型 example 的端侧可消费性改由
// TestCatalogConsoleOnlyEntries 对照 IntentNormalizer 读取字段机检
// （catalog_console_only_test.go）。
func TestCatalogExamplesFixtureInSync(t *testing.T) {
	raw, err := os.ReadFile("../../../protocol/fixtures/admin-command-examples.json")
	if err != nil {
		t.Fatalf("读取跨语言交换夹具失败（admin-command-examples.json 须与 catalog 同步维护）: %v", err)
	}
	var fixture struct {
		Commands []struct {
			Type    int    `json:"type"`
			Name    string `json:"name"`
			Example string `json:"example"`
		} `json:"commands"`
	}
	if err := json.Unmarshal(raw, &fixture); err != nil {
		t.Fatalf("夹具非法 JSON: %v", err)
	}
	if len(fixture.Commands) != len(adminCommandCatalog)-len(consoleOnlyCatalogTypes) {
		t.Fatalf("夹具条数 %d ≠ 目录 %d − 直提型 %d（冻结夹具应恰为注册表 53 条）", len(fixture.Commands), len(adminCommandCatalog), len(consoleOnlyCatalogTypes))
	}
	byType := map[int]adminCommandEntry{}
	for _, c := range adminCommandCatalog {
		byType[c.Type] = c
	}
	seen := map[int]bool{}
	for _, fc := range fixture.Commands {
		if consoleOnlyCatalogTypes[fc.Type] {
			t.Fatalf("夹具 type=%d 为管理台直提型，不得入冻结夹具（Kotlin 消费面与 App 镜像维持 53 条）", fc.Type)
		}
		c, ok := byType[fc.Type]
		if !ok {
			t.Fatalf("夹具 type=%d 不在目录", fc.Type)
		}
		if seen[fc.Type] {
			t.Fatalf("夹具 type=%d 重复", fc.Type)
		}
		seen[fc.Type] = true
		if fc.Example != c.Example {
			t.Fatalf("type=%d 夹具 example 与目录漂移：\n夹具=%s\n目录=%s", fc.Type, fc.Example, c.Example)
		}
		if fc.Name != c.Name {
			t.Fatalf("type=%d 夹具 name=%q ≠ 目录 %q", fc.Type, fc.Name, c.Name)
		}
	}
	for _, c := range adminCommandCatalog {
		if consoleOnlyCatalogTypes[c.Type] {
			continue
		}
		if !seen[c.Type] {
			t.Fatalf("目录 type=%d 未入夹具（Kotlin 侧消费断言缺该条）", c.Type)
		}
	}
}

// TestCatalogExample207RemoveMembersFace（W4 N6，2026-11-14）：207 修改群配置
// example 须携带踢人名单 removeMembers（端侧 IntentNormalizer.normalizeUpdateGroup
// 消费面：groupName + announcement|groupRemark|addMembers|removeMembers 至少一项
// 变更——removeMembers 为 Wave3 R4 补全的自拟字段名，对齐 addMembers 命名族）。
// 服务端 L1 白名单守护面已由 guard.go payloadRecipients 收编 removeMembers
// （guard_test TestL1WhitelistRemoveMembers）；本测试锁目录示例不再缺该字段
// （目录含拉人/踢人语义而示例只有公告 = 文档面漂移，N6）。Required 面核对：
// removeMembers 为可选变更字段（至少一项语义无法入 Required 表达），维持
// {groupName, announcement} 冻结口径不变。
func TestCatalogExample207RemoveMembersFace(t *testing.T) {
	var entry *adminCommandEntry
	for i := range adminCommandCatalog {
		if adminCommandCatalog[i].Type == 207 {
			entry = &adminCommandCatalog[i]
			break
		}
	}
	if entry == nil {
		t.Fatalf("目录缺 207 条目")
	}
	var ex map[string]json.RawMessage
	if err := json.Unmarshal([]byte(entry.Example), &ex); err != nil {
		t.Fatalf("207 example 非法 JSON: %v", err)
	}
	raw, ok := ex["removeMembers"]
	if !ok {
		t.Fatalf("207 example 缺 removeMembers（N6：踢人名单示例面须与 IntentNormalizer 对齐）：%s", entry.Example)
	}
	var members []string
	if err := json.Unmarshal(raw, &members); err != nil || len(members) == 0 {
		t.Fatalf("207 removeMembers 须为非空字符串数组（端侧 stringListExtra 消费形态）：%s", string(raw))
	}
	for _, m := range members {
		if strings.TrimSpace(m) == "" {
			t.Fatalf("207 removeMembers 元素须为非空合成值：%v", members)
		}
	}
	// Required 面核对：维持 {groupName, announcement}（removeMembers 可选不入表）。
	if strings.Join(entry.Required, ",") != "groupName,announcement" {
		t.Fatalf("207 Required 维持冻结口径（groupName, announcement），got %v", entry.Required)
	}
	// 冻结字段不回退：groupName（canonical 目标字段）与 announcement 仍在示例。
	if _, ok := ex["groupName"]; !ok {
		t.Fatalf("207 example 缺 groupName（canonical 目标字段）")
	}
	if _, ok := ex["announcement"]; !ok {
		t.Fatalf("207 example 缺 announcement（Required 代表变更字段）")
	}
}

// TestCatalogAd3AdjudicatedFaces（2026-11-14 WAVE4 AD-3·REC 按建议落账，
// user-adjudicated——落账锚=V2-STATE.wave4.addendum.approvals，建议原文=
// WAVE4-L4-P4PACK-SPEC2.md §四）：锁五项裁决面防漂移——509 Required=nil
// （D1，filePath 端侧可选缺省当前日志）、225 Required=[groupName, memberName]
// （D7，memberName 主名）、239 Required/example=newGroupName 主名（D9）、
// 240 Required=[groupName, fileUrl]（REC-240，URL 必填补齐）、206 行名无
// 「备注」（REC-206，六步无备注步）。反例守卫：各旧口径（[filePath]/
// [groupName, friend.name]/groupName 主名/[groupName]/行名含备注）一旦
// 回退即红——旧断言对新 catalog 必败的镜像面（红绿对证据见
// scratch/2026-11-13-production-delivery-v2/w4-ad3/）。
func TestCatalogAd3AdjudicatedFaces(t *testing.T) {
	entry := func(typ int) adminCommandEntry {
		t.Helper()
		for _, c := range adminCommandCatalog {
			if c.Type == typ {
				return c
			}
		}
		t.Fatalf("目录缺 %d 条目", typ)
		return adminCommandEntry{}
	}
	joined := func(typ int) string {
		c := entry(typ)
		if len(c.Required) == 0 {
			return ""
		}
		return strings.Join(c.Required, ",")
	}

	// D1=509：Required=nil（filePath 可选=条目注记承载，不入表）。
	if got := joined(509); got != "" {
		t.Fatalf("509 Required 应为 nil（D1：filePath 端侧可选），got [%s]", got)
	}
	// D7=225：memberName 主名；example=canonical memberName 形态。
	if got := joined(225); got != "groupName,memberName" {
		t.Fatalf("225 Required 应为 [groupName, memberName]（D7：memberName 主名），got [%s]", got)
	}
	var ex225 map[string]json.RawMessage
	if err := json.Unmarshal([]byte(entry(225).Example), &ex225); err != nil {
		t.Fatalf("225 example 非法 JSON: %v", err)
	}
	if _, ok := ex225["memberName"]; !ok {
		t.Fatalf("225 example 缺 memberName（D7 canonical 主名示例）：%s", entry(225).Example)
	}
	// D9=239：newGroupName 主名；example 同步（groupName=迁移期只读别名）。
	if got := joined(239); got != "newGroupName" {
		t.Fatalf("239 Required 应为 [newGroupName]（D9：canonical 主名统一），got [%s]", got)
	}
	if ex := entry(239).Example; !strings.Contains(ex, `"newGroupName"`) || strings.Contains(ex, `"groupName"`) {
		t.Fatalf("239 example 应为 newGroupName 主名形态（groupName 仅迁移期别名不入示例）：%s", ex)
	}
	// REC-240：URL 必填入表（fileUrl 冻结主名，objectName=迁移期只读别名）。
	if got := joined(240); got != "groupName,fileUrl" {
		t.Fatalf("240 Required 应为 [groupName, fileUrl]（REC-240：URL 必填补齐），got [%s]", got)
	}
	// REC-206：行名无「备注」（备注能力在 207 groupRemark 就位）。
	if name := entry(206).Name; strings.Contains(name, "备注") {
		t.Fatalf("206 行名不得再含「备注」（REC-206：六步无备注步），got %q", name)
	} else if name != "创建群（拉人/公告）" {
		t.Fatalf("206 行名应为「创建群（拉人/公告）」（REC-206），got %q", name)
	}
}

// TestSpecSection42RequiredInSync（2026-11-12 W2-1 协议车道登记补行，P4 C-8 收口
// 配套；同日 W6 独审 F-2 注释对齐；2026-11-13 W4Q6 增 244 扩为九型；2026-11-14 WAVE5-T2a 增 601 扩为十型——M3-4 设备域试点纯追加，九型冻结基线不动）：spec.md
// §4.2 为扩展段十型（236/237/238/239/240/244/512/514/515/601）补行后，
// 登记面与本目录契约面必须保持一致——①十型在 §4.2 表内有行且常量名一致（W-M5/W-M6 九型与上游 APK
// 常量实证一致；601=WorkTool-Open 设备配置扩展段自拟常量）；②§4.2 表下「补行十型必填集」块与目录 Required 逐字一致。断言面
// 与实现严格一致（F-2 修正原注「块内顺序=目录顺序」的过宽声明）：只锁——条目数
// 恰为十且键集=十型；每型条目文本与 strings.Join(Required, ", ") 逐字相等（单行
// 内字段排列由此连带锁定与目录一致）；**不锁块内九条目之间的排列顺序**（当前按
// 编号升序书写，属书写惯例非断言面）。任何一侧改动（目录必填增删/单行字段换序、
// spec 表行删除/改名/必填块值改写）不同步另一侧即红——防「spec 登记」与「提交面
// 契约」漂移复发（十型均不在 prevalidate 表内，fixtures 由
// TestCatalogExamplesFixtureInSync 另行锁定，本测试补 spec 这第三面）。
func TestSpecSection42RequiredInSync(t *testing.T) {
	raw, err := os.ReadFile("../../../protocol/spec.md")
	if err != nil {
		t.Fatalf("读取 protocol/spec.md 失败: %v", err)
	}
	lines := strings.Split(string(raw), "\n")

	// §4.2 表行：type → 常量名（第三列）。
	specConstants := map[int]string{}
	inSection := false
	for _, ln := range lines {
		if strings.HasPrefix(ln, "### 4.2 ") {
			inSection = true
			continue
		}
		if strings.HasPrefix(ln, "### 4.3 ") {
			break
		}
		if !inSection || !strings.HasPrefix(strings.TrimSpace(ln), "|") {
			continue
		}
		fields := strings.Split(ln, "|")
		if len(fields) < 4 {
			continue
		}
		typ, err := strconv.Atoi(strings.TrimSpace(fields[2]))
		if err != nil {
			continue // 表头/分类行（type 非整数）跳过
		}
		specConstants[typ] = strings.TrimSpace(fields[3])
	}

	// §4.2 表下「补行十型必填集」块：type → 必填列表（", " 分隔；「无」=空）。
	// 601（WAVE5-T2a）：M3-4 设备域试点——常量名为我方自拟（上游无 6xx 页面）。
	expectedConstants := map[int]string{
		236: "DELETE_SINGLE_DIRECTIONAL_CONTACT",
		237: "WEWORK_CLEAN_CACHE",
		238: "SEND_BATCH_TEXT_MESSAGE",
		239: "CREATE_CUSTOMER_GROUP_LIVE_QRCODE",
		240: "ADD_GROUP_BOARD_WEBPAGE",
		244: "EXIT_GROUP",
		512: "GET_GROUP_MEMBER_INFO",
		514: "GET_LOG_SNIPPET",
		515: "GET_GROUP_NAME_INFO",
		601: "DEVICE_RUNTIME_WINDOW",
	}
	specRequired := map[int]string{}
	inBlock := false
	for _, ln := range lines {
		if !inBlock {
			if strings.Contains(ln, "补行十型必填集") {
				inBlock = true
			}
			continue
		}
		trimmed := strings.TrimSpace(ln)
		if !strings.HasPrefix(trimmed, "- ") {
			if len(specRequired) > 0 {
				break // 块结束
			}
			continue
		}
		entry := strings.TrimPrefix(trimmed, "- ")
		parts := strings.SplitN(entry, ":", 2)
		if len(parts) != 2 {
			if len(specRequired) > 0 {
				break // 块结束（后续普通列表项不再属于必填集块）
			}
			continue
		}
		typ, err := strconv.Atoi(strings.TrimSpace(parts[0]))
		if err != nil {
			if len(specRequired) > 0 {
				break // 块结束（非「- <编号>: <字段>」形态的列表项）
			}
			continue
		}
		specRequired[typ] = strings.TrimSpace(parts[1])
	}
	if len(specRequired) != len(expectedConstants) {
		t.Fatalf("必填集块应恰含九型，实际 %d 条: %v", len(specRequired), specRequired)
	}

	byType := map[int]adminCommandEntry{}
	for _, c := range adminCommandCatalog {
		byType[c.Type] = c
	}
	for typ, wantConst := range expectedConstants {
		if got, ok := specConstants[typ]; !ok {
			t.Fatalf("spec §4.2 缺 type=%d 表行（W2-1 补行不得回删）", typ)
		} else if got != wantConst {
			t.Fatalf("spec §4.2 type=%d 常量名 %q != 上游常量 %q", typ, got, wantConst)
		}
		c, ok := byType[typ]
		if !ok {
			t.Fatalf("type=%d 不在目录（expectedConstants 与 catalog 漂移）", typ)
		}
		want := strings.Join(c.Required, ", ")
		if len(c.Required) == 0 {
			want = "无"
		}
		if got, ok := specRequired[typ]; !ok {
			t.Fatalf("spec §4.2 必填集块缺 type=%d 条目", typ)
		} else if got != want {
			t.Fatalf("type=%d spec 必填集 %q != 目录 Required %q（两侧须逐字同步）", typ, got, want)
		}
	}
}
