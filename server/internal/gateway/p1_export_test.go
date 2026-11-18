package gateway_test

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// P1 返程链阶段1：与 G5 导出同一条真实 Go v2 会话路径（明文 encryptTypeMax=0，
// 非可靠车道，execution_unknown 自然触发 904 请求），额外导出返程链上下文：
// 两条命令（dispatch 执行项 + execution_unknown 触发项）与全部身份材料。
// 阶段2（Kotlin 实际会话入口）与阶段3（原字节回报经真实认证入口回 Go）由
// test/e2e/verify_p1_return_chain.py 编排，同一 commandId/设备/会话身份贯通。
func TestP1ExportReturnChainSession(t *testing.T) {
	dir := os.Getenv("WT_P1_EXPORT_DIR")
	if dir == "" {
		t.Skip("requires P1 export directory")
	}
	a := newTestApp(t)
	ctx := context.Background()
	// 生产形态启用 query retention：dispatch 注入 queryReceiptVersion=1（503 持久
	// 回执门，Kotlin 端 admission 需要）。
	q, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = a.apiSrv.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	m := a.pairDevice(t)
	// 执行项：排队 503，会话就绪即自动下发（dispatch seq=2），Kotlin 台账来源。
	submitted, e := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: 503, Payload: `{"type":503}`})
	if e != nil {
		t.Fatal(e)
	}
	// 触发项：execution_unknown 的 503——真实 904 触发条件；返程断言它不被虚报。
	unknownID := wire.NewUUID()
	if e = a.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: unknownID, Target: m.deviceID, CommandType: 503, Payload: `{"type":503}`, State: "execution_unknown", CreatedAt: time.Now().UTC()}); e != nil {
		t.Fatal(e)
	}
	if pending, e := a.db.PendingUnknownRisk(ctx); e != nil || len(pending) == 0 {
		t.Fatal("904 trigger condition not real", pending, e)
	}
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
		"capabilities": map[string]any{"clientVersion": "p1-return", "encryptTypeMax": 0, "commands": []int{503}},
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
	verify := func(data []byte) (wire.FrameMeta, *wire.Envelope) {
		t.Helper()
		env, err := wire.DecodeEnvelope(data)
		if err != nil {
			t.Fatalf("帧解析: %v (%s)", err, data)
		}
		meta, err := env.V2Meta()
		if err != nil {
			t.Fatal(err)
		}
		digest, err := wire.PayloadDigest(env.EncryptType, env.List, env.EncryptedList)
		if err != nil {
			t.Fatal(err)
		}
		ok, err := wire.VerifyHMAC(c.tokenHex, meta.HMAC, meta.CommandID, meta.EventID, meta.Seq, meta.Ts, meta.Nonce, digest)
		if err != nil || !ok {
			t.Fatalf("服务端帧验签失败: ok=%v err=%v", ok, err)
		}
		return *meta, env
	}

	rawAck := readRaw()
	var ack wire.HelloAck
	if e = json.Unmarshal(rawAck, &ack); e != nil || ack.Type != "hello_ack" {
		t.Fatalf("hello_ack: %v (%s)", e, rawAck)
	}
	ackMeta, _ := verify(rawAck)

	var rawDispatch, raw904 []byte
	var dispatchEpoch int64
	for i := 0; i < 8 && (rawDispatch == nil || raw904 == nil); i++ {
		data := readRaw()
		env, err := wire.DecodeEnvelope(data)
		if err != nil {
			t.Fatalf("帧解析: %v", err)
		}
		if len(env.List) == 0 {
			continue
		}
		meta, _ := env.V2Meta()
		if strings.Contains(string(env.List), `"journal_replay"`) {
			raw904 = data
			continue
		}
		if meta.CommandID == submitted.CommandID && rawDispatch == nil {
			rawDispatch = data
			var items []struct {
				Type  int   `json:"type"`
				Epoch int64 `json:"epoch"`
			}
			if e = json.Unmarshal(env.List, &items); e != nil || len(items) != 1 || items[0].Type != 503 {
				t.Fatalf("dispatch 帧形状: %v (%s)", e, env.List)
			}
			dispatchEpoch = items[0].Epoch
		}
	}
	if rawDispatch == nil || raw904 == nil {
		t.Fatalf("未捕获 dispatch/904: dispatch=%v 904=%v", rawDispatch != nil, raw904 != nil)
	}
	dMeta, _ := verify(rawDispatch)
	cMeta, cEnv := verify(raw904)
	if cEnv.SocketType != wire.SocketMessageList || cEnv.EncryptType != 0 {
		t.Fatalf("904 帧类型: socket=%d encrypt=%d", cEnv.SocketType, cEnv.EncryptType)
	}

	write := func(name string, b []byte) {
		t.Helper()
		f, e := os.OpenFile(filepath.Join(dir, name), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if e != nil {
			t.Fatal(e)
		}
		_, e = f.Write(b)
		ce := f.Close()
		if e != nil || ce != nil {
			t.Fatal(e, ce)
		}
	}
	sum := func(b []byte) string { s := sha256.Sum256(b); return hex.EncodeToString(s[:]) }
	metaJSON, _ := json.Marshal(map[string]any{
		"sessionId": sid,
		"helloAck":  map[string]any{"seq": ackMeta.Seq, "eventId": ackMeta.EventID, "ts": ackMeta.Ts, "nonce": ackMeta.Nonce},
		"dispatch":  map[string]any{"seq": dMeta.Seq, "eventId": dMeta.EventID, "ts": dMeta.Ts, "nonce": dMeta.Nonce, "commandId": submitted.CommandID, "epoch": dispatchEpoch},
		"control904": map[string]any{"seq": cMeta.Seq, "eventId": cMeta.EventID, "ts": cMeta.Ts, "nonce": cMeta.Nonce},
		"limits":    "plaintext encryptTypeMax=0 session only; encrypted 904 and reliable-plane paths NOT_RUN",
	})
	write("hello-ack.frame", rawAck)
	write("dispatch-503.frame", rawDispatch)
	write("control-904.frame", raw904)
	write("token-hex", []byte(m.tokenHex))
	write("device-id", []byte(m.deviceID))
	write("unknown-command-id", []byte(unknownID))
	write("frame-meta.json", metaJSON)
	write("producer.sha256", []byte(sum(rawAck)+"  hello-ack.frame\n"+sum(rawDispatch)+"  dispatch-503.frame\n"+sum(raw904)+"  control-904.frame\n"))
}
