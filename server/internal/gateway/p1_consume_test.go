package gateway_test

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/api"
	"cn.worktool.open/server/internal/gateway"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"github.com/gorilla/websocket"
)

// p1FixtureNames 为阶段3 读取的固件白名单（常量；目录本身须已存在且为目录）。
var p1FixtureNames = []string{
	"token-hex", "device-id", "unknown-command-id", "frame-meta.json",
	"p1-kotlin-904-report.frame", "p1-kotlin-context.json",
}

func p1ReadFixture(t *testing.T, dir, name string) string {
	t.Helper()
	if dir == "" || strings.ContainsAny(name, `/\`) || strings.Contains(name, "..") {
		t.Fatalf("非法固件路径: dir=%q name=%q", dir, name)
	}
	b, err := os.ReadFile(filepath.Join(dir, name))
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

// P1 返程链阶段3：Kotlin 实际生成的 904 回报**原字节**（阶段2 导出，不重排不重签）
// 经真实 Go v2 认证入口（WS 握手 + HMAC + seq 严格递增 + nonce/eventId + ts 容差 +
// 904 归属门）回放，隔离文件 DB 读回实际语义。
//
// 跨进程上下文恢复方法（生产校验全开，不关闭任何一项）：
//  1. 阶段3 在全新进程/全新文件 DB 重建服务端状态：经 store 层正式
//     RegisterDevicePair 注入设备行（token_hash=SHA256(deviceToken)，与真实配对
//     同列同算法）；两条 commands 行用正式 InsertCommand（dispatch 执行项=
//     dispatched、触发项=execution_unknown，epoch 与 Kotlin 回报上下文一致）；
//  2. 同 deviceId 建新会话（真实 createSession → WS）= 重连语义；hello(seq=1) 后
//     以合法心跳填充出向 seq 至 Kotlin 回报帧 seq-1（服务端 v2.go:623 严格 +1 校验），
//     再原字节发送回报帧——全部上行校验按生产逻辑通过；
//  3. 服务端对 dispatched 命令的重发恢复（flush/resume）为真实重连行为，不干预。
//
// 语义断言：904 条目（outcome="" started=true，durable503 待确认）只作启动证据
// （dispatched→acked→running），不产生终态/回调/虚假 success；execution_unknown 触发项
// 不被摘要虚报；新 eventId 重报保持已 running 的 exec_start 幂等汇点，
// 不新增 command_transition；同帧重发先被 nonce 窗口拒绝（4402）零副作用；
// DB 关闭重开后状态/审计/回调/入站事件计数逐项读回一致。
func TestP1ConsumeKotlinReportReturnChain(t *testing.T) {
	dir := os.Getenv("WT_P1_CONSUME_DIR")
	if dir == "" {
		t.Skip("requires P1 consume directory")
	}
	if st, err := os.Stat(dir); err != nil || !st.IsDir() {
		t.Fatalf("固件目录不可用: %s err=%v", dir, err)
	}
	for _, name := range p1FixtureNames {
		if st, err := os.Stat(filepath.Join(dir, name)); err != nil || st.IsDir() {
			t.Fatalf("固件缺失: %s", name)
		}
	}
	tokenHex := strings.TrimSpace(p1ReadFixture(t, dir, "token-hex"))
	deviceID := strings.TrimSpace(p1ReadFixture(t, dir, "device-id"))
	unknownID := strings.TrimSpace(p1ReadFixture(t, dir, "unknown-command-id"))
	var frameMeta struct {
		Dispatch struct {
			CommandID string `json:"commandId"`
			Epoch     int64  `json:"epoch"`
		} `json:"dispatch"`
	}
	if err := json.Unmarshal([]byte(p1ReadFixture(t, dir, "frame-meta.json")), &frameMeta); err != nil {
		t.Fatal(err)
	}
	reportRaw := p1ReadFixture(t, dir, "p1-kotlin-904-report.frame")
	var reportCtx struct {
		CommandID     string `json:"commandId"`
		Epoch         int64  `json:"epoch"`
		ReportSeq     int64  `json:"reportSeq"`
		ReportEventID string `json:"reportEventId"`
		DeviceID      string `json:"deviceId"`
	}
	if err := json.Unmarshal([]byte(p1ReadFixture(t, dir, "p1-kotlin-context.json")), &reportCtx); err != nil {
		t.Fatal(err)
	}
	if reportCtx.DeviceID != deviceID || reportCtx.CommandID != frameMeta.Dispatch.CommandID {
		t.Fatalf("返程上下文不一致: report=%+v dispatch=%+v", reportCtx, frameMeta.Dispatch)
	}
	// 帧龄守门（真实时钟，不注入受控服务端时钟、不关闭校验）：Kotlin 回报 ts
	// 必须落在服务端 ±30s 容差内；超窗=编排劣化的明确失败，非假绿。
	var probeMeta struct {
		Meta struct {
			Ts int64 `json:"ts"`
		} `json:"meta"`
	}
	if err := json.Unmarshal([]byte(reportRaw), &probeMeta); err != nil {
		t.Fatal(err)
	}
	if drift := time.Since(time.UnixMilli(probeMeta.Meta.Ts)); drift > 25*time.Second {
		t.Fatalf("Kotlin 回报帧 ts 距今 %v，超出服务端 ±30s 容差的编排预算", drift)
	}

	// 文件 DB 装配（与 newTestApp 同构，仅 DB 为持久文件——服务端数据库重开验证用；
	// admin_settings 未建：其消费点（事件回调开关）为惰性读取且带表存在性检查）。
	dbPath := filepath.Join(t.TempDir(), "wt.db")
	db, err := sqlite.Open(dbPath)
	if err != nil {
		t.Fatalf("sqlite: %v", err)
	}
	t.Cleanup(func() { _ = db.Close() })
	machine := statemachine.Default()
	pipeline := scheduler.New(db, machine)
	hub := gateway.New(db, pipeline, machine, newTestLogger(t))
	apiSrv := api.NewServer(db, hub, pipeline, machine, newTestLogger(t))
	q, err := db.OpenRuntimeQueryRetention(context.Background(), true, "", "")
	if err != nil {
		t.Fatal(err)
	}
	if err := apiSrv.EnableQueryRetention(q); err != nil {
		t.Fatal(err)
	}
	mux := api.NewServeMux(api.Options{Server: apiSrv, EnableV1Compat: true})
	httpSrv := httptest.NewServer(mux)
	t.Cleanup(httpSrv.Close)

	ctx := context.Background()
	now := time.Now().UTC()
	// 设备 x25519 公钥：明文协商不使用会话加密，但 createSession 校验列形状
	// （64 hex）——按真实配对同法生成一对合成密钥经 RegisterDevicePair 入库。
	_, synthXPub, err := wire.GenerateX25519()
	if err != nil {
		t.Fatal(err)
	}
	// 身份注入：经正式 store 层配对路径写入设备行（token_hash=SHA256(deviceToken)）。
	th := sha256.Sum256([]byte(tokenHex))
	if err := db.RegisterDevicePair(ctx, sqlite.Device{
		DeviceID: deviceID, DeviceName: "p1-return",
		DeviceX25519Public: synthXPub,
		TokenHash:          hex.EncodeToString(th[:]), TokenVersion: 1,
		Status:             "active", PairedAt: now, UpdatedAt: now,
	}, sqlite.Session{SessionID: wire.NewUUID(), DeviceID: deviceID, State: "pending", CreatedAt: now}); err != nil {
		t.Fatal(err)
	}
	// 凭据内存注册表按生产配对路径重建（pair.go PutCred 同调用），否则会话
	// 建立被 RENEGOTIATION_REQUIRED 拒绝——凭据仍为阶段1 的真实 token。
	hub.PutCred(&gateway.LiveCred{DeviceID: deviceID, TokenHex: tokenHex, TokenVersion: 1})
	// 两条命令行：执行项（dispatched，epoch=回报上下文）与触发项（execution_unknown）。
	disp := sqlite.Command{
		CommandID: frameMeta.Dispatch.CommandID, Target: deviceID, CommandType: 503,
		Payload: `{"type":503}`, State: "dispatched", Epoch: reportCtx.Epoch,
		DispatchedAt: sql.NullTime{Time: now, Valid: true},
		AckDeadline:  sql.NullTime{Time: now.Add(45 * time.Second), Valid: true},
		CreatedAt:    now,
	}
	if err := db.InsertCommand(ctx, nil, disp); err != nil {
		t.Fatal(err)
	}
	if err := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: unknownID, Target: deviceID, CommandType: 503, Payload: `{"type":503}`, State: "execution_unknown", CreatedAt: now}); err != nil {
		t.Fatal(err)
	}
	ta := &testApp{t: t, db: db}
	count := func(query string, args ...any) string { return reliableCount(t, ta, query, args...) }

	// 重连：同设备新会话（真实 createSession + WS + hello）。
	raw, err := json.Marshal(map[string]any{"deviceId": deviceID})
	if err != nil {
		t.Fatal(err)
	}
	resp, err := http.Post(httpSrv.URL+"/api/v2/device-sessions", "application/json", strings.NewReader(string(raw)))
	if err != nil {
		t.Fatal(err)
	}
	body, err := io.ReadAll(resp.Body)
	resp.Body.Close()
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("device-sessions = %d: %s", resp.StatusCode, body)
	}
	var cr struct {
		WsPath string `json:"wsPath"`
	}
	if err := json.Unmarshal(body, &cr); err != nil {
		t.Fatal(err)
	}
	wsURL := "ws" + strings.TrimPrefix(httpSrv.URL, "http") + cr.WsPath
	m := &deviceMaterial{deviceID: deviceID, tokenHex: tokenHex}
	c := dialV2(t, wsURL, m, "", tokenHex, 1)
	helloID := wire.NewUUID()
	ts := time.Now().UTC().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	mac, err := wire.ComputeHMAC(tokenHex, "", helloID, 1, ts, nonce, wire.EmptyPayloadDigest)
	if err != nil {
		t.Fatal(err)
	}
	c.mu.Lock()
	c.outSeq = 1
	c.mu.Unlock()
	c.send(testJSON(map[string]any{
		"type": "hello", "deviceId": deviceID, "tokenVersion": int64(1),
		"lastEpoch": int64(0), "lastReceivedSeq": int64(0),
		"capabilities": map[string]any{"clientVersion": "p1-return-stage3", "encryptTypeMax": 0, "commands": []int{503}},
		"meta":        wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1, EventID: helloID, TokenVersion: 1},
	}))
	sid := wsURL[strings.LastIndex(wsURL, "/")+1:]
	c.readHelloAck(sid, 1)
	waitFor(t, 3*time.Second, func() (bool, string) { return hub.HasActiveSession(deviceID), "" })

	// 出向 seq 填充：hello(1) 之后以合法心跳推进到回报帧 seq-1（严格 +1 校验）。
	for seq := int64(2); seq < reportCtx.ReportSeq; seq++ {
		c.send(c.buildFrame(wire.SocketHeartbeat, nil, "", nil))
	}
	// 原字节回放 Kotlin 904 回报（不重排、不重签）；出向 seq 记账同步到帧内
	// 实际 seq，后续合成帧（settle 心跳/重报）从 seq+1 续发。
	c.send([]byte(reportRaw))
	c.mu.Lock()
	c.outSeq = reportCtx.ReportSeq
	c.mu.Unlock()
	c.settleInbound(t, ta)

	// ① 启动证据接纳：started 条目蕴含 transport_ack+exec_start 两边连续推进
	// （reconcileOne started 分支：dispatched→acked→running，生产语义）；无终态、
	// 无回调、触发项不被虚报。
	if got := count(`SELECT state FROM commands WHERE command_id=?`, reportCtx.CommandID); got != "running" {
		t.Errorf("返程启动证据: 期望 running 实际 %s", got)
	}
	if got := count(`SELECT ifnull(terminal_state,'') FROM commands WHERE command_id=?`, reportCtx.CommandID); got != "" {
		t.Errorf("904 摘要不得产生终态: %s", got)
	}
	if got := count(`SELECT count(*) FROM outbox WHERE command_id=?`, reportCtx.CommandID); got != "0" {
		t.Errorf("904 摘要不得产生回调: %s", got)
	}
	if got := count(`SELECT state FROM commands WHERE command_id=?`, unknownID); got != "execution_unknown" {
		t.Errorf("触发项不得被摘要虚报: %s", got)
	}

	runningAudits := count(`SELECT count(*) FROM audit_log WHERE subject=? AND kind='command_transition'`, reportCtx.CommandID)

	// ② 新 eventId 重报（同 token 合成重发，显式非 Kotlin 原字节——合法的重复
	// 回报形式）：已 running 保持 exec_start 幂等汇点，无新增迁移/终态/回调。
	repeat := c.buildFrame(wire.SocketMessageList, journalReplayList(t,
		journalEntry(reportCtx.CommandID, reportCtx.Epoch, true, "")), "", nil)
	c.send(repeat)
	c.settleInbound(t, ta)
	if got := count(`SELECT state FROM commands WHERE command_id=?`, reportCtx.CommandID); got != "running" {
		t.Errorf("重报应保持 running: %s", got)
	}
	if got := count(`SELECT count(*) FROM audit_log WHERE subject=? AND kind='command_transition'`, reportCtx.CommandID); got != runningAudits {
		t.Errorf("重报新增迁移审计: before=%s after=%s", runningAudits, got)
	}
	if got := count(`SELECT ifnull(terminal_state,'') FROM commands WHERE command_id=?`, reportCtx.CommandID); got != "" {
		t.Errorf("重报不得产生终态: %s", got)
	}
	if got := count(`SELECT count(*) FROM outbox WHERE command_id=?`, reportCtx.CommandID); got != "0" {
		t.Errorf("重报不得产生回调: %s", got)
	}

	// ③ 同帧重发（Kotlin 原字节再次发送）：按生产契约 §5.2.4 顺序被 nonce 窗口
	// 拒绝（4402，先于 seq 检查；连接关闭；合法重复回报走新帧=②）——拒帧路径
	// 零持久副作用。
	c.send([]byte(reportRaw))
	deadline := time.Now().Add(5 * time.Second)
	for {
		if err := c.conn.SetReadDeadline(deadline); err != nil {
			t.Fatal(err)
		}
		if _, _, err := c.conn.ReadMessage(); err != nil {
			if ce, ok := err.(*websocket.CloseError); !ok || ce.Code != wire.CloseNonceReplay {
				t.Fatalf("同帧重发应被 4402 拒绝，实际: %v", err)
			}
			break
		}
	}
	if got := count(`SELECT state FROM commands WHERE command_id=?`, reportCtx.CommandID); got != "running" {
		t.Errorf("同帧重发改变状态: %s", got)
	}
	if got := count(`SELECT count(*) FROM audit_log WHERE subject=? AND kind='command_transition'`, reportCtx.CommandID); got != runningAudits {
		t.Errorf("同帧重发新增审计: before=%s after=%s", runningAudits, got)
	}
	if got := count(`SELECT count(*) FROM outbox WHERE command_id=?`, reportCtx.CommandID); got != "0" {
		t.Errorf("同帧重发产生回调: %s", got)
	}
	stateBefore := count(`SELECT state FROM commands WHERE command_id=?`, reportCtx.CommandID)
	auditBefore := count(`SELECT count(*) FROM audit_log WHERE subject=?`, reportCtx.CommandID)
	outboxBefore := count(`SELECT count(*) FROM outbox WHERE command_id=?`, reportCtx.CommandID)
	eventsBefore := count(`SELECT count(*) FROM inbound_events`)

	// ④ 服务端数据库重开：关闭服务与 DB，同文件重开，逐项读回一致。
	httpSrv.Close()
	_ = db.Close()
	db2, err := sqlite.Open(dbPath)
	if err != nil {
		t.Fatalf("重开 DB: %v", err)
	}
	defer db2.Close()
	ta2 := &testApp{t: t, db: db2}
	count2 := func(query string, args ...any) string { return reliableCount(t, ta2, query, args...) }
	if got := count2(`SELECT state FROM commands WHERE command_id=?`, reportCtx.CommandID); got != stateBefore {
		t.Errorf("DB 重开状态漂移: %s != %s", got, stateBefore)
	}
	if got := count2(`SELECT count(*) FROM audit_log WHERE subject=?`, reportCtx.CommandID); got != auditBefore {
		t.Errorf("DB 重开审计漂移: %s != %s", got, auditBefore)
	}
	if got := count2(`SELECT count(*) FROM outbox WHERE command_id=?`, reportCtx.CommandID); got != outboxBefore {
		t.Errorf("DB 重开回调漂移: %s != %s", got, outboxBefore)
	}
	if got := count2(`SELECT count(*) FROM inbound_events`); got != eventsBefore {
		t.Errorf("DB 重开入站事件漂移: %s != %s", got, eventsBefore)
	}
}
