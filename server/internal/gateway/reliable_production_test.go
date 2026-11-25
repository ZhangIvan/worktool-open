package gateway_test

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// W11 Q2：生产可靠面（EnableProductionReliable）验证矩阵 V2-V6 + V1 行为半边。
// 身份唯一来源 = 协商配对断言（recovery_authority.realm / recovery_pairings）；
// 测试全部走回环 httptest 与 :memory: SQLite，无任何真实网段字面量。

type negotiatedBinding struct {
	Realm              string
	DeviceID           string
	PairingIncarnation string
	TokenVersion       int64
}

// pairNegotiated 完成一次真实配对；negotiate=true 时附 X-WorkTool-Recovery-Binding: 1，
// 断言响应携带 recoveryBinding；false 时断言不携带（普通配对行为不变）。
func (a *testApp) pairNegotiated(t *testing.T, deviceID string, negotiate bool) (*deviceMaterial, negotiatedBinding) {
	t.Helper()
	code, err := a.apiSrv.CreatePairingCode()
	if err != nil {
		t.Fatalf("签发配对码: %v", err)
	}
	edPub, edPriv, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	xPriv, xPub, err := wire.GenerateX25519()
	if err != nil {
		t.Fatal(err)
	}
	m := &deviceMaterial{deviceID: deviceID, edPriv: edPriv, edPubHex: toHex(edPub), xPrivHex: xPriv, xPubHex: xPub}
	body := map[string]string{
		"pairingCode":              code,
		"deviceId":                 m.deviceID,
		"deviceName":               "lab-prod-plane",
		"ed25519PublicKey":         m.edPubHex,
		"x25519EphemeralPublicKey": m.xPubHex,
	}
	raw, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	req, err := http.NewRequest("POST", a.httpSrv.URL+"/api/v2/pair", bytes.NewReader(raw))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	if negotiate {
		req.Header.Set("X-WorkTool-Recovery-Binding", "1")
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	buf := new(bytes.Buffer)
	_, _ = buf.ReadFrom(resp.Body)
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("pair = %d: %s", resp.StatusCode, buf.String())
	}
	var pr struct {
		DeviceID              string `json:"deviceId"`
		SessionID             string `json:"sessionId"`
		DeviceToken           string `json:"deviceToken"`
		TokenVersion          int64  `json:"tokenVersion"`
		ServerX25519PublicKey string `json:"serverX25519PublicKey"`
		RecoveryBinding       *struct {
			Realm              string `json:"realm"`
			DeviceID           string `json:"deviceId"`
			PairingIncarnation string `json:"pairingIncarnation"`
			TokenVersion       int64  `json:"tokenVersion"`
		} `json:"recoveryBinding"`
	}
	if err := json.Unmarshal(buf.Bytes(), &pr); err != nil {
		t.Fatal(err)
	}
	if negotiate && pr.RecoveryBinding == nil {
		t.Fatal("协商配对未返回 recoveryBinding")
	}
	if !negotiate && pr.RecoveryBinding != nil {
		t.Fatal("普通配对返回了 recoveryBinding（行为漂移）")
	}
	if pr.DeviceToken == "" || pr.TokenVersion != 1 || !wire.PublicKeyPattern.MatchString(pr.ServerX25519PublicKey) {
		t.Fatalf("pair 响应形状漂移: %+v", pr)
	}
	m.tokenHex = pr.DeviceToken
	m.sessionID = pr.SessionID
	binding := negotiatedBinding{TokenVersion: 1}
	if pr.RecoveryBinding != nil {
		binding = negotiatedBinding{
			Realm:              pr.RecoveryBinding.Realm,
			DeviceID:           pr.RecoveryBinding.DeviceID,
			PairingIncarnation: pr.RecoveryBinding.PairingIncarnation,
			TokenVersion:       pr.RecoveryBinding.TokenVersion,
		}
		if binding.Realm == "" || binding.PairingIncarnation == "" || binding.DeviceID != m.deviceID {
			t.Fatalf("recoveryBinding 形状漂移: %+v", binding)
		}
	}
	return m, binding
}

