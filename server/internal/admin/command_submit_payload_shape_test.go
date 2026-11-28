package admin

import (
	"net/http"
	"testing"
)

// TestCommandSubmitRejectsNonObjectPayload：payload 不是 JSON 对象时一律 400 INVALID_PAYLOAD。
// 字面量 null 此前被 Unmarshal 成 nil map，紧接着的 probe["type"] = … 赋值会 panic
// （2026-11-28 全量复核发现；管理台收到的是连接中断而不是错误 JSON）。
func TestCommandSubmitRejectsNonObjectPayload(t *testing.T) {
	f := newFixture(t)
	for _, p := range []string{`null`, `[]`, `1`, `"x"`, `true`} {
		st, b := f.call(t, http.MethodPost, "/api/v1/admin/commands",
			`{"target":"dev-payload-shape","type":513,"payload":`+p+`,"dryRun":false}`, true)
		if st != http.StatusBadRequest || b["error"] != "INVALID_PAYLOAD" {
			t.Fatalf("payload %s 应 400 INVALID_PAYLOAD，got %d %v", p, st, b)
		}
	}
	// 整个请求体不是合法 JSON → INVALID_BODY（既有行为）。
	if st, b := f.call(t, http.MethodPost, "/api/v1/admin/commands",
		`{"target":"dev-payload-shape","type":513,"payload":{,"dryRun":false}`, true); st != http.StatusBadRequest || b["error"] != "INVALID_BODY" {
		t.Fatalf("非法 JSON 应 400 INVALID_BODY，got %d %v", st, b)
	}
	// 服务端仍然可用：紧接着的一条合法提交照常 201。
	st, b := f.call(t, http.MethodPost, "/api/v1/admin/commands",
		`{"target":"dev-payload-shape","type":513,"payload":{},"dryRun":false}`, true)
	if st != http.StatusCreated {
		t.Fatalf("合法提交应 201，got %d %v", st, b)
	}
}
