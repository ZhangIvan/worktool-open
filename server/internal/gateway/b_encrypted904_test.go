package gateway_test

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"github.com/gorilla/websocket"
)

// B 包加密 904 双向链（Go 侧，桥模式）：与 Kotlin 侧共享同一**活协商会话**。
// 本测试建立真实 v2 加密会话（encryptTypeMax=2，GCM 密钥经 X25519(设备临时私钥,
// 服务端临时公钥)+HKDF(salt=sessionId) 双端同构派生），把服务端实际产生的加密
// 下行原字节（hello_ack 确认帧 + dispatch + 904 请求，dispatch/904 encryptType=2）
// 导出到桥目录；等待 Kotlin（真实 SessionCrypto 派生 + DeviceSessionLoop 会话入口）
// 写回其**实际生成的加密 904 回报原字节**，然后在**同一会话连接**上原字节回放——
// 服务端按生产路径验签（密文 digest HMAC）→ GCM 解密 → 904 归属门 → 调度器，
// 隔离 DB 读回语义。时序纪律：Kotlin 就绪信号（150s 预算，会话建立前轮询）后
// 才建立会话；回报等待预算 40s（服务端 45s 会话读时限之内，等待期不发帧——
// 心跳与 Kotlin 帧共享出向 seq 严格递增序列）；心跳仅在回报到达后用于补齐
// seq=2..K-1。任一超时即明确失败，不放宽任何生产时间窗。
//
// 负例（均在本测试内、生产校验全开）：
//   - N3 跨设备条目：真会话密钥加密、合法外层，entries 指向设备 B 的命令 →
//     归属门拒绝（ErrResultSourceTarget），B 零持久副作用，连接不关闭；
//   - N2 错误会话：同 token 新协商会话（新服务端临时密钥对 → 会话密钥必然不同）
//     回放 Kotlin 原字节 → HMAC/seq 通过、GCM 解密失败 → 4400 拒绝关闭；
//   - N1 错误密钥：合法外层 HMAC + 错误密钥密文（另一合成私钥派生）→ GCM 认证
//     失败 → 4400 拒绝关闭。
//
// 显式合成构造（N1/N3 的密文）仅用于负例；主链正例证据帧是 Kotlin 原字节，
// 不重排不重签。仅合成身份与密钥。
func TestBEncrypted904Bridge(t *testing.T) {
	bridge := os.Getenv("WT_B_BRIDGE_DIR")
	if bridge == "" {
		t.Skip("requires B bridge directory")
	}
	if st, err := os.Stat(bridge); err != nil || !st.IsDir() {
		t.Fatalf("bridge 目录不可用: %s err=%v", bridge, err)
	}
	if strings.Contains(bridge, "..") {
		t.Fatalf("bridge 目录禁止包含 ..: %s", bridge)
	}
	// 桥文件名白名单（常量）；读取/写入均经此校验。
	bBridgeName := func(name string) string {
		t.Helper()
		if name == "" || strings.ContainsAny(name, `/\`) || strings.Contains(name, "..") {
			t.Fatalf("非法桥文件名: %q", name)
		}
		return filepath.Join(bridge, name)
	}
	writeBridge := func(name string, b []byte) {
		t.Helper()
		f, err := os.OpenFile(bBridgeName(name), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			t.Fatal(err)
		}
		_, err = f.Write(b)
		ce := f.Close()
		if err != nil || ce != nil {
			t.Fatal(err, ce)
		}
	}

	a := newTestApp(t)
	ctx := context.Background()
	// 503 持久回执门按生产形态启用（dispatch 注入 queryReceiptVersion=1）。
	q, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = a.apiSrv.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	m := a.pairDevice(t)
	// 设备 B（跨设备负例）与 B 的 running 命令。
	devB := pairDeviceAs(t, a, "device-b-enc904")
	cmdB := wire.NewUUID()
	insertAttributionCommand(t, a, devB.deviceID, cmdB, "running", 1)
	// 执行项 + 触发项（同 P1 场景）。
	submitted, e := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: 503, Payload: `{"type":503}`})
	if e != nil {
		t.Fatal(e)
	}
	unknownID := wire.NewUUID()
	if e = a.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: unknownID, Target: m.deviceID, CommandType: 503, Payload: `{"type":503}`, State: "execution_unknown", CreatedAt: time.Now().UTC()}); e != nil {
		t.Fatal(e)
	}
	if pending, e := a.db.PendingUnknownRisk(ctx); e != nil || len(pending) == 0 {
		t.Fatal("904 trigger condition not real", pending, e)
	}

	// Kotlin 就绪信号（编排先启动 Kotlin；其 JVM 运行后写 kotlin-ready）——
	// 见信号才建立会话，使 45s 会话读时限只覆盖秒级桥往返。预算 150s 覆盖
	// gradle 测试进程冷启动；超时=明确失败。
	readyDeadline := time.Now().Add(150 * time.Second)
	for time.Now().Before(readyDeadline) {
		if _, err := os.Stat(bBridgeName("kotlin-ready")); err == nil {
			break
		}
		time.Sleep(300 * time.Millisecond)
	}
	if _, err := os.Stat(bBridgeName("kotlin-ready")); err != nil {
		t.Fatal("Kotlin 就绪信号超时（120s）")
	}

	// 加密协商会话（encryptTypeMax=2）。
	wsURL, serverPub, _, _ := a.createSession(t, m, nil)
	c := dialV2(t, wsURL, m, serverPub, m.tokenHex, 1)
	helloID := wire.NewUUID()
	ts := time.Now().UTC().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	mac, e := wire.ComputeHMAC(m.tokenHex, "", helloID, 1, ts, nonce, wire.EmptyPayloadDigest)
	if e != nil {
		t.Fatal(e)
	}
	c.mu.Lock()
	c.outSeq = 1
	c.mu.Unlock()
	c.send(testJSON(map[string]any{
		"type": "hello", "deviceId": m.deviceID, "tokenVersion": int64(1),
		"lastEpoch": int64(0), "lastReceivedSeq": int64(0),
		"capabilities": map[string]any{"clientVersion": "b-enc904", "encryptTypeMax": 2, "commands": []int{503}},
		"meta":        wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1, EventID: helloID, TokenVersion: 1},
	}))
	sid := wsURL[strings.LastIndex(wsURL, "/")+1:]

	readRaw := func() []byte {
		t.Helper()
		_ = c.conn.SetReadDeadline(time.Now().Add(5 * time.Second))
		mt, data, err := c.conn.ReadMessage()
		if err != nil {
			t.Fatalf("读帧失败: %v", err)
		}
		if mt != 1 {
			t.Fatalf("非文本帧 %d", mt)
		}
		return data
	}
	// hello_ack：加密协商的确认帧（无 list，明文）。
	rawAck := readRaw()
	var ack wire.HelloAck
	if e = json.Unmarshal(rawAck, &ack); e != nil || ack.Type != "hello_ack" {
		t.Fatalf("hello_ack: %v (%s)", e, rawAck)
	}
	// 收集加密 dispatch 与加密 904 请求原字节（识别走真实验签+解密）。
	var rawDispatch, raw904 []byte
	var dispatchEpoch int64
	for i := 0; i < 8 && (rawDispatch == nil || raw904 == nil); i++ {
		data := readRaw()
		env, err := wire.DecodeEnvelope(data)
		if err != nil {
			t.Fatalf("帧解析: %v", err)
		}
		meta, err := env.V2Meta()
		if err != nil {
			t.Fatal(err)
		}
		if env.EncryptType != 2 {
			continue
		}
		plain := c.verifyServerFrame(env, sid) // 验签（密文 digest）+GCM 解密
		if strings.Contains(string(plain), `"journal_replay"`) {
			raw904 = data
			continue
		}
		if meta.CommandID == submitted.CommandID && rawDispatch == nil {
			rawDispatch = data
			var items []struct {
				Type  int   `json:"type"`
				Epoch int64 `json:"epoch"`
			}
			if e = json.Unmarshal(plain, &items); e != nil || len(items) != 1 || items[0].Type != 503 {
				t.Fatalf("加密 dispatch 载荷: %v (%s)", e, plain)
			}
			dispatchEpoch = items[0].Epoch
		}
	}
	if rawDispatch == nil || raw904 == nil {
		t.Fatalf("未捕获加密 dispatch/904: dispatch=%v 904=%v", rawDispatch != nil, raw904 != nil)
	}

	// 桥导出：上下文（含合成设备 X25519 私钥——仅合成身份材料）+ 三帧原字节。
	ctxJSON, _ := json.Marshal(map[string]any{
		"tokenHex": m.tokenHex, "deviceId": m.deviceID,
		"xPrivHex": m.xPrivHex, "serverPubHex": serverPub, "sessionId": sid,
		"commandId": submitted.CommandID, "epoch": dispatchEpoch, "unknownId": unknownID,
	})
	writeBridge("context.json", ctxJSON)
	writeBridge("00-helloack.frame", rawAck)
	writeBridge("01-dispatch.frame", rawDispatch)
	writeBridge("02-904.frame", raw904)

	// 等待 Kotlin 加密回报原字节。等待期不发心跳：心跳与 Kotlin 帧共享出向 seq
	// 严格递增序列（Kotlin sequencer 独立计数，心跳会使帧 seq 与服务端期望错位）
	// ——Kotlin 侧已在轮询等待（编排先启动），响应为秒级；预算 40s（服务端 45s
	// 会话读时限之内），超时=明确失败，不放宽任何时间窗。
	var up []byte
	deadline := time.Now().Add(40 * time.Second)
	for time.Now().Before(deadline) {
		if b, err := os.ReadFile(bBridgeName("03-up-904.frame")); err == nil && len(b) > 0 {
			up = b
			break
		}
		time.Sleep(300 * time.Millisecond)
	}
	if up == nil {
		t.Fatal("Kotlin 加密 904 回报超时（40s 预算，未放宽生产时间窗）")
	}
	// 回报帧形态自检（不替代服务端判定）：encryptType=2 且携带 encryptedList。
	var probeEnv struct {
		EncryptType   int    `json:"encryptType"`
		EncryptedList string `json:"encryptedList"`
	}
	if err := json.Unmarshal(up, &probeEnv); err != nil || probeEnv.EncryptType != 2 || probeEnv.EncryptedList == "" {
		t.Fatalf("Kotlin 回报非加密形态: err=%v type=%d encLen=%d", err, probeEnv.EncryptType, len(probeEnv.EncryptedList))
	}
	var probeMeta struct {
		Meta struct {
			Seq int64 `json:"seq"`
		} `json:"meta"`
	}
	if err := json.Unmarshal(up, &probeMeta); err != nil {
		t.Fatal(err)
	}
	// seq 桥接：Kotlin 帧 seq 由其内部 sequencer 分配（hello=1，其后 2..K-1 为其
	// 自身出向帧，未经过本连接）；以合法心跳在本连接补齐 seq=2..K-1 后原字节
	// 回放（服务端严格 +1 校验按生产逻辑通过）。
	for seq := int64(2); seq < probeMeta.Meta.Seq; seq++ {
		c.send(c.buildFrame(wire.SocketHeartbeat, nil, "", nil))
	}
	c.send(up)
	c.mu.Lock()
	c.outSeq = probeMeta.Meta.Seq
	c.mu.Unlock()
	c.settleInbound(t, a)

	count := func(query string, args ...any) string { return reliableCount(t, a, query, args...) }
	// 主链语义：started 启动证据 dispatched→running；无终态/回调；触发项不虚报。
	if got := count(`SELECT state FROM commands WHERE command_id=?`, submitted.CommandID); got != "running" {
		t.Errorf("加密返程启动证据: 期望 running 实际 %s", got)
	}
	if got := count(`SELECT ifnull(terminal_state,'') FROM commands WHERE command_id=?`, submitted.CommandID); got != "" {
		t.Errorf("904 摘要不得产生终态: %s", got)
	}
	if got := count(`SELECT count(*) FROM outbox WHERE command_id=?`, submitted.CommandID); got != "0" {
		t.Errorf("904 摘要不得产生回调: %s", got)
	}
	if got := count(`SELECT state FROM commands WHERE command_id=?`, unknownID); got != "execution_unknown" {
		t.Errorf("触发项不得被摘要虚报: %s", got)
	}

	// N3 跨设备条目（真会话密钥加密、合法外层；显式合成负例构造）→ 归属门拒绝。
	key := c.sessionKey(sid)
	bAudits := count(`SELECT count(*) FROM audit_log WHERE subject=?`, cmdB)
	c.send(buildSealed904Frame(t, c, key, journalEntry(cmdB, 1, true, "success")))
	c.settleInbound(t, a)
	if got := count(`SELECT state FROM commands WHERE command_id=?`, cmdB); got != "running" {
		t.Errorf("N3 跨设备条目改变了 B 的命令: %s", got)
	}
	if got := count(`SELECT count(*) FROM audit_log WHERE subject=?`, cmdB); got != bAudits {
		t.Errorf("N3 在 B 命令上新增审计: before=%s after=%s", bAudits, got)
	}
	if got := count(`SELECT count(*) FROM outbox WHERE command_id=?`, cmdB); got != "0" {
		t.Errorf("N3 产生 B 回调: %s", got)
	}
	if got := count(`SELECT state FROM commands WHERE command_id=?`, submitted.CommandID); got != "running" {
		t.Errorf("N3 影响了主命令: %s", got)
	}

	// N2 错误会话：同 token 新协商（新服务端临时密钥）→ Kotlin 原字节密文在新会话
	// 密钥下 GCM 必失败（密文绑定协商会话）。
	wsURL2, serverPub2, _, _ := a.createSession(t, m, nil)
	c2 := dialV2(t, wsURL2, m, serverPub2, m.tokenHex, 1)
	helloID2 := wire.NewUUID()
	ts2 := time.Now().UTC().UnixMilli()
	nonce2, _ := wire.RandomHex(16)
	mac2, e := wire.ComputeHMAC(m.tokenHex, "", helloID2, 1, ts2, nonce2, wire.EmptyPayloadDigest)
	if e != nil {
		t.Fatal(e)
	}
	c2.mu.Lock()
	c2.outSeq = 1
	c2.mu.Unlock()
	c2.send(testJSON(map[string]any{
		"type": "hello", "deviceId": m.deviceID, "tokenVersion": int64(1),
		"lastEpoch": int64(0), "lastReceivedSeq": int64(0),
		"capabilities": map[string]any{"clientVersion": "b-enc904-n2", "encryptTypeMax": 2, "commands": []int{503}},
		"meta":        wire.FrameMeta{Ver: 2, Ts: ts2, Nonce: nonce2, HMAC: mac2, Seq: 1, EventID: helloID2, TokenVersion: 1},
	}))
	sid2 := wsURL2[strings.LastIndex(wsURL2, "/")+1:]
	c2.readHelloAck(sid2, 1)
	waitFor(t, 3*time.Second, func() (bool, string) { return a.hub.HasActiveSession(m.deviceID), "" })
	// 会话 2 上服务端也会重发 dispatch（重连恢复，加密）——hello_ack 后以合法
	// 心跳推进出向 seq 至 Kotlin 帧 seq-1，再原字节回放。
	for seq := int64(2); seq < probeMeta.Meta.Seq; seq++ {
		c2.send(c2.buildFrame(wire.SocketHeartbeat, nil, "", nil))
	}
	c2.send(up)
	bExpectCloseLoop(t, c2, wire.CloseFrameInvalid)
	if got := count(`SELECT state FROM commands WHERE command_id=?`, submitted.CommandID); got != "running" {
		t.Errorf("N2 改变了主命令状态: %s", got)
	}

	// N1 错误密钥：另一合成私钥派生的密钥加密密文（合法外层 HMAC）→ GCM 认证失败。
	wrongPriv, _, err := wire.GenerateX25519()
	if err != nil {
		t.Fatal(err)
	}
	wsURL3, serverPub3, _, _ := a.createSession(t, m, nil)
	c3 := dialV2(t, wsURL3, m, serverPub3, m.tokenHex, 1)
	helloID3 := wire.NewUUID()
	ts3 := time.Now().UTC().UnixMilli()
	nonce3, _ := wire.RandomHex(16)
	mac3, e := wire.ComputeHMAC(m.tokenHex, "", helloID3, 1, ts3, nonce3, wire.EmptyPayloadDigest)
	if e != nil {
		t.Fatal(e)
	}
	c3.mu.Lock()
	c3.outSeq = 1
	c3.mu.Unlock()
	c3.send(testJSON(map[string]any{
		"type": "hello", "deviceId": m.deviceID, "tokenVersion": int64(1),
		"lastEpoch": int64(0), "lastReceivedSeq": int64(0),
		"capabilities": map[string]any{"clientVersion": "b-enc904-n1", "encryptTypeMax": 2, "commands": []int{503}},
		"meta":        wire.FrameMeta{Ver: 2, Ts: ts3, Nonce: nonce3, HMAC: mac3, Seq: 1, EventID: helloID3, TokenVersion: 1},
	}))
	sid3 := wsURL3[strings.LastIndex(wsURL3, "/")+1:]
	c3.readHelloAck(sid3, 1)
	// N1 密钥用错误私钥×会话 3 的服务端公钥派生（与真实会话密钥必然不同）。
	wrongKey3, err := wire.DeriveSessionKey(wrongPriv, serverPub3, sid3)
	if err != nil {
		t.Fatal(err)
	}
	c3.send(buildSealed904Frame(t, c3, wrongKey3, journalEntry(submitted.CommandID, dispatchEpoch, true, "")))
	bExpectCloseLoop(t, c3, wire.CloseFrameInvalid)
	if got := count(`SELECT state FROM commands WHERE command_id=?`, submitted.CommandID); got != "running" {
		t.Errorf("N1 改变了主命令状态: %s", got)
	}
}

// bExpectCloseLoop 等待指定关闭码：期间可能收到服务端下行帧（如重连恢复重发
// 的加密 dispatch）——普通帧丢弃，直到目标关闭码或超时。
func bExpectCloseLoop(t *testing.T, c *deviceClient, wantCode int) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for {
		if err := c.conn.SetReadDeadline(deadline); err != nil {
			t.Fatal(err)
		}
		if _, _, err := c.conn.ReadMessage(); err != nil {
			if ce, ok := err.(*websocket.CloseError); ok && ce.Code == wantCode {
				return
			}
			t.Fatalf("期望关闭码 %d，实际错误: %v", wantCode, err)
		}
	}
}

// buildSealed904Frame 构造一帧「合法外层认证 + 指定密钥加密 904 条目」的合成帧
// （负例专用：外层 HMAC/seq/nonce/ts 全部真实计算，密文用给定会话密钥 GCM 加密；
// 不冒充 Kotlin 原字节）。
func buildSealed904Frame(t *testing.T, c *deviceClient, key []byte, entries ...map[string]any) []byte {
	t.Helper()
	items := []map[string]any{{"type": 904, "entries": entries}}
	listRaw, err := json.Marshal(items)
	if err != nil {
		t.Fatal(err)
	}
	eventID := wire.NewUUID()
	c.mu.Lock()
	c.outSeq++
	seq := c.outSeq
	c.mu.Unlock()
	ts := time.Now().UTC().UnixMilli()
	nonce, err := wire.RandomHex(16)
	if err != nil {
		t.Fatal(err)
	}
	sealed, err := wire.SealList(key, wire.GCMNonce(eventID), wire.GCMAAD(seq, eventID, ts), listRaw)
	if err != nil {
		t.Fatal(err)
	}
	digest, err := wire.PayloadDigest(2, nil, sealed)
	if err != nil {
		t.Fatal(err)
	}
	mac, err := wire.ComputeHMAC(c.tokenHex, "", eventID, seq, ts, nonce, digest)
	if err != nil {
		t.Fatal(err)
	}
	raw, err := json.Marshal(map[string]any{
		"socketType": 2, "messageId": wire.BuildMessageID(ts, eventID), "apiSend": 0,
		"encryptType": 2, "encryptedList": sealed,
		"meta": wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: seq, EventID: eventID, TokenVersion: c.tokenVer},
	})
	if err != nil {
		t.Fatal(err)
	}
	return raw
}