// repairNegotiated 同一 Ed25519 身份重配对（新配对码 + 新协商）：新 incarnation、
// 新 token；realm 不变（库级常量）。
func (a *testApp) repairNegotiated(t *testing.T, m *deviceMaterial) (*deviceMaterial, negotiatedBinding) {
	t.Helper()
	code, err := a.apiSrv.CreatePairingCode()
	if err != nil {
		t.Fatalf("签发配对码: %v", err)
	}
	xPriv, xPub, err := wire.GenerateX25519()
	if err != nil {
		t.Fatal(err)
	}
	next := &deviceMaterial{deviceID: m.deviceID, edPriv: m.edPriv, edPubHex: m.edPubHex, xPrivHex: xPriv, xPubHex: xPub}
	body := map[string]string{
		"pairingCode":              code,
		"deviceId":                 next.deviceID,
		"deviceName":               "lab-prod-plane",
		"ed25519PublicKey":         next.edPubHex,
		"x25519EphemeralPublicKey": next.xPubHex,
	}
	raw, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	req, err := http.NewRequest("POST", a.httpSrv.URL+"/api/v2/pair", bytes.NewReader(raw))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-WorkTool-Recovery-Binding", "1")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	buf := new(bytes.Buffer)
	_, _ = buf.ReadFrom(resp.Body)
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("re-pair = %d: %s", resp.StatusCode, buf.String())
	}
	var pr struct {
		DeviceID        string `json:"deviceId"`
		SessionID       string `json:"sessionId"`
		DeviceToken     string `json:"deviceToken"`
		RecoveryBinding *struct {
			Realm              string `json:"realm"`
			DeviceID           string `json:"deviceId"`
			PairingIncarnation string `json:"pairingIncarnation"`
			TokenVersion       int64  `json:"tokenVersion"`
		} `json:"recoveryBinding"`
	}
	if err := json.Unmarshal(buf.Bytes(), &pr); err != nil {
		t.Fatal(err)
	}
	if pr.RecoveryBinding == nil {
		t.Fatal("重配对未返回新 recoveryBinding")
	}
	next.tokenHex = pr.DeviceToken
	next.sessionID = pr.SessionID
	return next, negotiatedBinding{Realm: pr.RecoveryBinding.Realm, DeviceID: pr.RecoveryBinding.DeviceID,
		PairingIncarnation: pr.RecoveryBinding.PairingIncarnation, TokenVersion: pr.RecoveryBinding.TokenVersion}
}

// productionFixtureWithReports 以 reportsFor(app) 工厂在生产装配点注入报告处理器
// （默认 = api 既有事务感知 handler；V5 传入计数包装）。
func productionFixtureWithReports(t *testing.T, limits sqlite.ReliableLimits, reportsFor func(a *testApp) func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error)) (*testApp, *deviceMaterial, negotiatedBinding) {
	t.Helper()
	a := newTestApp(t)
	m, binding := a.pairNegotiated(t, "device-prod-0001", true)
	if err := a.hub.EnableProductionReliable(context.Background(), binding.Realm, limits, reportsFor(a)); err != nil {
		t.Fatalf("生产装配失败: %v", err)
	}
	return a, m, binding
}

func productionFixture(t *testing.T) (*testApp, *deviceMaterial, negotiatedBinding) {
	t.Helper()
	return productionFixtureWithReports(t, sqlite.DefaultReliableLimits(),
		func(a *testApp) func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error) {
			return a.apiSrv.HandleEventFrameItemsTx
		})
}

