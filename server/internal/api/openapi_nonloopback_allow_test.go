package api

import (
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// nonLoopbackJSONServer 起一个「地址不是 loopback、但本机可达」的回调接收器（200 + application/json），
// 用来区分 SR-09 的「默认禁外网」与「显式放行」两条分支。地址取本机第一块非 loopback IPv4。
func nonLoopbackJSONServer(t *testing.T) string {
	t.Helper()
	ip := ""
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		t.Skipf("枚举网卡失败: %v", err)
	}
	for _, a := range addrs {
		if n, ok := a.(*net.IPNet); ok && n.IP.To4() != nil && !n.IP.IsLoopback() {
			ip = n.IP.String()
			break
		}
	}
	if ip == "" {
		t.Skip("本机没有非 loopback IPv4 地址，无法区分默认禁外网与显式放行")
	}
	ln, err := net.Listen("tcp4", "0.0.0.0:0")
	if err != nil {
		t.Skipf("监听 0.0.0.0:0 失败: %v", err)
	}
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	srv.Listener = ln
	srv.Start()
	t.Cleanup(srv.Close)
	_, port, _ := net.SplitHostPort(ln.Addr().String())
	return "http://" + net.JoinHostPort(ip, port) + "/callback"
}

// TestRobotInfoUpdateNonLoopbackCallbackGate（2026-11-26 独立审计补测）：
// 兼容面 `/robot/robotInfo/update` 绑定回调地址时的 SR-09 闸门——Server.AllowNonLoopbackCallbacks
// 为 false 时非 loopback 地址 403；为 true 时越过外网判定（应答探测可达即落库，不可达时只能是探测失败）。
// 修 9c29bcf 之前，全仓库只有「默认拒绝」一侧的用例，开关打开后的行为没有任何测试。
func TestRobotInfoUpdateNonLoopbackCallbackGate(t *testing.T) {
	for _, tc := range []struct {
		name  string
		allow bool
	}{{"默认拒绝外网回调", false}, {"显式放行后越过外网判定", true}} {
		t.Run(tc.name, func(t *testing.T) {
			// 回调探测客户端使用环境代理，且 Go 对代理配置按进程只读一次；这里不依赖代理行为，
			// 放行分支只断言「不再 403」。
			callbackURL := nonLoopbackJSONServer(t)
			f := newOpenAPIFixture(t)
			f.api.AllowNonLoopbackCallbacks = tc.allow

			body := `{"openCallback":1,"replyAll":"all","callbackUrl":"` + callbackURL + `"}`
			req, err := http.NewRequest(http.MethodPost,
				f.srv.URL+"/robot/robotInfo/update?robotId="+f.robot, strings.NewReader(body))
			if err != nil {
				t.Fatal(err)
			}
			req.Header.Set("Authorization", "Bearer "+f.token)
			req.Header.Set("Idempotency-Key", fmt.Sprintf("idem-nl-%d", time.Now().UnixNano()))
			req.Header.Set("Content-Type", "application/json")
			resp, err := http.DefaultClient.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			var env map[string]any
			_ = json.NewDecoder(resp.Body).Decode(&env)
			resp.Body.Close()

			if !tc.allow {
				if resp.StatusCode != http.StatusForbidden || codeOf(t, env) != openapiCodeNotWhitelisted {
					t.Fatalf("默认形态绑外网回调应 403/%d，实际 %d %v", openapiCodeNotWhitelisted, resp.StatusCode, env)
				}
				return
			}
			switch resp.StatusCode {
			case http.StatusOK:
				if codeOf(t, env) != 0 {
					t.Fatalf("放行且探测通过应 code=0，实际 %v", env)
				}
				rows, err := f.db.QueryDump(req.Context(),
					`SELECT callback_url FROM openapi_robot_settings WHERE robot_id = ?`, f.robot)
				if err != nil || len(rows) != 1 || rows[0][0] != callbackURL {
					t.Fatalf("放行后外网回调地址应落库: rows=%v err=%v", rows, err)
				}
			case http.StatusBadRequest:
				if codeOf(t, env) != openapiUpstreamIllegalOp {
					t.Fatalf("放行后若探测不可达只能是 400/%d（应答探测失败），实际 %d %v", openapiUpstreamIllegalOp, resp.StatusCode, env)
				}
				t.Logf("应答探测在本环境未通过（代理配置已被进程缓存），已验证越过外网判定")
			default:
				t.Fatalf("放行后不应再出现 %d: %v", resp.StatusCode, env)
			}
		})
	}
}
