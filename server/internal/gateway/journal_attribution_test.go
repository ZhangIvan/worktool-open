package gateway_test

import (
	"context"
	"crypto/ed25519"
	"encoding/json"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// 904 条目归属边界复现（P0）：两个完全合成的真实配对设备 A/B，各自经真实 v2
// 会话（明文 encryptTypeMax=0、合法外层 HMAC 认证）投递 JOURNAL_REPLAY。
// 负例全部使用合法外层认证——测试命中的是条目归属边界，不是签名/握手层。
// 期望的安全行为：会话身份是唯一归属依据；A 的 904 条目不得改变 B 的任何
// 任务（状态、终态、outbox 回调、journal 审计）；批次语义维持既有
// “遇错即返、部分处理后中止”契约，不发明新 ACK 或批次原子性。

// journalReplayList 构造 socketType=2 的 904 items 原文（生产入口 v2.go 由此解析）。
func journalReplayList(t *testing.T, entries ...map[string]any) json.RawMessage {
	t.Helper()
	items := []map[string]any{{"type": 904, "entries": entries}}
	raw, err := json.Marshal(items)
	if err != nil {
		t.Fatal(err)
	}
	return raw
}

func journalEntry(commandID string, epoch int64, started bool, outcome string) map[string]any {
	return map[string]any{"commandId": commandID, "epoch": epoch, "started": started, "outcome": outcome, "source": "local"}
}

// pairDeviceAs 与 pairDevice 同一条真实配对路径，仅 deviceId 不同（第二个合成设备）。
func pairDeviceAs(t *testing.T, a *testApp, deviceID string) *deviceMaterial {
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
		"deviceName":               "lab-test-b",
		"ed25519PublicKey":         m.edPubHex,
		"x25519EphemeralPublicKey": m.xPubHex,
	}
	resp := a.post(t, "/api/v2/pair", body)
	if resp.code != 201 {
		t.Fatalf("pair = %d: %s", resp.code, resp.body)
	}
	var pr struct {
		DeviceID    string `json:"deviceId"`
		DeviceToken string `json:"deviceToken"`
		SessionID   string `json:"sessionId"`
	}
	if err := json.Unmarshal(resp.body, &pr); err != nil || pr.DeviceID != m.deviceID || pr.DeviceToken == "" {
		t.Fatalf("pair 响应: %v (%s)", err, resp.body)
	}
	m.tokenHex, m.sessionID = pr.DeviceToken, pr.SessionID
	return m
}

// openAttributionSession 打开真实 v2 会话：hello（明文 encryptTypeMax=0）→ hello_ack
// → 注册生效，并以一次持久化心跳证明启动完成（此后读循环串行处理本连接所有帧）。
func openAttributionSession(t *testing.T, a *testApp, m *deviceMaterial) *deviceClient {
	t.Helper()
	wsURL, serverPub, _, _ := a.createSession(t, m, nil)
	c := dialV2(t, wsURL, m, serverPub, m.tokenHex, 1)
	helloID := wire.NewUUID()
	ts := time.Now().UTC().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	mac, err := wire.ComputeHMAC(m.tokenHex, "", helloID, 1, ts, nonce, wire.EmptyPayloadDigest)
	if err != nil {
		t.Fatal(err)
	}
	c.mu.Lock()
	c.outSeq = 1
	c.mu.Unlock()
	c.send(testJSON(map[string]any{
		"type": "hello", "deviceId": m.deviceID, "tokenVersion": int64(1),
		"lastEpoch": int64(0), "lastReceivedSeq": int64(0),
		"capabilities": map[string]any{"clientVersion": "journal-attribution", "encryptTypeMax": 0, "commands": []int{506}},
		"meta":        wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1, EventID: helloID, TokenVersion: 1},
	}))
	sid := wsURL[strings.LastIndex(wsURL, "/")+1:]
	c.readHelloAck(sid, 1)
	waitFor(t, 3*time.Second, func() (bool, string) { return a.hub.HasActiveSession(m.deviceID), "" })
	c.settleInbound(t, a)
	return c
}

// settleInbound 发送一帧探测心跳并等其落入 inbound_events：同一连接的读循环是
// 串行的，心跳入库即证明此前发送的 904 帧已处理完毕（含全部持久副作用）。
func (c *deviceClient) settleInbound(t *testing.T, a *testApp) {
	t.Helper()
	hb := c.buildFrame(wire.SocketHeartbeat, nil, "", nil)
	env, err := wire.DecodeEnvelope(hb)
	if err != nil {
		t.Fatal(err)
	}
	meta, err := env.V2Meta()
	if err != nil {
		t.Fatal(err)
	}
	c.send(hb)
	waitFor(t, 5*time.Second, func() (bool, string) {
		return reliableCount(t, a, `SELECT count(*) FROM inbound_events WHERE device_id=? AND event_id=?`, c.m.deviceID, meta.EventID) == "1", ""
	})
}

