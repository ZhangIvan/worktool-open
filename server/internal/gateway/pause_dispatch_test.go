package gateway_test

import (
	"context"
	"encoding/json"
	"strconv"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/wire"
	"github.com/gorilla/websocket"
)

// 管理面暂停门（派发侧收口）：devices.status='paused' 的设备，flushQueued
// 不得投递已排队指令——此前管理面只拦新提交（409 DEVICE_PAUSED），已排队
// 指令仍被派发泵/hello 冲刷照发。resume 后恢复派发。
// 审计防刷屏：pause_skip_dispatch 每设备每轮至多一条（跳过即终止本轮冲刷）。
func TestV2FlushSkipsPausedDevice(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, _ := openV2Session(t, a, m, 0, 0, 0, 1)

	ctx := context.Background()
	setDeviceStatus := func(status string) {
		t.Helper()
		if _, err := a.db.Exec(ctx, `UPDATE devices SET status=?, updated_at=? WHERE device_id=?`,
			status, time.Now().UTC().UnixMilli(), m.deviceID); err != nil {
			t.Fatalf("set devices status=%s: %v", status, err)
		}
	}
	auditCount := func() int {
		t.Helper()
		rows, err := a.db.QueryDump(ctx,
			`SELECT COUNT(*) FROM audit_log WHERE kind='pause_skip_dispatch' AND subject=?`, m.deviceID)
		if err != nil || len(rows) == 0 {
			t.Fatalf("audit 查询失败: %v", err)
		}
		n, _ := strconv.Atoi(rows[0][0])
		return n
	}

	// paused + 空队列：无可跳过对象，不落审计（防刷屏）
	setDeviceStatus("paused")
	if n, err := a.hub.DispatchQueued(ctx, m.deviceID); err != nil || n != 0 {
		t.Fatalf("paused 空队列冲刷应 no-op: n=%d err=%v", n, err)
	}
	if got := auditCount(); got != 0 {
		t.Fatalf("paused 空队列不应落 pause_skip_dispatch 审计, got %d", got)
	}

	// 入队 2 条 → paused 冲刷零派发（无 E03、指令留队）
	ids := make([]string, 0, 2)
	for i := 0; i < 2; i++ {
		r, err := a.pipeline.Submit(ctx, scheduler.SubmitRequest{
			Target: m.deviceID, CommandType: 203,
			Payload: `{"type":203,"targetRoom":"外部群测试群","receivedContent":"paused` + strconv.Itoa(i) + `"}`,
		})
		if err != nil {
			t.Fatal(err)
		}
		ids = append(ids, r.CommandID)
	}
	if n, err := a.hub.DispatchQueued(ctx, m.deviceID); err != nil || n != 0 {
		t.Fatalf("paused 冲刷应零派发: n=%d err=%v", n, err)
	}
	for _, id := range ids {
		cmd, ok, _ := a.db.GetCommand(ctx, id)
		if !ok || cmd.State != "queued" {
			t.Fatalf("paused 设备指令 %s 状态 = %v（应留队 queued）", id, cmd.State)
		}
		assertNoE03(t, a, id)
	}
	// 每设备每轮至多一条审计：2 条 queued 单轮只落 1 条（非逐指令刷屏）
	if got := auditCount(); got != 1 {
		t.Fatalf("2 条 queued 单轮冲刷应恰好 1 条 pause_skip_dispatch, got %d", got)
	}

	// 第二轮冲刷（仍 paused、1h 窗口内）→ 零派发且**不重复留痕**——RC 复核阻塞
	// 项②的 1h 时间窗去重为文档化生产意图（派发泵 1s×24h 不去重≈8.6 万行/天）。
	// 原断言"两轮共 2 条"是对齐旧缺陷形态（内联去重查询误用不存在的 target 列，
	// SQL 报错被吞→去重从未生效）；2026-11-19 生产收敛 WF1 修正 subject 列后
	// 断言对齐文档化意图，不弱化（窗口翻新路径仍断言留痕）。
	realNow := time.Now
	fakeBase := time.Now().UTC()
	a.hub.SetNow(func() time.Time { return fakeBase })
	t.Cleanup(func() { a.hub.SetNow(realNow) })
	if n, err := a.hub.DispatchQueued(ctx, m.deviceID); err != nil || n != 0 {
		t.Fatalf("paused 第二轮冲刷应零派发: n=%d err=%v", n, err)
	}
	if got := auditCount(); got != 1 {
		t.Fatalf("1h 窗口内第二轮冲刷不得重复留痕, got %d", got)
	}
	// 窗口翻新（>1h）→ 恰好再落 1 条。
	fakeBase = fakeBase.Add(90 * time.Minute)
	if n, err := a.hub.DispatchQueued(ctx, m.deviceID); err != nil || n != 0 {
		t.Fatalf("paused 第三轮冲刷应零派发: n=%d err=%v", n, err)
	}
	if got := auditCount(); got != 2 {
		t.Fatalf("窗口翻新后应新落 1 条审计（共 2）, got %d", got)
	}
	for _, id := range ids {
		assertNoE03(t, a, id)
	}
	a.hub.SetNow(realNow)

	// resume → 恢复派发（2 条全部下发 + E03 留痕）
	setDeviceStatus("active")
	if n, err := a.hub.DispatchQueued(ctx, m.deviceID); err != nil || n != 2 {
		t.Fatalf("resume 后应恢复派发 2 条: n=%d err=%v", n, err)
	}
	for i, id := range ids {
		cmd, ok, _ := a.db.GetCommand(ctx, id)
		if !ok || cmd.State != "dispatched" {
			t.Fatalf("resume 后指令 %s 状态 = %v（应 dispatched）", id, cmd.State)
		}
		events, _ := a.db.Events(ctx, id)
		if len(events) == 0 {
			t.Fatalf("resume 后指令 %s 应有 E03 事件", id)
		}
		// 设备侧帧可读（hello_ack=1，指令帧自 seq=2 起连续）
		env := c.readFrame()
		if meta, _ := env.V2Meta(); meta.Seq != int64(i+2) {
			t.Fatalf("指令帧 seq = %d, want %d", meta.Seq, i+2)
		}
		plain := c.verifyServerFrame(env, "")
		var items []json.RawMessage
		if err := json.Unmarshal(plain, &items); err != nil || len(items) != 1 {
			t.Fatalf("指令载荷应为单元数组: %s", plain)
		}
	}
}

