// SR-11 外链资源域名白名单管理面测试（R15-FILE-DOMAIN）：GET/PUT /settings/file-domains
// 的空列表、整体替换（增/删/幂等/清空）、非法域名 400 且零写入、鉴权口径，以及
// 跨面闭环——管理面写表 → 调度器提交带 fileUrl 的指令真的放行/拒收（经 POST /commands
// 同一条统一管线，不绕 guard）。装配复用 admin_test.go 的 fixture（真 SQLite + 管线）。
package admin

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"testing"

	"cn.worktool.open/server/internal/store/sqlite"
)

const fileDomainsPath = "/api/v1/admin/settings/file-domains"

// domainNames 取 GET 响应里的域名序列（按服务端排序）。
func domainNames(t *testing.T, f *fixture) []string {
	t.Helper()
	st, b := f.call(t, http.MethodGet, fileDomainsPath, "", true)
	if st != http.StatusOK {
		t.Fatalf("GET file-domains status=%d body=%v", st, b)
	}
	raw, _ := b["domains"].([]any)
	out := make([]string, 0, len(raw))
	for _, x := range raw {
		m, _ := x.(map[string]any)
		d, _ := m["domain"].(string)
		out = append(out, d)
	}
	return out
}

// fileDomainAudit 审计行（kind=file_domain_allowlist）：subject + 解析后的 detail。
func fileDomainAudit(t *testing.T, f *fixture) []map[string]any {
	t.Helper()
	rows, err := f.db.QueryDump(context.Background(),
		`SELECT detail FROM audit_log WHERE kind='file_domain_allowlist' ORDER BY at`)
	if err != nil {
		t.Fatal(err)
	}
	out := make([]map[string]any, 0, len(rows))
	for _, r := range rows {
		var d map[string]any
		if err := json.Unmarshal([]byte(r[0]), &d); err != nil {
			t.Fatalf("审计 detail 非 JSON: %s", r[0])
		}
		out = append(out, d)
	}
	return out
}

