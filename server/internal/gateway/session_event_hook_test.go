// S1 type 5/6 上线/下线回调触发点回归（Hub.SessionEventHook，2026-11-10 回调
// 车道）：
//   - 建立成功（hello/hello_ack 完成 + 活动注册表登记）→ online 恰一次；
//   - 客户端断开 → 真正关闭 → offline 恰一次；
//   - 新会话顶替旧会话：旧会话关闭不出 offline（设备仍在线——重连/顶替不刷屏、
//     不产生 off/on 错序翻转）；
//   - 被拒 hello（未建立的会话）无任何生命周期事件；
//   - 钩子 nil（历史行为）不受影响（newTestApp 默认装配 api.HandleSessionEvent，
//     本文件显式覆盖为记录桩验证网关半边契约）。
package gateway_test

import (
	"context"
	"encoding/json"
	"strings"
	"sync"
	"testing"
	"time"

	"cn.worktool.open/server/internal/wire"
)

// sessionEventRecorder 线程安全记录 SessionEventHook 调用（online bool 序列）。
type sessionEventRecorder struct {
	mu    sync.Mutex
	calls []bool
}

func (r *sessionEventRecorder) hook(_ context.Context, _ string, online bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.calls = append(r.calls, online)
}

func (r *sessionEventRecorder) snapshot() []bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]bool, len(r.calls))
	copy(out, r.calls)
	return out
}

func countOnline(seq []bool) (on, off int) {
	for _, v := range seq {
		if v {
			on++
		} else {
			off++
		}
	}
	return on, off
}

// openV2SessionEvt 与 openV2Session 同形，但 hello meta.EventID 参数化（同一
// 设备多会话时 RememberInboundEvent 按 eventId 去重——固定值会撞车）。
func openV2SessionEvt(t *testing.T, a *testApp, m *deviceMaterial, eventID string) (*deviceClient, string) {
	t.Helper()
	wsURL, serverPub, _, _ := a.createSession(t, m, nil)
	c := dialV2(t, wsURL, m, serverPub, m.tokenHex, 1)
	hello := map[string]any{
		"type":            "hello",
		"deviceId":        m.deviceID,
		"tokenVersion":    int64(1),
		"lastEpoch":       int64(0),
		"lastReceivedSeq": int64(0),
		"capabilities": map[string]any{
			"clientVersion":  "test-0.1",
			"encryptTypeMax": 0,
			"commands":       []int{203, 204},
		},
	}
	c.mu.Lock()
	c.outSeq = 1 // hello 已消费 seq=1
	c.mu.Unlock()
	ts := time.Now().UTC().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	mac, err := wire.ComputeHMAC(c.tokenHex, "", eventID, 1, ts, nonce, wire.EmptyPayloadDigest)
	if err != nil {
		t.Fatal(err)
	}
	hello["meta"] = wire.FrameMeta{
		Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1,
		EventID: eventID, TokenVersion: 1,
	}
	raw, _ := json.Marshal(hello)
	c.send(raw)
	sessionID := wsURL[strings.LastIndex(wsURL, "/")+1:]
	c.readHelloAck(sessionID, 1)
	return c, sessionID
}

// TestSessionEventHookOnlineThenOffline：建立 → online 恰一次（连接保持期间
// 不重复）；客户端断开 → offline 恰一次；事件序列恰为 [true, false]。
func TestSessionEventHookOnlineThenOffline(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	rec := &sessionEventRecorder{}
	a.hub.SessionEventHook = rec.hook

	c, _ := openV2SessionEvt(t, a, m, wire.NewUUID())
	waitFor(t, 3*time.Second, func() (bool, string) {
		on, _ := countOnline(rec.snapshot())
		return on == 1, ""
	})
	// 连接保持期（会话已建立未关闭）不重复通知、无 offline。
	time.Sleep(100 * time.Millisecond)
	if on, off := countOnline(rec.snapshot()); on != 1 || off != 0 {
		t.Fatalf("已建立会话应仅 1 次上线通知: on=%d off=%d (%v)", on, off, rec.snapshot())
	}

	_ = c.conn.Close() // 客户端断开 → 读循环退出 → defer 真正关闭
	waitFor(t, 3*time.Second, func() (bool, string) {
		_, off := countOnline(rec.snapshot())
		return off == 1, ""
	})
	if seq := rec.snapshot(); len(seq) != 2 || !seq[0] || seq[1] {
		t.Fatalf("事件序列应恰为 [上线, 下线]: %v", seq)
	}
}

