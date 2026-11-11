// 服务端版本端点（W4 缺口 B3）：未注入 → 全部 "unknown"（不伪造）；注入 →
// 如实回显；admin 鉴权强制；HEAD/POST 不放行。
package admin

import (
	"net/http"
	"testing"
)

func TestServerVersionEndpoint(t *testing.T) {
	f := newFixture(t)
	// 默认（未注入）。
	st, b := f.call(t, http.MethodGet, "/api/v1/admin/server-version", "", true)
	if st != http.StatusOK {
		t.Fatalf("server-version 应 200，got %d %v", st, b)
	}
	if b["version"] != "unknown" || b["revision"] != "unknown" || b["buildTime"] != "unknown" || len(b) != 3 {
		t.Fatalf("未注入应如实 unknown: %v", b)
	}
	// 注入（等价 -ldflags -X 的包变量赋值）：如实回显。
	oldV, oldR, oldT := BuildVersion, BuildRevision, BuildTime
	BuildVersion, BuildRevision, BuildTime = "v9.9.9-local", "0123456789abcdef0123456789abcdef01234567", "2026-11-11T00:00:00Z"
	t.Cleanup(func() { BuildVersion, BuildRevision, BuildTime = oldV, oldR, oldT })
	if st, b = f.call(t, http.MethodGet, "/api/v1/admin/server-version", "", true); st != http.StatusOK ||
		b["version"] != "v9.9.9-local" || b["revision"] != "0123456789abcdef0123456789abcdef01234567" || b["buildTime"] != "2026-11-11T00:00:00Z" {
		t.Fatalf("注入值未如实回显: %d %v", st, b)
	}
	BuildVersion, BuildRevision, BuildTime = "  ", oldR, oldT
	if st, b = f.call(t, http.MethodGet, "/api/v1/admin/server-version", "", true); st != http.StatusOK || b["version"] != "unknown" {
		t.Fatalf("空白注入应视为未注入: %v", b)
	}
	BuildVersion = oldV
	// 鉴权与方法的反例。
	if st, _ = f.call(t, http.MethodGet, "/api/v1/admin/server-version", "", false); st != http.StatusUnauthorized {
		t.Fatalf("未鉴权应 401，got %d", st)
	}
	if st, _ = f.call(t, http.MethodPost, "/api/v1/admin/server-version", "", true); st != http.StatusMethodNotAllowed {
		t.Fatalf("POST 应 405，got %d", st)
	}
}