// openProductionSession 协商设备 hello（带可靠能力）→ 断言 ready 帧精确匹配
// scope==realm、incarnation==当前协商断言、会话凭据三元组。
func openProductionSession(t *testing.T, a *testApp, m *deviceMaterial, binding negotiatedBinding) (*deviceClient, string, wire.ReliableReady) {
	t.Helper()
	wsURL, serverPub, _, _ := a.createSession(t, m, nil)
	c := dialV2(t, wsURL, m, serverPub, m.tokenHex, 1)
	hello := map[string]any{
		"type":            "hello",
		"deviceId":        m.deviceID,
		"tokenVersion":    1,
		"lastEpoch":       0,
		"lastReceivedSeq": 0,
		"capabilities": map[string]any{
			"clientVersion":  "test-0.1",
			"encryptTypeMax": 2,
			"commands":       []int{203, 204},
			"reliableIngest": wire.ReliableProtocol,
		},
	}
	c.mu.Lock()
	c.outSeq = 1
	c.mu.Unlock()
	helloID := wire.NewUUID()
	ts := time.Now().UTC().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	mac, err := wire.ComputeHMAC(c.tokenHex, "", helloID, 1, ts, nonce, wire.EmptyPayloadDigest)
	if err != nil {
		t.Fatal(err)
	}
	hello["meta"] = wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1, EventID: helloID, TokenVersion: 1}
	raw, _ := json.Marshal(hello)
	c.send(raw)
	sessionID := wsURL[strings.LastIndex(wsURL, "/")+1:]
	c.readHelloAck(sessionID, 1)
	readyFrame := c.readFrame()
	if readyFrame.EncryptType != 2 {
		t.Fatal("生产 ready 必须使用协商加密")
	}
	var ready []wire.ReliableReady
	if err := json.Unmarshal(c.verifyServerFrame(readyFrame, sessionID), &ready); err != nil || len(ready) != 1 {
		t.Fatalf("ready 形状非法: %v", err)
	}
	r := ready[0]
	if r.Scope != binding.Realm || r.PairingIncarnation != binding.PairingIncarnation ||
		r.DeviceID != m.deviceID || r.TokenVersion != 1 || r.HelloEventID != helloID {
		t.Fatalf("ready 与协商断言/会话凭据不匹配: %+v binding=%+v", r, binding)
	}
	return c, sessionID, r
}

// productionEvent 为生产 scope/incarnation 参数化的可靠事件构造。
func productionEvent(t *testing.T, m *deviceMaterial, binding negotiatedBinding, command, purpose, payload string) wire.ReliableEvent {
	t.Helper()
	canonical, err := wire.ReliableCanonical([]byte(payload))
	if err != nil {
		t.Fatal(err)
	}
	digest, err := wire.PayloadDigest(0, canonical, "")
	if err != nil {
		t.Fatal(err)
	}
	socket := 2
	if purpose == "result" {
		socket = 3
	}
	return wire.ReliableEvent{Kind: "reliable_event", ReliableBinding: wire.ReliableBinding{
		Protocol: wire.ReliableProtocol, Scope: binding.Realm, PairingIncarnation: binding.PairingIncarnation,
		DeviceID: m.deviceID, TokenVersion: 1, LogicalEventID: wire.NewUUID(), CommandID: command,
		Purpose: purpose, SocketType: socket, APISend: 1, EncryptType: 2, CreatedAt: time.Now().UnixMilli(),
		PayloadDigest: digest}, Payload: canonical}
}

// expectNoMoreFrames 断言短窗内无更多服务端帧（用于「无 ready」语义）。
func expectNoMoreFrames(t *testing.T, c *deviceClient) {
	t.Helper()
	if err := c.conn.SetReadDeadline(time.Now().Add(1200 * time.Millisecond)); err != nil {
		t.Fatal(err)
	}
	if _, _, err := c.conn.ReadMessage(); err == nil {
		t.Fatal("意外收到额外帧（不应有 reliable ready）")
	}
	_ = c.conn.SetReadDeadline(time.Time{})
}

// ---- V1 行为半边：默认（未装配）时 hello 带可靠能力也不得出现 ready ----

func TestProductionReliableNotAssembledSendsNoReady(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t) // 普通配对；未调用任何 Enable*
	wsURL, serverPub, _, _ := a.createSession(t, m, nil)
	c := dialV2(t, wsURL, m, serverPub, m.tokenHex, 1)
	hello := map[string]any{
		"type": "hello", "deviceId": m.deviceID, "tokenVersion": 1,
		"capabilities": map[string]any{"clientVersion": "test-0.1", "encryptTypeMax": 2,
			"commands": []int{203, 204}, "reliableIngest": wire.ReliableProtocol},
	}
	c.mu.Lock()
	c.outSeq = 1
	c.mu.Unlock()
	helloID := wire.NewUUID()
	ts := time.Now().UTC().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	mac, _ := wire.ComputeHMAC(c.tokenHex, "", helloID, 1, ts, nonce, wire.EmptyPayloadDigest)
	hello["meta"] = wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1, EventID: helloID, TokenVersion: 1}
	raw, _ := json.Marshal(hello)
	c.send(raw)
	sessionID := wsURL[strings.LastIndex(wsURL, "/")+1:]
	c.readHelloAck(sessionID, 1) // 普通会话照常建立
	expectNoMoreFrames(t, c)
	if got := reliableCount(t, a, `SELECT count(*) FROM sqlite_master WHERE name LIKE 'reliable_%'`); got != "0" {
		t.Fatalf("未装配却打开了 reliable 命名空间: %s", got)
	}
}

