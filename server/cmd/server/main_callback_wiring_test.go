package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// nonLoopbackCallbackURL 起一个「地址不是 loopback、但本机可达」的回调接收器（200 + application/json）。
// 地址取本机第一块非 loopback IPv4——只有这样的地址才能区分「默认禁外网」与「已显式放行」两条分支。
func nonLoopbackCallbackURL(t *testing.T) string {
	t.Helper()
	ip := ""
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		t.Skipf("枚举网卡失败，无法构造非 loopback 回调地址: %v", err)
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

// bootServer 按 TestRunServesHealthz 的方式把生产装配整体启动，返回基地址与停止函数。
func bootServer(t *testing.T, dbPath string, extraArgs ...string) (base string, stop func()) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	readyCh := make(chan net.Addr, 1)
	errCh := make(chan error, 1)
	args := append([]string{"-listen", "127.0.0.1:0"}, extraArgs...)
	go func() {
		errCh <- run(ctx, args, []string{"WT_DB=" + dbPath}, io.Discard, io.Discard, func(a net.Addr) { readyCh <- a })
	}()
	var addr net.Addr
	select {
	case addr = <-readyCh:
	case err := <-errCh:
		cancel()
		t.Fatalf("服务端启动失败: %v", err)
	case <-time.After(10 * time.Second):
		cancel()
		t.Fatal("等待监听就绪超时")
	}
	return "http://" + addr.String(), func() {
		cancel()
		select {
		case err := <-errCh:
			if err != nil {
				t.Errorf("优雅关停后 run 应返回 nil，实际: %v", err)
			}
		case <-time.After(10 * time.Second):
			t.Error("等待 run 退出超时")
		}
	}
}

