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

// G5 export: one real Go v2 session's outbound signed frame bytes — hello_ack(1),
// the auto-flushed dispatch of one queued 503 query command(2) and the
// reconnection-reconciliation 904 journal_replay control frame(3). The plaintext
// negotiation (encryptTypeMax=0) mirrors Android without a session crypto
// instance. Bytes are exported for the Kotlin consumer test; nothing here is
// hand-written JSON standing in for production output.
func TestG5ExportJournalReplayControlFrame(t *testing.T) {
	dir := os.Getenv("WT_G5_EXPORT_DIR")
	if dir == "" {
		t.Skip("requires G5 export directory")
	}
	a := newTestApp(t)
	ctx := context.Background()
	// Query retention enabled as in production configs: dispatch injects
	// queryReceiptVersion=1 into 503 payloads, which the Kotlin admission gate
	// requires for durable queries.
	q, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = a.apiSrv.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	m := a.pairDevice(t)
	// Queued 503 command: auto-flushed on session ready -> dispatch seq=2.
	submitted, e := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: 503, Payload: `{"type":503}`})
	if e != nil {
		t.Fatal(e)
	}
	// execution_unknown command: the real 904 trigger condition (non-reliable session).
	if e = a.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: wire.NewUUID(), Target: m.deviceID, CommandType: 503, Payload: `{"type":503}`, State: "execution_unknown", CreatedAt: time.Now().UTC()}); e != nil {
		t.Fatal(e)
	}
	pending, e := a.db.PendingUnknownRisk(ctx)
	if e != nil || len(pending) == 0 {
		t.Fatal("904 trigger condition not real", pending, e)
	}
	// Plaintext session handshake (encryptTypeMax=0 as Android with sessionCrypto=null).
	wsURL, serverPub, _, _ := a.createSession(t, m, nil)
	c := dialV2(t, wsURL, m, serverPub, m.tokenHex, 1)
	helloID := wire.NewUUID()
	ts := time.Now().UTC().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	mac, e := wire.ComputeHMAC(m.tokenHex, "", helloID, 1, ts, nonce, wire.EmptyPayloadDigest)
	if e != nil {
		t.Fatal(e)
	}
	hello := map[string]any{
		"type": "hello", "deviceId": m.deviceID, "tokenVersion": int64(1),
		"lastEpoch": int64(0), "lastReceivedSeq": int64(0),
		"capabilities": map[string]any{"clientVersion": "g5-export", "encryptTypeMax": 0, "commands": []int{503}},
		"meta":        wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1, EventID: helloID, TokenVersion: 1},
	}
	c.mu.Lock()
	c.outSeq = 1
	c.mu.Unlock()
	c.send(testJSON(hello))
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

	// hello_ack: keep raw bytes, verify signature, seq must be 1.
	rawAck := readRaw()
	var ack wire.HelloAck
	if e = json.Unmarshal(rawAck, &ack); e != nil || ack.Type != "hello_ack" {
		t.Fatalf("hello_ack: %v (%s)", e, rawAck)
	}
	if ack.ResumeFromSeq != 1 {
		t.Fatalf("hello_ack resumeFromSeq = %d", ack.ResumeFromSeq)
	}
	ackMeta, _ := verify(rawAck)
	if ackMeta.Seq != 1 {
		t.Fatalf("hello_ack seq = %d", ackMeta.Seq)
	}

	// Collect the dispatch frame (meta.commandId = submitted command) and the 904 frame.
	var rawDispatch, raw904 []byte
	var dispatchMeta wire.FrameMeta
	var dispatchEpoch int64
	for i := 0; i < 8 && (rawDispatch == nil || raw904 == nil); i++ {
		data := readRaw()
		env, err := wire.DecodeEnvelope(data)
		if err != nil {
			t.Fatalf("帧解析: %v", err)
		}
		if len(env.List) == 0 {
			continue // heartbeat acks carry no list
		}
		meta, _ := env.V2Meta()
		if strings.Contains(string(env.List), `"journal_replay"`) {
			raw904 = data
			continue
		}
		if meta.CommandID == submitted.CommandID && rawDispatch == nil {
			rawDispatch = data
			dispatchMeta = *meta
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
	dMeta, dEnv := verify(rawDispatch)
	if dEnv.SocketType != wire.SocketMessageList || dEnv.EncryptType != 0 {
		t.Fatalf("dispatch 帧类型: socket=%d encrypt=%d", dEnv.SocketType, dEnv.EncryptType)
	}
	cMeta, cEnv := verify(raw904)
	if cEnv.SocketType != wire.SocketMessageList || cEnv.EncryptType != 0 {
		t.Fatalf("904 帧类型: socket=%d encrypt=%d", cEnv.SocketType, cEnv.EncryptType)
	}
	var probe []struct {
		Type    int    `json:"type"`
		Request string `json:"request"`
	}
	if e = json.Unmarshal(cEnv.List, &probe); e != nil || len(probe) != 1 || probe[0].Type != 904 || probe[0].Request != "journal_replay" {
		t.Fatalf("904 载荷: %v (%s)", e, cEnv.List)
	}
	if !(ackMeta.Seq < dispatchMeta.Seq && dispatchMeta.Seq < cMeta.Seq) {
		t.Fatalf("seq 非严格递增: ack=%d dispatch=%d control=%d", ackMeta.Seq, dispatchMeta.Seq, cMeta.Seq)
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
	write("hello-ack.frame", rawAck)
	write("dispatch-503.frame", rawDispatch)
	write("control-904.frame", raw904)
	write("token-hex", []byte(m.tokenHex))
	write("device-id", []byte(m.deviceID))
	metaJSON, _ := json.Marshal(map[string]any{
		"sessionId": sid,
		"helloAck":  map[string]any{"seq": ackMeta.Seq, "eventId": ackMeta.EventID, "ts": ackMeta.Ts, "nonce": ackMeta.Nonce},
		"dispatch":  map[string]any{"seq": dMeta.Seq, "eventId": dMeta.EventID, "ts": dMeta.Ts, "nonce": dMeta.Nonce, "commandId": submitted.CommandID, "epoch": dispatchEpoch},
		"control904": map[string]any{"seq": cMeta.Seq, "eventId": cMeta.EventID, "ts": cMeta.Ts, "nonce": cMeta.Nonce},
		"limits":    "plaintext encryptTypeMax=0 session only; encrypted 904 and reliable-plane paths NOT_RUN",
	})
	write("frame-meta.json", metaJSON)
	write("producer.sha256", []byte(sum(rawAck)+"  hello-ack.frame\n"+sum(rawDispatch)+"  dispatch-503.frame\n"+sum(raw904)+"  control-904.frame\n"))
}