// ---- V2：scope 验证（标签不能冒充已认证 realm） ----

func TestProductionReliableScopeValidation(t *testing.T) {
	ctx := context.Background()
	a := newTestApp(t)
	// 从未协商配对的库：无 recovery_authority ⇒ 拒启 fail-closed。
	if err := a.hub.EnableProductionReliable(ctx, strings.Repeat("a", 64), sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err == nil {
		t.Fatal("无权威库被放行")
	}
	m, binding := a.pairNegotiated(t, "device-prod-0001", true)
	wrong := strings.Repeat("b", 64)
	if wrong == binding.Realm {
		wrong = strings.Repeat("c", 64)
	}
	if err := a.hub.EnableProductionReliable(ctx, wrong, sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err == nil || !strings.Contains(err.Error(), "scope does not match") {
		t.Fatalf("错误 realm 未被拒: %v", err)
	}
	if err := a.hub.EnableProductionReliable(ctx, "worktool-prod-v1", sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err == nil {
		t.Fatal("自由标签被放行")
	}
	if err := a.hub.EnableProductionReliable(ctx, binding.Realm, sqlite.DefaultReliableLimits(), nil); err == nil {
		t.Fatal("nil 报告处理器被放行")
	}
	if err := a.hub.EnableProductionReliable(ctx, binding.Realm, sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err != nil {
		t.Fatal(err)
	}
	c, _, ready := openProductionSession(t, a, m, binding)
	_ = c
	if ready.Scope != binding.Realm {
		t.Fatalf("ready scope != realm: %+v", ready)
	}
}

func TestProductionReliablePartialAuthorityFailsClosed(t *testing.T) {
	ctx := context.Background()
	a := newTestApp(t)
	_, binding := a.pairNegotiated(t, "device-prod-0001", true)
	// 半 recovery schema（缺 recovery_pairings）⇒ error，不自动修复。
	if _, err := a.db.Exec(ctx, `DROP TABLE recovery_pairings`); err != nil {
		t.Fatal(err)
	}
	if err := a.hub.EnableProductionReliable(ctx, binding.Realm, sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err == nil {
		t.Fatal("半 recovery schema 被放行")
	}
	// pairing_owner 命名空间缺失（协商本应双写，缺一侧=库异常）⇒ error。
	b := newTestApp(t)
	_, bindingB := b.pairNegotiated(t, "device-prod-0002", true)
	for _, table := range []string{"pairing_owner_authority_v1", "pairing_owner_devices_v1", "pairing_owner_sessions_v1"} {
		if _, err := b.db.Exec(ctx, `DROP TABLE `+table); err != nil {
			t.Fatal(err)
		}
	}
	if err := b.hub.EnableProductionReliable(ctx, bindingB.Realm, sqlite.DefaultReliableLimits(), b.apiSrv.HandleEventFrameItemsTx); err == nil {
		t.Fatal("缺 pairing_owner 命名空间被放行")
	}
}

// ---- V3：身份围栏（遗留设备零装配；重配对漂移拒绝；换发围栏见 sqlite 层测试） ----

func TestProductionReliableLegacyDeviceNoIdentity(t *testing.T) {
	a, _, _ := productionFixture(t) // authority 已存在（device-prod-0001 协商）
	legacy, _ := a.pairNegotiated(t, "device-legacy-0009", false)
	wsURL, serverPub, _, _ := a.createSession(t, legacy, nil)
	c := dialV2(t, wsURL, legacy, serverPub, legacy.tokenHex, 1)
	hello := map[string]any{
		"type": "hello", "deviceId": legacy.deviceID, "tokenVersion": 1,
		"capabilities": map[string]any{"clientVersion": "test-0.1", "encryptTypeMax": 2,
			"commands": []int{203, 204}, "reliableIngest": wire.ReliableProtocol},
	}
	c.mu.Lock()
	c.outSeq = 1
	c.mu.Unlock()
	helloID := wire.NewUUID()
	ts := time.Now().UTC().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	mac, _ := wire.ComputeHMAC(c.tokenHex, "", helloID, 1, ts, nonce, wire.EmptyPayloadDigest)
	hello["meta"] = wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1, EventID: helloID, TokenVersion: 1}
	raw, _ := json.Marshal(hello)
	c.send(raw)
	sessionID := wsURL[strings.LastIndex(wsURL, "/")+1:]
	c.readHelloAck(sessionID, 1) // 未协商设备按普通会话继续
	expectNoMoreFrames(t, c)     // 无 ready（遗留设备不得因 enable 获得身份）
}

func TestProductionReliableRePairRotatesIncarnationAndFencesOld(t *testing.T) {
	a, m, first := productionFixture(t)
	c1, _, ready1 := openProductionSession(t, a, m, first)
	_ = c1
	// 同一身份重配对（协商）：realm 不变、incarnation 更新。
	m2, second := a.repairNegotiated(t, m)
	if second.Realm != first.Realm || second.PairingIncarnation == first.PairingIncarnation {
		t.Fatalf("重配对身份链异常: %+v vs %+v", first, second)
	}
	c2, sid2, ready2 := openProductionSession(t, a, m2, second)
	if ready2.PairingIncarnation != second.PairingIncarnation || ready2.PairingIncarnation == ready1.PairingIncarnation {
		t.Fatalf("重配对后 ready 未携带新 incarnation: %+v", ready2)
	}
	// 旧 incarnation 事件被 handleReliableFrame 既有 binding mismatch 路径拒绝。
	stale := productionEvent(t, m2, negotiatedBinding{Realm: first.Realm, PairingIncarnation: first.PairingIncarnation}, "", "report", `[{"type":301,"message":"stale incarnation"}]`)
	sendReliable(t, c2, sid2, stale, false)
	_ = c2.conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, _, err := c2.conn.ReadMessage(); err == nil {
		t.Fatal("旧 incarnation 事件被接纳")
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "0" {
		t.Fatalf("漂移事件入库: %s", got)
	}
}

// ---- V4：重连稳定 + 装配互斥 + 并发（-race 由整包 -race 运行覆盖） ----

func TestProductionReliableReconnectStableIncarnation(t *testing.T) {
	a, m, binding := productionFixture(t)
	c1, _, r1 := openProductionSession(t, a, m, binding)
	c1.conn.Close()
	c2, _, r2 := openProductionSession(t, a, m, binding)
	_ = c2
	if r1.PairingIncarnation != r2.PairingIncarnation || r1.Scope != r2.Scope {
		t.Fatalf("同配对重连身份不稳定: %+v vs %+v", r1, r2)
	}
}

func TestProductionReliableAssemblyMutuallyExclusive(t *testing.T) {
	ctx := context.Background()
	a, m, binding := productionFixture(t)
	if err := a.hub.EnableSyntheticReliableIngest(ctx, "synthetic-gateway", map[string]string{m.deviceID: "x"}, sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err == nil {
		t.Fatal("生产装配后再开合成被放行")
	}
	if err := a.hub.EnableProductionReliable(ctx, binding.Realm, sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err == nil {
		t.Fatal("二次生产装配被放行")
	}
	// 反向：先合成后生产同样互斥（同一 h.reliable 槽位）。
	b := newTestApp(t)
	mb, bindingB := b.pairNegotiated(t, "device-prod-0003", true)
	if err := b.hub.EnableSyntheticReliableIngest(ctx, "synthetic-gateway", map[string]string{mb.deviceID: "synthetic-incarnation"}, sqlite.DefaultReliableLimits(), b.apiSrv.HandleEventFrameItemsTx); err != nil {
		t.Fatal(err)
	}
	if err := b.hub.EnableProductionReliable(ctx, bindingB.Realm, sqlite.DefaultReliableLimits(), b.apiSrv.HandleEventFrameItemsTx); err == nil {
		t.Fatal("合成装配后再开生产被放行")
	}
}

func TestProductionReliableConcurrentHelloAndWorker(t *testing.T) {
	ctx := context.Background()
	a := newTestApp(t)
	const devices = 4
	materials := make([]*deviceMaterial, 0, devices)
	bindings := make([]negotiatedBinding, 0, devices)
	for i := 0; i < devices; i++ {
		m, binding := a.pairNegotiated(t, fmt.Sprintf("device-prod-race-%02d", i), true)
		materials = append(materials, m)
		bindings = append(bindings, binding)
	}
	if err := a.hub.EnableProductionReliable(ctx, bindings[0].Realm, sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err != nil {
		t.Fatal(err)
	}
	// 先逐设备接纳一条记录（ready→接纳，PENDING）。
	for i := range materials {
		c, sid, _ := openProductionSession(t, a, materials[i], bindings[i])
		e := productionEvent(t, materials[i], bindings[i], "", "report", fmt.Sprintf(`[{"type":301,"message":"race-%d"}]`, i))
		sendReliable(t, c, sid, e, true)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1 WHERE state='PENDING'`); got != fmt.Sprint(devices) {
		t.Fatalf("并发前置接纳数不符: %s", got)
	}
	// 并发阶段：每设备重连 hello + 双 worker 并发批处理。
	var wg sync.WaitGroup
	helloErr := make(chan error, devices)
	for i := range materials {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			func() {
				defer func() {
					if r := recover(); r != nil {
						helloErr <- fmt.Errorf("hello goroutine panic: %v", r)
					}
				}()
				c, _, _ := openProductionSession(t, a, materials[i], bindings[i])
				time.Sleep(50 * time.Millisecond)
				_ = c.conn.Close()
			}()
		}(i)
	}
	deadline := time.Now().Add(8 * time.Second)
	for w := 0; w < 2; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for time.Now().Before(deadline) {
				_, _ = a.hub.ProcessReliableBatch(ctx, 8)
				time.Sleep(20 * time.Millisecond)
			}
		}()
	}
	wg.Wait()
	close(helloErr)
	for err := range helloErr {
		t.Error(err)
	}
	// 全部记录最终 DONE（重连不丢身份，处理屏障收敛）。
	settle := time.Now().Add(5 * time.Second)
	for {
		if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1 WHERE state='DONE'`); got == fmt.Sprint(devices) {
			break
		}
		if time.Now().After(settle) {
			t.Fatalf("并发处理后未全部 DONE: state=%s", reliableCount(t, a, `SELECT group_concat(state) FROM reliable_inbox_v1`))
		}
		time.Sleep(50 * time.Millisecond)
		_, _ = a.hub.ProcessReliableBatch(ctx, 8)
	}
}

// ---- V5：真实消费者端到端（ready→接纳持久→worker→reports 真处理器→audit/outbox；result 走 Pipeline） ----

func TestProductionReliableRealConsumerEndToEnd(t *testing.T) {
	ctx := context.Background()
	var calls int32
	var a *testApp
	var m *deviceMaterial
	var binding negotiatedBinding
	counting := func(ctx context.Context, tx *sql.Tx, deviceID, commandID string, list json.RawMessage) (int, error) {
		atomic.AddInt32(&calls, 1)
		return a.apiSrv.HandleEventFrameItemsTx(ctx, tx, deviceID, commandID, list)
	}
	a, m, binding = productionFixtureWithReports(t, sqlite.DefaultReliableLimits(), func(app *testApp) func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error) {
		return counting
	})

	// 三态之一：ready 已发、尚无事件 ⇒ 零记录（ready≠接纳）。
	c, sid, _ := openProductionSession(t, a, m, binding)
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "0" {
		t.Fatalf("ready 后不应有记录: %s", got)
	}
	// report：101/301/302/904 混合载荷。
	e := productionEvent(t, m, binding, "", "report", `[{"type":101},{"type":301,"message":"prod report"},{"type":302,"message":"prod log"},{"type":904,"content":"prod observation"}]`)
	sendReliable(t, c, sid, e, true)
	// 三态之二：已接纳（ACK）= PENDING，非 DONE（接纳≠DONE）。
	if got := reliableCount(t, a, `SELECT state FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID); got != "PENDING" {
		t.Fatalf("ACK 后应为 PENDING: %s", got)
	}
	if n, err := a.hub.ProcessReliableBatch(ctx, 4); n != 1 || err != nil {
		t.Fatalf("report 处理 n=%d err=%v", n, err)
	}
	if got := atomic.LoadInt32(&calls); got != 1 {
		t.Fatalf("reports 真处理器未被调用: %d", got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM audit_log WHERE kind='reliable_recovery_observation'`); got != "1" {
		t.Fatalf("904 观察未落审计: %s", got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM audit_log WHERE kind='report'`); got != "1" {
		t.Fatalf("101 审计缺失: %s", got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM audit_log WHERE kind='device_log'`); got != "2" {
		t.Fatalf("301/302 审计缺失: %s", got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM outbox WHERE kind IN ('report','device_log')`); got != "3" {
		t.Fatalf("101/301/302 outbox 缺失: %s", got)
	}
	// 三态之三：处理完成 = DONE（DONE≠投递）。
	if got := reliableCount(t, a, `SELECT state FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID); got != "DONE" {
		t.Fatalf("处理后应为 DONE: %s", got)
	}

	// result：提交 203 → 可靠派发 → 可靠 result 事件 → Pipeline.HandleReliableResultTx。
	res, err := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: 203,
		Payload: `{"type":203,"targetRoom":"prod-plane-room","receivedContent":"e2e"}`})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = a.hub.DispatchQueued(ctx, m.deviceID); err != nil {
		t.Fatal(err)
	}
	c.verifyServerFrame(c.readFrame(), sid)
	result := productionEvent(t, m, binding, res.CommandID, "result", `[{"type":203,"errorCode":0,"timeCost":9,"successList":["prod-plane-room"],"failList":[]}]`)
	sendReliable(t, c, sid, result, true)
	if got := reliableCount(t, a, `SELECT state FROM reliable_inbox_v1 WHERE event_id=?`, result.LogicalEventID); got != "PENDING" {
		t.Fatalf("result ACK 后应为 PENDING: %s", got)
	}
	if n, err := a.hub.ProcessReliableBatch(ctx, 4); n != 1 || err != nil {
		t.Fatalf("result 处理 n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, res.CommandID); got != "succeeded" {
		t.Fatalf("result 未走 Pipeline: %s", got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM outbox WHERE command_id=?`, res.CommandID); got != "1" {
		t.Fatalf("result 回调缺失: %s", got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_result_v1`); got != "1" {
		t.Fatalf("reliable_result_v1 缺失: %s", got)
	}
}

// ---- V6：处理屏障语义（幂等 ACK / 退避 / HELD / 毒丸 fail-stop / 归属漂移复验） ----

func TestProductionReliableDuplicateAdmissionIdempotent(t *testing.T) {
	a, m, binding := productionFixture(t)
	c, sid, _ := openProductionSession(t, a, m, binding)
	e := productionEvent(t, m, binding, "", "report", `[{"type":301,"message":"idempotent"}]`)
	first := sendReliable(t, c, sid, e, true)
	second := sendReliable(t, c, sid, e, true) // 同 LogicalEventID 重投
	if first == "" || second != first {
		t.Fatalf("幂等 ACK 不一致: %q vs %q", first, second)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "1" {
		t.Fatalf("重复事件入库: %s", got)
	}
}

func TestProductionReliableBackoffThenHeld(t *testing.T) {
	ctx := context.Background()
	limits := sqlite.DefaultReliableLimits()
	limits.MaxAttempts = 2
	a, m, binding := productionFixtureWithReports(t, limits,
		func(a *testApp) func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error) {
			return a.apiSrv.HandleEventFrameItemsTx
		})
	c, sid, _ := openProductionSession(t, a, m, binding)
	e := productionEvent(t, m, binding, "", "report", `[{"type":301,"message":"held"}]`)
	sendReliable(t, c, sid, e, true)
	if _, err := a.db.Exec(ctx, `CREATE TRIGGER reliable_prod_abort BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT,'synthetic fault'); END`); err != nil {
		t.Fatal(err)
	}
	if n, err := a.hub.ProcessReliableBatch(ctx, 1); n != 1 || err == nil {
		t.Fatalf("首失败应退避 n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT attempts||':'||state FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID); got != "1:PENDING" {
		t.Fatalf("退避态不符: %s", got)
	}
	a.hub.SetNow(func() time.Time { return time.Now().Add(3 * time.Second) })
	if n, err := a.hub.ProcessReliableBatch(ctx, 1); n != 1 || err == nil {
		t.Fatalf("次失败应 HELD n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT attempts||':'||state FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID); got != "2:HELD" {
		t.Fatalf("HELD 态不符: %s", got)
	}
	if _, err := a.db.Exec(ctx, `DROP TRIGGER reliable_prod_abort`); err != nil {
		t.Fatal(err)
	}
	// HELD 不自动重试（无自动重放/恢复）。
	if n, err := a.hub.ProcessReliableBatch(ctx, 4); n != 0 || err != nil {
		t.Fatalf("HELD 被自动重试 n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1 WHERE event_id=? AND state='HELD'`, e.LogicalEventID); got != "1" {
		t.Fatal("HELD 记录被删除或改写")
	}
}

func TestProductionReliablePoisonStopsFurtherRecords(t *testing.T) {
	ctx := context.Background()
	a, m, binding := productionFixture(t)
	c, sid, _ := openProductionSession(t, a, m, binding)
	good := productionEvent(t, m, binding, "", "report", `[{"type":301,"message":"before poison"}]`)
	sendReliable(t, c, sid, good, true)
	// 毒丸：Admit 提交期不确定性（deferred FK 违例在 COMMIT 时爆）→ owner 挂起。
	if _, err := a.db.Exec(ctx, `PRAGMA foreign_keys=ON; CREATE TABLE synthetic_parent(id INTEGER PRIMARY KEY); CREATE TABLE synthetic_child(id INTEGER REFERENCES synthetic_parent(id) DEFERRABLE INITIALLY DEFERRED); CREATE TRIGGER synthetic_prod_commit AFTER INSERT ON reliable_inbox_v1 BEGIN INSERT INTO synthetic_child(id) VALUES(123); END;`); err != nil {
		t.Fatal(err)
	}
	poison := productionEvent(t, m, binding, "", "report", `[{"type":301,"message":"poison admission"}]`)
	sendReliable(t, c, sid, poison, false)
	_ = c.conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, _, err := c.conn.ReadMessage(); err == nil {
		t.Fatal("不确定提交回了 ACK")
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "1" {
		t.Fatalf("毒丸 admission 入库: %s", got)
	}
	_, err := a.hub.ProcessReliableBatch(ctx, 4)
	if err == nil || !strings.Contains(err.Error(), "reopen required") {
		t.Fatalf("毒丸后应返回 reopen required: %v", err)
	}
	// 后续记录不处理（good 仍 PENDING，不删不改）。
	if got := reliableCount(t, a, `SELECT state FROM reliable_inbox_v1 WHERE event_id=?`, good.LogicalEventID); got != "PENDING" {
		t.Fatalf("毒丸后记录被处理: %s", got)
	}
	if _, err := a.hub.ProcessReliableBatch(ctx, 4); err == nil || !strings.Contains(err.Error(), "reopen required") {
		t.Fatalf("毒丸语义未持续: %v", err)
	}
}

func TestProductionReliableRetainedIncarnationDriftHeld(t *testing.T) {
	ctx := context.Background()
	limits := sqlite.DefaultReliableLimits()
	limits.MaxAttempts = 2
	a, m, binding := productionFixtureWithReports(t, limits,
		func(a *testApp) func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error) {
			return a.apiSrv.HandleEventFrameItemsTx
		})
	c, sid, _ := openProductionSession(t, a, m, binding)
	e := productionEvent(t, m, binding, "", "report", `[{"type":301,"message":"retained drift"}]`)
	sendReliable(t, c, sid, e, true)
	c.conn.Close()
	// 重配对：库内 incarnation 换新 ⇒ 留存记录归属复验失败（解析器按当前库复验）。
	_, second := a.repairNegotiated(t, m)
	if second.PairingIncarnation == binding.PairingIncarnation {
		t.Fatal("重配对未换 incarnation")
	}
	if n, err := a.hub.ProcessReliableBatch(ctx, 1); n != 1 || err == nil || !strings.Contains(err.Error(), "retained event scope is no longer configured") {
		t.Fatalf("归属漂移应走既有拒绝路径 n=%d err=%v", n, err)
	}
	a.hub.SetNow(func() time.Time { return time.Now().Add(3 * time.Second) })
	if n, err := a.hub.ProcessReliableBatch(ctx, 1); n != 1 || err == nil {
		t.Fatalf("漂移复验二次失败应 HELD n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT state FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID); got != "HELD" {
		t.Fatalf("漂移记录未 HELD（不得删除/重放）: %s", got)
	}
}