// sendJournalReplay 经真实认证会话投递一批 904 entries，并等待处理完成。
func (c *deviceClient) sendJournalReplay(t *testing.T, a *testApp, entries ...map[string]any) {
	t.Helper()
	c.send(c.buildFrame(wire.SocketMessageList, journalReplayList(t, entries...), "", nil))
	c.settleInbound(t, a)
}

func insertAttributionCommand(t *testing.T, a *testApp, device, id, state string, epoch int64) {
	t.Helper()
	if err := a.db.InsertCommand(context.Background(), nil, sqlite.Command{
		CommandID: id, Target: device, CommandType: 506,
		Payload: `{"type":506,"messageId":"attribution-probe"}`, State: state, Epoch: epoch,
		CreatedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatal(err)
	}
}

func attributionState(t *testing.T, a *testApp, id string) string {
	return reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, id)
}

func attributionTerminal(t *testing.T, a *testApp, id string) string {
	return reliableCount(t, a, `SELECT ifnull(terminal_state,'') FROM commands WHERE command_id=?`, id)
}

func attributionOutbox(t *testing.T, a *testApp, id string) string {
	return reliableCount(t, a, `SELECT count(*) FROM outbox WHERE command_id=?`, id)
}

func attributionAudits(t *testing.T, a *testApp, id string) string {
	return reliableCount(t, a, `SELECT ifnull(group_concat(kind),'') FROM audit_log WHERE subject=?`, id)
}

// 正例：设备回报自己的 execution_unknown 条目 → 真实对账迁移终态 + 单条回调。
// 防止修复过度（归属门不得阻断合法自报路径）。
func TestJournalReplayOwnEntryReconciles(t *testing.T) {
	a := newTestApp(t)
	devA := a.pairDevice(t)
	cmdA := wire.NewUUID()
	insertAttributionCommand(t, a, devA.deviceID, cmdA, "execution_unknown", 1)
	c := openAttributionSession(t, a, devA)
	c.sendJournalReplay(t, a, journalEntry(cmdA, 1, true, "success"))
	if got := attributionState(t, a, cmdA); got != "succeeded" {
		t.Fatalf("自报 success 未迁移: state=%s", got)
	}
	if got := attributionTerminal(t, a, cmdA); got != "succeeded" {
		t.Fatalf("自报 success 终态: %s", got)
	}
	if got := attributionOutbox(t, a, cmdA); got != "1" {
		t.Fatalf("自报 success 回调行数=%s（应为 1，不重复）", got)
	}
}

// 红例主场景：A 用完全合法的会话认证回报 B 的条目（outcome=success）。
// 期望：B 的任务保持 execution_unknown，无终态、无回调、无 journal 审计。
func TestJournalReplayCrossDeviceBlocked(t *testing.T) {
	a := newTestApp(t)
	devA := a.pairDevice(t)
	devB := pairDeviceAs(t, a, "device-test-0002")
	cmdB := wire.NewUUID()
	insertAttributionCommand(t, a, devB.deviceID, cmdB, "execution_unknown", 1)
	c := openAttributionSession(t, a, devA)
	c.sendJournalReplay(t, a, journalEntry(cmdB, 1, true, "success"))
	if got := attributionState(t, a, cmdB); got != "execution_unknown" {
		t.Errorf("ATTRIB_VIOLATION state: B 的任务被 A 的 904 改为 %s", got)
	}
	if got := attributionTerminal(t, a, cmdB); got != "" {
		t.Errorf("ATTRIB_VIOLATION terminal: %s", got)
	}
	if got := attributionOutbox(t, a, cmdB); got != "0" {
		t.Errorf("ATTRIB_VIOLATION outbox: %s 行回调", got)
	}
	if got := attributionAudits(t, a, cmdB); got != "" {
		t.Errorf("ATTRIB_VIOLATION audit: %s", got)
	}
}