func bindCallback(t *testing.T, base, token, callbackURL string) (int, string) {
	t.Helper()
	body, _ := json.Marshal(map[string]any{"robotId": "robot-callback-wiring", "type": 1, "callBackUrl": callbackURL})
	req, err := http.NewRequest(http.MethodPost, base+"/api/v1/admin/callbacks", bytes.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Content-Type", "application/json")
	resp, err := (&http.Client{Timeout: 10 * time.Second}).Do(req)
	if err != nil {
		t.Fatalf("绑定回调请求失败: %v", err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(raw)
}

// TestRunWiresAllowNonLoopbackCallback（2026-11-26 装配遗漏回归）：-allow-nonloopback-callback
// 必须作用到管理台「按机器人绑定回调」的地址校验上。
//   - 不带开关：非 loopback 回调地址 → 403 NOT_LOOPBACK（默认禁外网，SR-09，行为不变）；
//   - 带开关：同一地址 → 200（应答探测通过即落库）。
//
// 修前：开关只接给了投递器，带开关启动后绑定外网回调仍被 403 拒绝。
func TestRunWiresAllowNonLoopbackCallback(t *testing.T) {
	// 回调探测客户端使用环境里的代理设置。开发机/沙箱常设 HTTP(S)_PROXY,且免代理表若写成
	// "172.16.*" 这类 shell 通配,Go 并不识别,于是连「本机自己的非 loopback 地址」也被送进代理
	// 而探测失败——这与本测试要验证的装配无关,故测试内清空代理变量(t.Setenv 结束自动恢复)。
	for _, k := range []string{"HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy", "ALL_PROXY", "all_proxy"} {
		t.Setenv(k, "")
	}
	callbackURL := nonLoopbackCallbackURL(t)
	dbPath := filepath.Join(t.TempDir(), "wt.db")

	// 同一库上先签发管理令牌（仅存 hash），之后两次启动共用。
	stdout := &strings.Builder{}
	if err := run(context.Background(), []string{"-issue-admin-token", "-db", dbPath}, nil, stdout, io.Discard, nil); err != nil {
		t.Fatalf("签发管理令牌失败: %v", err)
	}
	token := ""
	for _, line := range strings.Split(stdout.String(), "\n") {
		if v, ok := strings.CutPrefix(line, "ADMIN_TOKEN="); ok {
			token = strings.TrimSpace(v)
			break
		}
	}
	if token == "" {
		t.Fatalf("签发输出应含 ADMIN_TOKEN= 行，实际: %q", stdout.String())
	}

	// ① 默认（不带开关）：仍是默认禁外网。
	base, stop := bootServer(t, dbPath)
	code, body := bindCallback(t, base, token, callbackURL)
	stop()
	if code != http.StatusForbidden || !strings.Contains(body, "NOT_LOOPBACK") {
		t.Fatalf("默认形态绑定非 loopback 回调应 403 NOT_LOOPBACK，实际 %d %s", code, body)
	}

	// ② 显式放行：同一地址不再被「默认禁外网」拦下。
	base, stop = bootServer(t, dbPath, "-allow-nonloopback-callback")
	code, body = bindCallback(t, base, token, callbackURL)
	stop()
	if code == http.StatusForbidden && strings.Contains(body, "NOT_LOOPBACK") {
		t.Fatalf("带 -allow-nonloopback-callback 时不应再被默认禁外网拦下（装配未生效），实际 403 %s", body)
	}
	switch code {
	case http.StatusOK:
		// 应答探测可达：校验全过并落库。
		if !strings.Contains(body, `"robotId":"robot-callback-wiring"`) {
			t.Fatalf("绑定应答应回显 robotId，实际: %s", body)
		}
	case http.StatusBadRequest:
		// 已越过外网判定、卡在应答探测。探测客户端走环境代理，而 Go 对代理配置按进程只读一次并缓存：
		// 整包运行时若排在前面的测试已带代理初始化了它，本机非 loopback 地址也会被送进代理而探测失败。
		// 这与装配无关——装配是否生效的判据是「不再 403」。
		if !strings.Contains(body, "PROBE_FAILED") {
			t.Fatalf("放行后出现意外的 400（非应答探测失败）: %s", body)
		}
		t.Logf("应答探测在本环境未通过（代理配置已被进程缓存），已验证越过外网判定：400 PROBE_FAILED")
	default:
		t.Fatalf("带 -allow-nonloopback-callback 时绑定应 200（或探测不可达时的 400），实际 %d %s", code, body)
	}
}

// TestRunWiresAllowNonLoopbackCallbackWithQueryRetention：查询保留开启时管理面会被**重新装配一次**
// （admin.New 的第二处调用）。2026-11-26 独立审计用变异证明：只删那一处的接线，上面的测试照样绿。
// 这里用同一套流程把第二条装配路径也锁住。
func TestRunWiresAllowNonLoopbackCallbackWithQueryRetention(t *testing.T) {
	for _, k := range []string{"HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy", "ALL_PROXY", "all_proxy"} {
		t.Setenv(k, "")
	}
	callbackURL := nonLoopbackCallbackURL(t)
	dbPath := filepath.Join(t.TempDir(), "wt.db")

	stdout := &strings.Builder{}
	if err := run(context.Background(), []string{"-issue-admin-token", "-db", dbPath}, nil, stdout, io.Discard, nil); err != nil {
		t.Fatalf("签发管理令牌失败: %v", err)
	}
	token := ""
	for _, line := range strings.Split(stdout.String(), "\n") {
		if v, ok := strings.CutPrefix(line, "ADMIN_TOKEN="); ok {
			token = strings.TrimSpace(v)
			break
		}
	}
	if token == "" {
		t.Fatalf("签发输出应含 ADMIN_TOKEN= 行，实际: %q", stdout.String())
	}

	base, stop := bootServer(t, dbPath, "-allow-nonloopback-callback", "-enable-query-retention")
	code, body := bindCallback(t, base, token, callbackURL)
	stop()
	if code == http.StatusForbidden && strings.Contains(body, "NOT_LOOPBACK") {
		t.Fatalf("查询保留开启时外网回调放行也必须生效（管理面被二次装配时丢了开关），实际 403 %s", body)
	}
	switch code {
	case http.StatusOK, http.StatusBadRequest:
		if code == http.StatusBadRequest && !strings.Contains(body, "PROBE_FAILED") {
			t.Fatalf("出现意外的 400（非应答探测失败）: %s", body)
		}
	default:
		t.Fatalf("带开关时绑定应 200（或探测不可达时的 400），实际 %d %s", code, body)
	}
}

// TestRunCallbackWiringStatementsPresent：三处接线语句逐一锁定（源码级，precedent:
// TestControlledLifecycleEntryOrderStatic）。兼容面在生产装配里目前没有签发令牌的入口，黑盒测不到，
// 用源码断言保证那一行不会被顺手删掉。
func TestRunCallbackWiringStatementsPresent(t *testing.T) {
	raw, err := os.ReadFile("main.go")
	if err != nil {
		t.Fatal(err)
	}
	text := string(raw)
	for _, needle := range []string{
		"srv.AllowNonLoopbackCallbacks = cfg.AllowNonLoopback",
		"AllowNonLoopbackCallbacks: cfg.AllowNonLoopback",
	} {
		if strings.Count(text, needle) < 1 {
			t.Fatalf("main.go 缺少接线语句: %s", needle)
		}
	}
	adminNews := strings.Count(text, "admin.New(admin.Deps{")
	wired := strings.Count(text, "AllowNonLoopbackCallbacks: cfg.AllowNonLoopback")
	if adminNews != wired || adminNews < 2 {
		t.Fatalf("admin.New 装配 %d 处，带外网回调开关的 %d 处，应一一对应且不少于 2", adminNews, wired)
	}
}