// TestSessionEventHookSupersessionSuppressesOffline：同设备新会话顶替旧会话——
// 旧会话被服务端关闭（会话行 closed）但**不出 offline**（设备仍在线）；新会话
// 断开后 offline 恰一次。抑重语义：重连=新上线事件正确，顶替不产生错序翻转。
func TestSessionEventHookSupersessionSuppressesOffline(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	rec := &sessionEventRecorder{}
	a.hub.SessionEventHook = rec.hook

	cA, sidA := openV2SessionEvt(t, a, m, wire.NewUUID())
	// 客户端 A 持续读：服务端顶替关闭（closeLocal 写 close 帧）需客户端读循环
	// 应答 close 握手，服务端 A 读循环才能感知并走 defer 清理。
	go func() {
		for {
			if _, _, err := cA.conn.ReadMessage(); err != nil {
				return
			}
		}
	}()
	waitFor(t, 3*time.Second, func() (bool, string) {
		on, _ := countOnline(rec.snapshot())
		return on == 1, ""
	})
	// 会话 B 顶替 A（注册临界区内 closeLocal(A)）：A 关闭不出 offline。
	cB, _ := openV2SessionEvt(t, a, m, wire.NewUUID())
	waitFor(t, 3*time.Second, func() (bool, string) {
		on, _ := countOnline(rec.snapshot())
		return on == 2, ""
	})
	// 等 A 的 serveV2 defer 完成清理（会话行 closed）——顶替关闭无 offline。
	waitFor(t, 3*time.Second, func() (bool, string) {
		row, ok, err := a.db.GetSession(context.Background(), sidA)
		if err != nil {
			return false, "查询会话 A: " + err.Error()
		}
		return ok && row.State == "closed", ""
	})
	if _, off := countOnline(rec.snapshot()); off != 0 {
		t.Fatalf("顶替关闭不应出下线通知（设备仍在线）: %v", rec.snapshot())
	}

	_ = cB.conn.Close() // 真正离线（无后继会话）
	waitFor(t, 3*time.Second, func() (bool, string) {
		_, off := countOnline(rec.snapshot())
		return off == 1, ""
	})
	on, off := countOnline(rec.snapshot())
	if on != 2 || off != 1 {
		t.Fatalf("最终事件应为 2 上线 + 1 下线: on=%d off=%d (%v)", on, off, rec.snapshot())
	}
}

// TestSessionEventHookUnestablishedNoEvents：hello 被拒（tokenVersion 失配 →
// 4404）的会话从未建立——无 online、无 offline（生命周期事件只属于建立成功的
// 会话）。
func TestSessionEventHookUnestablishedNoEvents(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	rec := &sessionEventRecorder{}
	a.hub.SessionEventHook = rec.hook

	wsURL, serverPub, _, _ := a.createSession(t, m, nil)
	c := dialV2(t, wsURL, m, serverPub, m.tokenHex, 1)
	ts := time.Now().UTC().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	mac, err := wire.ComputeHMAC(m.tokenHex, "", wire.NewUUID(), 1, ts, nonce, wire.EmptyPayloadDigest)
	if err != nil {
		t.Fatal(err)
	}
	hello := map[string]any{
		"type": "hello", "deviceId": m.deviceID,
		"tokenVersion": 2, // 服务端持 1 → 4404
		"lastEpoch":    0, "lastReceivedSeq": 0,
		"capabilities": map[string]any{"clientVersion": "test-0.1", "encryptTypeMax": 0, "commands": []int{203}},
		"meta": wire.FrameMeta{
			Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1,
			EventID: wire.NewUUID(), TokenVersion: 2,
		},
	}
	raw, _ := json.Marshal(hello)
	c.send(raw)
	c.expectClose(wire.CloseTokenVersion)

	time.Sleep(150 * time.Millisecond) // 拒帧后清理完成
	if seq := rec.snapshot(); len(seq) != 0 {
		t.Fatalf("未建立的会话不应产生任何生命周期事件: %v", seq)
	}
}

// TestSessionEventHookNilNoop：钩子 nil（历史行为）不影响会话建立/关闭
//（回归护栏：装配未接线时网关行为不变）。
func TestSessionEventHookNilNoop(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	a.hub.SessionEventHook = nil

	c, sid := openV2SessionEvt(t, a, m, wire.NewUUID())
	// 独审复核轮1：服务端 ack 写出先于注册表登记（v2.go 建立路径），立即断言是
	// TOCTOU 竞态（-count=15 可复现红）——改为有界等待登记完成。
	waitFor(t, 3*time.Second, func() (bool, string) { return a.hub.HasActiveSession(m.deviceID), "" })
	_ = c.conn.Close()
	waitFor(t, 3*time.Second, func() (bool, string) {
		row, ok, err := a.db.GetSession(context.Background(), sid)
		if err != nil {
			return false, err.Error()
		}
		return ok && row.State == "closed", ""
	})
}
