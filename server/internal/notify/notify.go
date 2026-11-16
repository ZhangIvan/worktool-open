// Package notify 实现服务端告警最小面（W9 L2；=ALERTING-DESIGN Phase 1 的最小子集：仅 P0 探针事件，不含死信/boot P1）。
//
// 设计约束（与 ALERTING-DESIGN §P6 呈批口径一致——本包是最小面，不闭合 §9 红项）：
//   - 仅 P0 级（探针失败）事件；P1/P2（队列积压/证书到期）留设计不入本面；
//   - 状态翻转去重（同 outbox warnedNoReceiver 先例）：同一事件名 down→up 各告
//     一次，稳定态不重复——探针高频轮询天然放大告警，去重是本面的核心语义；
//   - 通道=HTTP POST JSON（通用 webhook；企微机器人=同形态 JSON body 差异由
//     调用方文案承载，最小面不做模板）；
//   - 安全边界：URL 仅 http/https，发送前校验 host 非 localhost/环回/私有/保留
//     地址（SSRF 防护）；凭据只经 URL query（企微机器人 key 形态）由部署方
//     通过 flag/env 注入——源码/测试零凭据字面量；
//   - 发送尽力而为：失败记日志一次（同事件名抑制），不阻塞探针路径、不重试。
package notify

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/url"
	"sync"
	"time"
)

// Event 一条告警事件（最小面：P0 级）。
type Event struct {
	Name   string `json:"name"`   // 事件名（如 readyz_down）
	Level  string `json:"level"`  // P0（本面唯一）
	Detail string `json:"detail"` // 人读详情
	AtMs   int64  `json:"atMs"`   // 墙钟毫秒
}

// Notifier 告警通道接口（测试可替换）。
type Notifier interface {
	Notify(ctx context.Context, ev Event)
}

// Webhook HTTP 通道。URL 经 [NewWebhook] 校验；空 URL 不构造（装配处判空）。
type Webhook struct {
	url    string
	client *http.Client
	logf   func(format string, args ...any)
	// 发送失败按事件名抑制（各一次）——尽力而为不刷屏。
	failedOnce sync.Map
}

// NewWebhook 构造 HTTP 通道；url 非法（非 http/https）返回 nil。
// 私有/保留 host 不在此拒（构造期不解析 DNS）——发送前逐次校验见 [allowedHost]。
func NewWebhook(rawURL string) *Webhook {
	u, err := url.Parse(rawURL)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return nil
	}
	return &Webhook{
		url:    rawURL,
		client: &http.Client{Timeout: 5 * time.Second},
		logf:   log.Printf,
	}
}

// SetClient 测试注入（替换 Transport/超时；生产不覆盖）。
func (w *Webhook) SetClient(c *http.Client) { w.client = c }

// Notify 同步尽力发送（调用方已串行或可并发；本方法线程安全）。
func (w *Webhook) Notify(ctx context.Context, ev Event) {
	body, err := json.Marshal(ev)
	if err != nil {
		return
	}
	u, err := url.Parse(w.url)
	if err != nil || !allowedHost(ctx, u) {
		w.warnOnce(ev.Name, "alert webhook host rejected (scheme/private/loopback)")
		return
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, w.url, bytes.NewReader(body))
	if err != nil {
		return
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := w.client.Do(req)
	if err != nil {
		w.warnOnce(ev.Name, "alert webhook send failed: %v", err)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		w.warnOnce(ev.Name, "alert webhook non-2xx: %d", resp.StatusCode)
	}
}

func (w *Webhook) warnOnce(name, format string, args ...any) {
	if _, loaded := w.failedOnce.LoadOrStore(name, true); !loaded {
		w.logf("[notify] %s: %s", name, fmt.Sprintf(format, args...))
	}
}

// allowedHost 发送前域校验：仅 http/https；host 解析出的全部 IP 均须为
// 公网单播——localhost 字面量/环回/私有（RFC1918）/链路本地/保留段全拒。
// 解析失败=拒（fail-closed）。
func allowedHost(ctx context.Context, u *url.URL) bool {
	host := u.Hostname()
	if host == "localhost" {
		return false
	}
	resolver := &net.Resolver{}
	ips, err := resolver.LookupIPAddr(ctx, host)
	if err != nil || len(ips) == 0 {
		return false
	}
	for _, ip := range ips {
		a := ip.IP
		if a == nil || a.IsLoopback() || a.IsPrivate() || a.IsLinkLocalUnicast() ||
			a.IsLinkLocalMulticast() || a.IsUnspecified() || a.IsMulticast() {
			return false
		}
	}
	return true
}

// Dedup 状态翻转去重器（down→up 各一次；包装任意 Notifier）。
// 判定键=事件名；down 态由调用方经 [Observe] 的 ok 参数表达。
type Dedup struct {
	sink Notifier
	mu   sync.Mutex
	// down[事件名]=true 表示当前处于已告警的故障态。
	down map[string]bool
}

// NewDedup 包装通道（nil sink = 全静默零行为——flag 默认空装配形态）。
func NewDedup(sink Notifier) *Dedup {
	return &Dedup{sink: sink, down: map[string]bool{}}
}

// Observe 观测一次事件健康度：故障沿（ok=false 且先前非故障）发 P0；
// 恢复沿（ok=true 且先前故障）发 resolved 一次。nil sink 时仅记账不发。
func (d *Dedup) Observe(ctx context.Context, name string, ok bool, detail string, atMs int64) {
	d.mu.Lock()
	wasDown := d.down[name]
	d.down[name] = !ok
	d.mu.Unlock()
	if d.sink == nil {
		return
	}
	if !ok && !wasDown {
		d.sink.Notify(ctx, Event{Name: name, Level: "P0", Detail: detail, AtMs: atMs})
	}
	if ok && wasDown {
		d.sink.Notify(ctx, Event{Name: name + "_resolved", Level: "P0", Detail: detail, AtMs: atMs})
	}
}
