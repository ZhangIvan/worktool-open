// Package notify 单测（W9 L2）：SSRF 域校验 fail-closed / 去重状态翻转矩阵 /
// 发送尽力而为（非 2xx 一次抑制）。全部离线——HTTP 经注入 Transport 记录请求，
// 不触网（httptest 的 127.0.0.1 恰好作为「环回必拒」的断言素材）。
package notify

import (
	"context"
	"encoding/json"
	"net/http"
	"sync"
	"testing"
)

type recordingTransport struct {
	mu     sync.Mutex
	reqs   []*http.Request
	status int // 0=用默认 200
}

func (t *recordingTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	t.mu.Lock()
	t.reqs = append(t.reqs, r)
	st := t.status
	t.mu.Unlock()
	if st == 0 {
		st = http.StatusOK
	}
	return &http.Response{StatusCode: st, Body: http.NoBody, Header: http.Header{}}, nil
}

func (t *recordingTransport) count() int {
	t.mu.Lock()
	defer t.mu.Unlock()
	return len(t.reqs)
}

// 诚实边界：allowedHost 无注入缝（逐次真解析），公网正向发送路径不可离线测
// ——本包断言=构造校验+环回/私有字面 IP 拒绝路径+Dedup 矩阵；2xx 发送面留
// P6 首次实跑覆盖（ALERTING-DESIGN §7 评审要点 1 口径）。
func TestNewWebhookRejectsNonHTTP(t *testing.T) {
	for _, u := range []string{"", "ftp://example.com", "not a url", "http://"} {
		if got := NewWebhook(u); got != nil {
			t.Fatalf("NewWebhook(%q) 应拒绝，得到 %v", u, got)
		}
	}
	if got := NewWebhook("https://example.com/hook"); got == nil {
		t.Fatal("合法 https 应构造成功")
	}
}

func TestWebhookRejectsLoopbackHost(t *testing.T) {
	// httptest 环回 URL = 发送前域校验必拒的实证素材（SSRG fail-closed）。
	wh := NewWebhook("http://127.0.0.1:1/hook")
	if wh == nil {
		t.Fatal("构造应过（scheme 合法），拒绝点在发送前域校验")
	}
	tr := &recordingTransport{}
	wh.SetClient(&http.Client{Transport: tr})
	wh.Notify(context.Background(), Event{Name: "e", Level: "P0"})
	if tr.count() != 0 {
		t.Fatalf("环回 host 必须零外发（SSRF 防护），实际 %d 请求", tr.count())
	}
}

func TestWebhookRejectsPrivateLiteralIP(t *testing.T) {
	for _, u := range []string{"http://192.168.1.10/hook", "http://10.0.0.5/hook", "http://172.16.0.1/hook", "http://[::1]/hook"} {
		wh := NewWebhook(u)
		if wh == nil {
			t.Fatalf("%s 构造层拒绝不在此断言范围（scheme 合法）", u)
		}
		tr := &recordingTransport{}
		wh.SetClient(&http.Client{Transport: tr})
		wh.Notify(context.Background(), Event{Name: "e", Level: "P0"})
		if tr.count() != 0 {
			t.Fatalf("%s 私有/环回字面 IP 必须零外发", u)
		}
	}
}

type recorder struct {
	mu   sync.Mutex
	evts []Event
}

func (r *recorder) Notify(_ context.Context, ev Event) {
	r.mu.Lock()
	r.evts = append(r.evts, ev)
	r.mu.Unlock()
}

func (r *recorder) names() []string {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]string, 0, len(r.evts))
	for _, e := range r.evts {
		out = append(out, e.Name)
	}
	return out
}

func TestDedupFlapEdgesOnly(t *testing.T) {
	rec := &recorder{}
	d := NewDedup(rec)
	ctx := context.Background()

	d.Observe(ctx, "readyz", true, "ok", 1)  // 健康：无告警
	d.Observe(ctx, "readyz", false, "down", 2) // down 沿：1 条 P0
	d.Observe(ctx, "readyz", false, "down", 3) // 稳定故障：抑制
	d.Observe(ctx, "readyz", false, "down", 4) // 抑制
	d.Observe(ctx, "readyz", true, "ok", 5)   // 恢复沿：1 条 resolved
	d.Observe(ctx, "readyz", true, "ok", 6)   // 稳定健康：抑制
	d.Observe(ctx, "readyz", false, "x", 7)   // 再次 down 沿：1 条 P0

	got := rec.names()
	want := []string{"readyz", "readyz_resolved", "readyz"}
	if len(got) != len(want) {
		t.Fatalf("翻转沿告警 %v，期望 %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("序列 %v，期望 %v", got, want)
		}
	}
}

func TestDedupNilSinkZeroBehavior(t *testing.T) {
	d := NewDedup(nil) // flag 默认空装配形态
	d.Observe(context.Background(), "readyz", false, "down", 1)
	d.Observe(context.Background(), "readyz", true, "up", 2)
	// 无 panic、无外发——零行为即通过。
}

func TestEventJSONShape(t *testing.T) {
	b, err := json.Marshal(Event{Name: "n", Level: "P0", Detail: "d", AtMs: 42})
	if err != nil {
		t.Fatal(err)
	}
	want := `{"name":"n","level":"P0","detail":"d","atMs":42}`
	if string(b) != want {
		t.Fatalf("JSON 形态 %s，期望 %s", b, want)
	}
}