func eqStrings(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

// TestAdminFileDomainsListEmpty：空库 → 200 且 domains 为空数组（非 null）、count=0。
func TestAdminFileDomainsListEmpty(t *testing.T) {
	f := newFixture(t)
	st, b := f.call(t, http.MethodGet, fileDomainsPath, "", true)
	if st != http.StatusOK {
		t.Fatalf("GET status=%d body=%v", st, b)
	}
	raw, ok := b["domains"].([]any)
	if !ok || len(raw) != 0 || b["count"] != float64(0) {
		t.Fatalf("空库应为 domains=[] count=0: %v", b)
	}
	// 真实序列化形状：[] 而非 null（前端表格直接消费该键）。
	st2, raw2 := rawGet(t, f, fileDomainsPath)
	if st2 != http.StatusOK || !strings.Contains(raw2, `"domains":[]`) {
		t.Fatalf("序列化应为 \"domains\":[]: %d %s", st2, raw2)
	}
}

// rawGet 取原始响应正文（钉死 JSON 序列化形状，不经 map 解码）。
func rawGet(t *testing.T, f *fixture, path string) (int, string) {
	t.Helper()
	req, err := http.NewRequest(http.MethodGet, f.srv.URL+path, nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+f.token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(b)
}

// TestAdminFileDomainsPutReplace：增（乱序入、按域名出、addedBy/addedAtMs 来自服务端）
// → 幂等（不写不审计，at_ms 不漂）→ 删一条 → 清空 → 再清空幂等；每步审计一条且 detail 含
// added/removed/actor/by。
func TestAdminFileDomainsPutReplace(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	nowMs := f.now.UTC().UnixMilli()

	// 增：两域名乱序提交，actor 自定义。
	st, b := f.call(t, http.MethodPut, fileDomainsPath,
		`{"domains":["cdn.example.net","api.example.com"],"actor":"ops"}`, true)
	if st != http.StatusOK || b["changed"] != true || !eqStrings(toStrings(b["added"]), []string{"cdn.example.net", "api.example.com"}) || len(toStrings(b["removed"])) != 0 {
		t.Fatalf("PUT 增应 200 changed=true: %d %v", st, b)
	}
	got := domainNames(t, f)
	if !eqStrings(got, []string{"api.example.com", "cdn.example.net"}) {
		t.Fatalf("GET 应按域名排序: %v", got)
	}
	_, gb := f.call(t, http.MethodGet, fileDomainsPath, "", true)
	rows := gb["domains"].([]any)
	for _, x := range rows {
		m := x.(map[string]any)
		if m["addedBy"] != "ops" || m["addedAtMs"] != float64(nowMs) {
			t.Fatalf("addedBy/addedAtMs 应来自请求 actor 与服务端时钟: %v", m)
		}
	}
	audits := fileDomainAudit(t, f)
	if len(audits) != 1 {
		t.Fatalf("变更审计应 1 条: %v", audits)
	}
	a0 := audits[0]
	if len(toStrings(a0["added"])) != 2 || len(toStrings(a0["removed"])) != 0 || a0["actor"] != "ops" || a0["count"] != float64(2) {
		t.Fatalf("审计 detail 形状: %v", a0)
	}
	if by, _ := a0["by"].(string); !strings.HasPrefix(by, "admin-token:") || len(by) < len("admin-token:")+16 {
		t.Fatalf("审计 by 应为管理令牌派生身份: %q", by)
	}
	subject, _ := f.db.QueryDump(ctx, `SELECT subject FROM audit_log WHERE kind='file_domain_allowlist'`)
	if len(subject) != 1 || subject[0][0] != "domains" {
		t.Fatalf("审计 subject 应为 domains: %v", subject)
	}

	// 幂等：同一集合（顺序不同）→ changed=false、无 added/removed、不写不审计（at_ms 不漂）。
	st, b = f.call(t, http.MethodPut, fileDomainsPath, `{"domains":["api.example.com","cdn.example.net"]}`, true)
	if st != http.StatusOK || b["changed"] != false || len(toStrings(b["added"])) != 0 || len(toStrings(b["removed"])) != 0 {
		t.Fatalf("幂等 PUT 应 200 changed=false: %d %v", st, b)
	}
	_, gb = f.call(t, http.MethodGet, fileDomainsPath, "", true)
	for _, x := range gb["domains"].([]any) {
		m := x.(map[string]any)
		if m["addedBy"] != "ops" || m["addedAtMs"] != float64(nowMs) {
			t.Fatalf("幂等 PUT 不得改写既有行（addedBy/at_ms 漂移）: %v", m)
		}
	}
	if n := len(fileDomainAudit(t, f)); n != 1 {
		t.Fatalf("幂等 PUT 不应新增审计: %d", n)
	}

	// 删一条：保留 api，cdn 缺席 → removed=[cdn.example.net]；保留行 addedBy/at_ms 不变。
	st, b = f.call(t, http.MethodPut, fileDomainsPath, `{"domains":["api.example.com"]}`, true)
	if st != http.StatusOK || b["changed"] != true || !eqStrings(toStrings(b["removed"]), []string{"cdn.example.net"}) {
		t.Fatalf("删一条应 200 removed=[cdn.example.net]: %d %v", st, b)
	}
	if got := domainNames(t, f); !eqStrings(got, []string{"api.example.com"}) {
		t.Fatalf("删后 GET 应只剩 api.example.com: %v", got)
	}
	_, gb = f.call(t, http.MethodGet, fileDomainsPath, "", true)
	if m := gb["domains"].([]any)[0].(map[string]any); m["addedBy"] != "ops" || m["addedAtMs"] != float64(nowMs) {
		t.Fatalf("保留行不应被改写: %v", m)
	}

	// 增删同批：{api, new} → {new}（删 api 增 new，一条审计同时含两表）。
	st, b = f.call(t, http.MethodPut, fileDomainsPath, `{"domains":["new.example.org"]}`, true)
	if st != http.StatusOK || !eqStrings(toStrings(b["added"]), []string{"new.example.org"}) || !eqStrings(toStrings(b["removed"]), []string{"api.example.com"}) {
		t.Fatalf("增删同批: %d %v", st, b)
	}
	audits = fileDomainAudit(t, f)
	last := audits[len(audits)-1]
	if len(audits) != 3 || !eqStrings(toStrings(last["added"]), []string{"new.example.org"}) || !eqStrings(toStrings(last["removed"]), []string{"api.example.com"}) {
		t.Fatalf("第三条审计应同时含 added/removed: n=%d %v", len(audits), last)
	}
	// 未给 actor → addedBy=admin（审计 actor 同）。
	_, gb = f.call(t, http.MethodGet, fileDomainsPath, "", true)
	if m := gb["domains"].([]any)[0].(map[string]any); m["addedBy"] != "admin" || last["actor"] != "admin" {
		t.Fatalf("缺省 actor 应为 admin: %v %v", m, last["actor"])
	}

	// 清空：[] → removed=[new.example.org]，GET 回到空。
	st, b = f.call(t, http.MethodPut, fileDomainsPath, `{"domains":[]}`, true)
	if st != http.StatusOK || b["changed"] != true || !eqStrings(toStrings(b["removed"]), []string{"new.example.org"}) {
		t.Fatalf("清空应 200 removed=[new.example.org]: %d %v", st, b)
	}
	if got := domainNames(t, f); len(got) != 0 {
		t.Fatalf("清空后 GET 应为空: %v", got)
	}
	// 再清空：幂等。
	st, b = f.call(t, http.MethodPut, fileDomainsPath, `{"domains":[]}`, true)
	if st != http.StatusOK || b["changed"] != false {
		t.Fatalf("空集再清空应 changed=false: %d %v", st, b)
	}
	if n := len(fileDomainAudit(t, f)); n != 4 {
		t.Fatalf("审计应共 4 条（增/删/增删/清空）: %d", n)
	}
}

// TestAdminFileDomainsPutInvalid：非法域名/形状 → 400 且**零写入**（混入合法项也不半写）；
// 请求体 shape 错误走 INVALID_BODY。
func TestAdminFileDomainsPutInvalid(t *testing.T) {
	f := newFixture(t)
	// 先放一个合法域名，用来证明非法请求不碰既有行。
	if st, b := f.call(t, http.MethodPut, fileDomainsPath, `{"domains":["keep.example.com"]}`, true); st != http.StatusOK {
		t.Fatalf("预置失败: %d %v", st, b)
	}
	// 253/254 字符用多个合法标签拼（63+63+62+62+3 点 = 253；63×3+62+3 点 = 254），
	// 这样失败原因只可能是总长上限，而不是标签上限。
	long254 := strings.Join([]string{strings.Repeat("a", 63), strings.Repeat("a", 63), strings.Repeat("a", 63), strings.Repeat("a", 62)}, ".")
	long253 := strings.Join([]string{strings.Repeat("b", 63), strings.Repeat("b", 63), strings.Repeat("b", 62), strings.Repeat("b", 62)}, ".")
	label64 := strings.Repeat("c", 64) + ".com"
	cases := []struct {
		name string
		body string
		code string
	}{
		{"含 scheme", `{"domains":["https://example.com/x.pdf"]}`, "INVALID_FILE_DOMAIN"},
		{"带端口", `{"domains":["example.com:8443"]}`, "INVALID_FILE_DOMAIN"},
		{"带路径", `{"domains":["example.com/path"]}`, "INVALID_FILE_DOMAIN"},
		{"含空格", `{"domains":["exa mple.com"]}`, "INVALID_FILE_DOMAIN"},
		{"大写", `{"domains":["EXAMPLE.com"]}`, "INVALID_FILE_DOMAIN"},
		{"下划线", `{"domains":["ex_ample.com"]}`, "INVALID_FILE_DOMAIN"},
		// 2026-11-30 独立审计：单标签会放行整个顶级域；actor 字符集；JSON 尾随垃圾
		{"单标签 com", `{"domains":["com"]}`, "INVALID_FILE_DOMAIN"},
		{"actor 含换行", `{"domains":["keep.example.com"],"actor":"admin\nforged"}`, "INVALID_BODY"},
		{"actor 含空格", `{"domains":["keep.example.com"],"actor":"a b"}`, "INVALID_BODY"},
		{"JSON 尾随垃圾", `{"domains":["keep.example.com"]} garbage`, "INVALID_BODY"},
		{"空串", `{"domains":[""]}`, "INVALID_FILE_DOMAIN"},
		{"首连字符", `{"domains":["-bad.com"]}`, "INVALID_FILE_DOMAIN"},
		{"尾点", `{"domains":["bad.com."]}`, "INVALID_FILE_DOMAIN"},
		{"连续点", `{"domains":["bad..com"]}`, "INVALID_FILE_DOMAIN"},
		{"超 253", `{"domains":["` + long254 + `"]}`, "INVALID_FILE_DOMAIN"},
		{"标签超 63", `{"domains":["` + label64 + `"]}`, "INVALID_FILE_DOMAIN"},
		{"超 64 个", `{"domains":[` + strings.TrimSuffix(strings.Repeat(`"a.com",`, 65), ",") + `]}`, "INVALID_FILE_DOMAIN"},
		{"合法与非法混排（整体拒绝）", `{"domains":["ok.example.com","https://evil.example.net"]}`, "INVALID_FILE_DOMAIN"},
		{"缺 domains 键", `{"actor":"x"}`, "INVALID_BODY"},
		{"domains 为 null", `{"domains":null}`, "INVALID_BODY"},
		{"domains 非数组", `{"domains":"a.com"}`, "INVALID_BODY"},
		{"未知字段", `{"domains":[],"x":1}`, "INVALID_BODY"},
		{"非 JSON", `not-json`, "INVALID_BODY"},
		{"actor 超 64", `{"domains":[],"actor":"` + strings.Repeat("x", 65) + `"}`, "INVALID_BODY"},
	}
	for _, c := range cases {
		st, b := f.call(t, http.MethodPut, fileDomainsPath, c.body, true)
		if st != http.StatusBadRequest || b["error"] != c.code {
			t.Fatalf("%s: 应 400 %s, got %d %v", c.name, c.code, st, b)
		}
		if got := domainNames(t, f); !eqStrings(got, []string{"keep.example.com"}) {
			t.Fatalf("%s: 非法请求不得写入/删除: %v", c.name, got)
		}
		if n := len(fileDomainAudit(t, f)); n != 1 {
			t.Fatalf("%s: 非法请求不得产生审计: %d", c.name, n)
		}
	}
	// 上限边界合法：253 字符域名 + 恰 64 个 → 200。
	st, b := f.call(t, http.MethodPut, fileDomainsPath, `{"domains":["`+long253+`"]}`, true)
	if st != http.StatusOK || b["changed"] != true {
		t.Fatalf("253 字符域名应合法: %d %v", st, b)
	}
	// 恰 64 个（63 个互异 + 1 个 253 字符）→ 200；全部去重后恰 64 行。
	var sixtyFour []string
	for i := 0; i < 63; i++ {
		sixtyFour = append(sixtyFour, fmt.Sprintf("d%02d.com", i))
	}
	sixtyFour = append(sixtyFour, long253)
	st, b = f.call(t, http.MethodPut, fileDomainsPath, `{"domains":[`+`"`+strings.Join(sixtyFour, `","`)+`"]}`, true)
	if st != http.StatusOK || b["count"] != float64(64) || len(toStrings(b["added"])) != 63 || len(toStrings(b["removed"])) != 0 {
		t.Fatalf("恰 64 个应合法（新增 63、保留 1、无移除）: %d %v", st, b)
	}
	// 重复项去重：[x,x,y] → 2 行（幂等保存不会因重复膨胀）。
	st, b = f.call(t, http.MethodPut, fileDomainsPath, `{"domains":["dup.com","dup.com","other.com"]}`, true)
	if st != http.StatusOK || b["count"] != float64(2) || len(toStrings(b["removed"])) != 64 {
		t.Fatalf("重复应去重且整体替换为 2 行: %d %v", st, b)
	}
}

// TestAdminFileDomainsAuth：无令牌 401；approver 令牌不属本面 401；readonly 令牌 PUT 403
// READONLY_SCOPE（平级写闸）、GET 401（readonly 面白名单冻结在 /tokens，本面不扩）。
func TestAdminFileDomainsAuth(t *testing.T) {
	f := newFixture(t)
	if st, _ := f.call(t, http.MethodGet, fileDomainsPath, "", false); st != http.StatusUnauthorized {
		t.Fatalf("GET 无鉴权应 401: %d", st)
	}
	if st, _ := f.call(t, http.MethodPut, fileDomainsPath, `{"domains":[]}`, false); st != http.StatusUnauthorized {
		t.Fatalf("PUT 无鉴权应 401: %d", st)
	}
	if st, _ := f.callTok(t, http.MethodPut, fileDomainsPath, `{"domains":[]}`, f.approverToken); st != http.StatusUnauthorized {
		t.Fatalf("approver 令牌 PUT 应 401: %d", st)
	}
	if st, _ := f.callTok(t, http.MethodGet, fileDomainsPath, "", f.approverToken); st != http.StatusUnauthorized {
		t.Fatalf("approver 令牌 GET 应 401: %d", st)
	}
	const roRaw = "readonly-token-raw-0000000000000000"
	if err := f.db.InsertAPITokenScoped(context.Background(), sha256HexForTest(roRaw), "robot-ro", "default",
		sqlite.TokenScopeReadonly, 0, f.now.UTC()); err != nil {
		t.Fatal(err)
	}
	st, b := f.callTok(t, http.MethodPut, fileDomainsPath, `{"domains":[]}`, roRaw)
	if st != http.StatusForbidden || b["error"] != "READONLY_SCOPE" {
		t.Fatalf("readonly 令牌 PUT 应 403 READONLY_SCOPE: %d %v", st, b)
	}
	if st, _ := f.callTok(t, http.MethodGet, fileDomainsPath, "", roRaw); st != http.StatusUnauthorized {
		t.Fatalf("readonly 令牌 GET 本面应 401（未扩 readonly 白名单）: %d", st)
	}
	// 方法：POST → 405（路由只挂 GET/PUT）。
	if st, _ := f.call(t, http.MethodPost, fileDomainsPath, `{"domains":[]}`, true); st != http.StatusMethodNotAllowed {
		t.Fatalf("POST 应 405: %d", st)
	}
}

// TestAdminFileDomainsGateSubmissions：跨面闭环——管理面 PUT 写表后，经 POST /commands
// （同一条 scheduler.Submit 管线）提交带 fileUrl 的 218：登记前拒收（403
// FILE_DOMAIN_NOT_ALLOWED）、登记后放行（201 queued，子域亦放行，他域仍拒）、移除后再拒。
func TestAdminFileDomainsGateSubmissions(t *testing.T) {
	f := newFixture(t)
	const target = "dev-file-domain-e2e"
	submit := func(fileURL string) (int, map[string]any) {
		return f.call(t, http.MethodPost, "/api/v1/admin/commands", `{"target":"`+target+`","type":218,"params":{"type":218,"objectName":"报告.pdf","fileUrl":"`+fileURL+`","fileType":"pdf"}}`, true)
	}
	// 登记前：默认零域=全拒。
	st, b := submit("https://cdn.example.com/r.pdf")
	if st != http.StatusForbidden || b["error"] != "FILE_DOMAIN_NOT_ALLOWED" {
		t.Fatalf("登记前应 403 FILE_DOMAIN_NOT_ALLOWED: %d %v", st, b)
	}
	// 管理面登记（经 HTTP，不直接写库）。
	if st, b := f.call(t, http.MethodPut, fileDomainsPath, `{"domains":["cdn.example.com"]}`, true); st != http.StatusOK || b["changed"] != true {
		t.Fatalf("PUT 应 200: %d %v", st, b)
	}
	st, b = submit("https://cdn.example.com/r.pdf")
	if st != http.StatusCreated || b["state"] != "queued" {
		t.Fatalf("登记后应放行入队: %d %v", st, b)
	}
	st, b = submit("https://img.cdn.example.com/x.png")
	if st != http.StatusCreated || b["state"] != "queued" {
		t.Fatalf("子域应放行: %d %v", st, b)
	}
	st, b = submit("https://evil.example.org/x.pdf")
	if st != http.StatusForbidden || b["error"] != "FILE_DOMAIN_NOT_ALLOWED" {
		t.Fatalf("未登记域应仍拒: %d %v", st, b)
	}
	// 2026-11-30 独立审计：点边界负测——「xcdn.example.com」不是 cdn.example.com 的子域（HasSuffix 不带点会误放行）
	for _, bad := range []string{"https://xcdn.example.com/x.pdf", "https://cdn.example.com.evil.net/x.pdf", "https://notcdn.example.com/x.pdf"} {
		st, b = submit(bad)
		if st != http.StatusForbidden || b["error"] != "FILE_DOMAIN_NOT_ALLOWED" {
			t.Fatalf("点边界 %s 应拒: %d %v", bad, st, b)
		}
	}
	// 2026-11-30 独立审计：229/230 的文件项在 weworkMessageList[*].fileUrl 里，守卫必须探测到（此前只看顶层）。
	nested := func(typ int, fileURL string) (int, map[string]any) {
		return f.call(t, http.MethodPost, "/api/v1/admin/commands", `{"target":"`+target+`","type":`+strconv.Itoa(typ)+`,"params":{"type":`+strconv.Itoa(typ)+`,"titleList":["synthetic-room"],"weworkMessageList":[{"fileUrl":"`+fileURL+`","objectName":"a.pdf"}]}}`, true)
	}
	for _, typ := range []int{229, 230} {
		st, b = nested(typ, "https://evil.example.org/x.pdf")
		if st != http.StatusForbidden || b["error"] != "FILE_DOMAIN_NOT_ALLOWED" {
			t.Fatalf("嵌套 fileUrl（%d）应被 SR-11 拒: %d %v", typ, st, b)
		}
	}
	// 2026-11-30 审计二轮：224/210/211 的 iconUrl 端侧已接线下载——合法 fileUrl + 未登记 iconUrl 也必须拒；两者都登记才放行。
	push := func(iconURL string) (int, map[string]any) {
		return f.call(t, http.MethodPost, "/api/v1/admin/commands", `{"target":"`+target+`","type":224,"params":{"type":224,"titleList":["synthetic-room"],"objectName":"卡片","extraText":"x","fileUrl":"https://cdn.example.com/ok","iconUrl":"`+iconURL+`"}}`, true)
	}
	st, b = push("https://evil.example.org/icon.png")
	if st != http.StatusForbidden || b["error"] != "FILE_DOMAIN_NOT_ALLOWED" {
		t.Fatalf("224 iconUrl 未登记应被 SR-11 拒: %d %v", st, b)
	}
	st, b = push("https://cdn.example.com/icon.png")
	if st != http.StatusCreated || b["state"] != "queued" {
		t.Fatalf("224 iconUrl 已登记应放行: %d %v", st, b)
	}
	// 整体替换移除 cdn（换成 other）→ 再提交 cdn 拒收。
	if st, b := f.call(t, http.MethodPut, fileDomainsPath, `{"domains":["other.example.net"]}`, true); st != http.StatusOK || len(toStrings(b["removed"])) != 1 {
		t.Fatalf("替换应移除 cdn: %d %v", st, b)
	}
	st, b = submit("https://cdn.example.com/r.pdf")
	if st != http.StatusForbidden || b["error"] != "FILE_DOMAIN_NOT_ALLOWED" {
		t.Fatalf("移除后应再拒: %d %v", st, b)
	}
	// 入队指令真实落库 2 条（放行不是假阳性），拒绝的不落指令行。
	rows, err := f.db.QueryDump(context.Background(), `SELECT COUNT(*) FROM commands WHERE target=?`, target)
	if err != nil || rows[0][0] != "3" {
		t.Fatalf("放行指令应恰 3 行（含 224 iconUrl 已登记）: %v %v", rows, err)
	}
}

func TestAdminFileDomainsLocalhostException(t *testing.T) {
	// 2026-11-30 独立审计：单标签一律拒（"com" 会放行全部 *.com），唯独本机回环名 localhost 放行（loopback 开发地址）。
	f := newFixture(t)
	if st, b := f.call(t, http.MethodPut, fileDomainsPath, `{"domains":["localhost","127.0.0.1"]}`, true); st != http.StatusOK || len(toStrings(b["added"])) != 2 {
		t.Fatalf("localhost/回环 IP 应放行: %d %v", st, b)
	}
	if st, b := f.call(t, http.MethodPut, fileDomainsPath, `{"domains":["internal"]}`, true); st != http.StatusBadRequest || b["error"] != "INVALID_FILE_DOMAIN" {
		t.Fatalf("单标签 internal 应拒: %d %v", st, b)
	}
}

func toStrings(v any) []string {
	raw, _ := v.([]any)
	out := make([]string, 0, len(raw))
	for _, x := range raw {
		s, _ := x.(string)
		out = append(out, s)
	}
	return out
}