// assertNoE03 断言指令事件流无 dispatch 边（E01 入队边来自 Submit 本身，为基线）。
func assertNoE03(t *testing.T, a *testApp, commandID string) {
	t.Helper()
	events, err := a.db.Events(context.Background(), commandID)
	if err != nil {
		t.Fatalf("事件流查询: %v", err)
	}
	for _, e := range events {
		if e.EdgeID == "E03" {
			t.Fatalf("paused 设备指令 %s 不得产生 E03 dispatch 留痕，事件流: %+v", commandID, events)
		}
	}
}


// TestV1FlushSkipsPausedDevice：v1 兼容面派发暂停门（2026-11-19 生产收敛 WF1
// 补缺——此前仅 v2 派发与管理面提交门有 pause 检查，v1 连接仍照发；console.go
// 注记"v1 兼容面派发路径仍未检查"实证收口）。paused 时零派发零下发帧、指令
// 留队；resume 后恢复派发。
func TestV1FlushSkipsPausedDevice(t *testing.T) {
	a := newTestApp(t)
	const robotID = "robot-v1-pause-1"
	wsURL := "ws" + strings.TrimPrefix(a.httpSrv.URL, "http") + "/webserver/wework/" + robotID
	conn, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatalf("dial v1: %v", err)
	}
	defer func() { _ = conn.Close() }()
	sendV1 := func(v any) {
		t.Helper()
		raw, _ := json.Marshal(v)
		if err := conn.WriteMessage(websocket.TextMessage, raw); err != nil {
			t.Fatalf("v1 发帧: %v", err)
		}
	}
	sendV1(map[string]int64{"td": 1793613600000})
	sendV1(map[string]int{"type": 11})
	ctx := context.Background()
	target := "v1:" + robotID
	// 等自动登记设备行落地后置 paused。
	waitFor(t, 3*time.Second, func() (bool, string) {
		dev, ok, _ := a.db.GetDevice(ctx, target)
		return ok && dev.DeviceID == target, ""
	})
	if _, err := a.db.Exec(ctx, `UPDATE devices SET status='paused' WHERE device_id=?`, target); err != nil {
		t.Fatal(err)
	}
	res, err := a.pipeline.Submit(ctx, scheduler.SubmitRequest{
		Target: target, CommandType: 203,
		Payload: `{"type":203,"targetRoom":"外部群测试群","receivedContent":"v1-paused"}`,
	})
	if err != nil {
		t.Fatal(err)
	}
	if n, err := a.hub.DispatchQueued(ctx, target); err != nil || n != 0 {
		t.Fatalf("v1 paused 冲刷应零派发: n=%d err=%v", n, err)
	}
	cmd, ok, _ := a.db.GetCommand(ctx, res.CommandID)
	if !ok || cmd.State != "queued" {
		t.Fatalf("v1 paused 指令应留队: %v", cmd.State)
	}
	// 派发侧静默以返回值+DB 侧证明（flushQueued 是 v1 唯一写者，n=0=零下发帧；
	// 不做探针读——gorilla 读超时后连接读状态损坏，会吞掉 resume 帧的读取）。
	assertNoE03(t, a, res.CommandID)
	// resume → 恢复派发（帧可读、状态 dispatched）。
	if _, err := a.db.Exec(ctx, `UPDATE devices SET status='active' WHERE device_id=?`, target); err != nil {
		t.Fatal(err)
	}
	if n, err := a.hub.DispatchQueued(ctx, target); err != nil || n != 1 {
		t.Fatalf("v1 resume 后应派发 1 条: n=%d err=%v", n, err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, data, err := conn.ReadMessage()
	if err != nil {
		t.Fatalf("v1 resume 后应收到下发帧: %v", err)
	}
	env, err := wire.DecodeEnvelope(data)
	if err != nil || env.SocketType != wire.SocketMessageList {
		t.Fatalf("v1 下发信封错误: %v %s", err, data)
	}
}
