package admin

import (
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
)

// TestAdminUIBundleIsLoadableUnderCSP（2026-11-26 admin-next 无头浏览器 E2E 发现）：
// 打包型管理台（外链 <script type="module" src="./assets/*.js"> 与 <link rel="stylesheet">）在旧 CSP
// （script-src 仅 'unsafe-inline'）下被浏览器整体拒绝加载 → 用服务端 -admin-ui 伺服 admin-next 时
// 页面空白，而构建与类型检查都是绿的。CSP 须同时放行内联（旧版单文件）与同源文件；外联仍禁。
func TestAdminUIBundleIsLoadableUnderCSP(t *testing.T) {
	db, err := sqlite.Open(filepath.Join(t.TempDir(), "wt.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = db.Close() })
	dir := t.TempDir()
	if err := os.MkdirAll(filepath.Join(dir, "assets"), 0o755); err != nil {
		t.Fatal(err)
	}
	files := map[string]string{
		"index.html":       `<!doctype html><html><head><link rel="stylesheet" href="./assets/app.css"></head><body><div id="root"></div><script type="module" src="./assets/app.js"></script></body></html>`,
		"assets/app.js":    `console.log("bundle")`,
		"assets/app.css":   `body{margin:0}`,
		"assets/evil.wasm": `\0asm`,
	}
	for name, body := range files {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(body), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	s := New(Deps{DB: db, Pipeline: scheduler.New(db, statemachine.Default()), Log: testLogger{t}, UIDir: dir})
	mux := http.NewServeMux()
	s.Register(mux)
	srv := httptest.NewServer(mux)
	t.Cleanup(srv.Close)

	cases := []struct {
		path, wantBody string
	}{
		{"/admin/", `<script type="module" src="./assets/app.js">`},
		{"/admin/assets/app.js", `console.log("bundle")`},
		{"/admin/assets/app.css", `body{margin:0}`},
	}
	for _, tc := range cases {
		resp, err := http.Get(srv.URL + tc.path)
		if err != nil {
			t.Fatal(err)
		}
		body, _ := io.ReadAll(resp.Body)
		_ = resp.Body.Close()
		csp := resp.Header.Get("Content-Security-Policy")
		if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), tc.wantBody) {
			t.Fatalf("%s: status=%d body=%.80q", tc.path, resp.StatusCode, body)
		}
		// 同源外链资源必须被策略放行：script/style 同时含 'self'；其余来源仍被 default-src 'none' 兜住。
		for _, want := range []string{"default-src 'none'", "script-src 'unsafe-inline' 'self'", "style-src 'unsafe-inline' 'self'", "connect-src 'self'"} {
			if !strings.Contains(csp, want) {
				t.Fatalf("%s: CSP 缺 %q: %s", tc.path, want, csp)
			}
		}
		if strings.Contains(csp, "http://") || strings.Contains(csp, "https://") || strings.Contains(csp, "*") {
			t.Fatalf("%s: CSP 不得放行任何外联/通配来源: %s", tc.path, csp)
		}
	}
}

// TestAdminNextDistReferencesOnlySameOrigin：admin-next 的生产构建（若已构建）只引用同源相对资源，
// 且引用到的文件确实存在于 dist——CSP 不放行任何外联，构建产物里就不能有。
func TestAdminNextDistReferencesOnlySameOrigin(t *testing.T) {
	dist := filepath.Join("..", "..", "..", "admin-next", "dist")
	index, err := os.ReadFile(filepath.Join(dist, "index.html"))
	if err != nil {
		t.Skip("admin-next/dist 未构建：先 npm run build，本测试才生效")
	}
	refs := regexp.MustCompile(`(?:src|href)="([^"]+)"`).FindAllStringSubmatch(string(index), -1)
	if len(refs) == 0 {
		t.Fatal("dist/index.html 未引用任何资源（异常构建）")
	}
	for _, m := range refs {
		u := m[1]
		if strings.HasPrefix(u, "http://") || strings.HasPrefix(u, "https://") || strings.HasPrefix(u, "//") {
			t.Fatalf("管理台构建产物引用外联资源（CSP 不放行，浏览器会拦截）: %s", u)
		}
		if _, err := os.Stat(filepath.Join(dist, strings.TrimPrefix(u, "./"))); err != nil {
			t.Fatalf("index.html 引用的资源在 dist 中缺失: %s", u)
		}
	}
	for _, want := range []string{"script-src 'unsafe-inline' 'self'", "style-src 'unsafe-inline' 'self'"} {
		if !strings.Contains(adminCSPHeader, want) {
			t.Fatalf("CSP 未放行打包型管理台所需的同源文件: 缺 %q", want)
		}
	}
}