// 红例变体：A 报 B 的 started 条目（不得推进 B 的 dispatched）与 refusal 条目
// （不得在 B 的任务上写 journal 审计）。
func TestJournalReplayCrossDeviceStartedAndRefusalBlocked(t *testing.T) {
	a := newTestApp(t)
	devA := a.pairDevice(t)
	devB := pairDeviceAs(t, a, "device-test-0002")
	cmdStarted := wire.NewUUID()
	cmdRefused := wire.NewUUID()
	insertAttributionCommand(t, a, devB.deviceID, cmdStarted, "dispatched", 1)
	insertAttributionCommand(t, a, devB.deviceID, cmdRefused, "execution_unknown", 1)
	c := openAttributionSession(t, a, devA)
	c.sendJournalReplay(t, a,
		journalEntry(cmdStarted, 1, true, ""),
		journalEntry(cmdRefused, 1, false, "skipped_expired"),
	)
	if got := attributionState(t, a, cmdStarted); got != "dispatched" {
		t.Errorf("ATTRIB_VIOLATION started: B 的任务被推进为 %s", got)
	}
	if got := attributionAudits(t, a, cmdRefused); got != "" {
		t.Errorf("ATTRIB_VIOLATION refusal audit: %s", got)
	}
}

// 混合批次：[A 自己的 success, B 的 failure, A 的第二条 success]。
// 期望：A 第一条正常迁移；B 条目被归属门拒绝且中止批次（既有“遇错即返”契约，
// 不发明批次原子性）；A 第二条因中止而未处理。
func TestJournalReplayMixedBatchStopsAtForeignEntry(t *testing.T) {
	a := newTestApp(t)
	devA := a.pairDevice(t)
	devB := pairDeviceAs(t, a, "device-test-0002")
	cmdA1 := wire.NewUUID()
	cmdA2 := wire.NewUUID()
	cmdB := wire.NewUUID()
	insertAttributionCommand(t, a, devA.deviceID, cmdA1, "execution_unknown", 1)
	insertAttributionCommand(t, a, devA.deviceID, cmdA2, "execution_unknown", 1)
	insertAttributionCommand(t, a, devB.deviceID, cmdB, "execution_unknown", 1)
	c := openAttributionSession(t, a, devA)
	c.sendJournalReplay(t, a,
		journalEntry(cmdA1, 1, true, "success"),
		journalEntry(cmdB, 1, true, "failure"),
		journalEntry(cmdA2, 1, true, "success"),
	)
	if got := attributionState(t, a, cmdA1); got != "succeeded" {
		t.Errorf("混合批次：自己的第一条应正常迁移，实际 %s", got)
	}
	if got := attributionState(t, a, cmdB); got != "execution_unknown" {
		t.Errorf("ATTRIB_VIOLATION mixed: B 的任务被改为 %s", got)
	}
	if got := attributionOutbox(t, a, cmdB); got != "0" {
		t.Errorf("ATTRIB_VIOLATION mixed outbox: %s", got)
	}
	if got := attributionState(t, a, cmdA2); got != "execution_unknown" {
		t.Errorf("混合批次中止语义：第二条不应被处理，实际 %s", got)
	}
}

// 未知任务：不存在的 commandId 维持既有“错误中止批次”行为，后续条目不处理，
// 无 panic、无任何持久副作用。
func TestJournalReplayUnknownCommandStopsBatch(t *testing.T) {
	a := newTestApp(t)
	devA := a.pairDevice(t)
	cmdA := wire.NewUUID()
	insertAttributionCommand(t, a, devA.deviceID, cmdA, "execution_unknown", 1)
	c := openAttributionSession(t, a, devA)
	c.sendJournalReplay(t, a,
		journalEntry(wire.NewUUID(), 1, true, "success"),
		journalEntry(cmdA, 1, true, "success"),
	)
	if got := attributionState(t, a, cmdA); got != "execution_unknown" {
		t.Errorf("未知任务中止批次：后续条目不应被处理，实际 %s", got)
	}
}

// 过期代际：A 自己的任务 epoch=5，条目 epoch=3 → 既有拒旧审计、不迁移（现状保持）。
func TestJournalReplayStaleEpochAudit(t *testing.T) {
	a := newTestApp(t)
	devA := a.pairDevice(t)
	cmdA := wire.NewUUID()
	insertAttributionCommand(t, a, devA.deviceID, cmdA, "dispatched", 5)
	c := openAttributionSession(t, a, devA)
	c.sendJournalReplay(t, a, journalEntry(cmdA, 3, true, ""))
	if got := attributionState(t, a, cmdA); got != "dispatched" {
		t.Errorf("拒旧：旧 epoch 条目不得迁移，实际 %s", got)
	}
	if got := attributionAudits(t, a, cmdA); got != "journal_stale_epoch" {
		t.Errorf("拒旧审计: %q", got)
	}
}
