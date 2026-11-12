package gateway_test

// W2C（CAP-VERSION P4）：直投路径 301 环境快照消费——企微版本（item 顶层
// workVersion，端侧 SessionRuntime.sendEnvSnapshot301 会话建立自动上报）尽力
// 落库 device_client_reports.wecom_version；失败不阻断连接；重复 301 幂等。
// 既有 hello→client_version 汇聚（client_version_test.go）不受影响。

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/wire"
)

// envSnapshot301List 对齐端侧线上形态（SessionRuntime.sendEnvSnapshot301 的
// extras 键经 WeworkMessageBean 序列化扁平于 item 顶层）。
const envSnapshot301List = `[{"type":301,"appVersion":"1.0.0","workVersion":"4.1.27","resolution":"1080x1920","processSessionId":"p-1","previousExitReason":"first_run","logHealth":{"enabled":true,"todayFile":"wt-2026-11-12.log","todayBytes":16}}]`

func wecomReportRows(t *testing.T, a *testApp, deviceID string) [][]string {
	t.Helper()
	rows, err := a.db.QueryDump(context.Background(), `SELECT client_version,wecom_version,wecom_reported_at FROM device_client_reports WHERE device_id=?`, deviceID)
	if err != nil {
		t.Fatalf("query device_client_reports: %v", err)
	}
	return rows
}

func countAudits(t *testing.T, a *testApp, deviceID, detailContains string) int {
	t.Helper()
	rows, err := a.db.QueryDump(context.Background(), `SELECT detail FROM audit_log WHERE subject=? AND kind='device_log'`, deviceID)
	if err != nil {
		t.Fatalf("query audit_log: %v", err)
	}
	n := 0
	for _, row := range rows {
		if strings.Contains(row[0], detailContains) {
			n++
		}
	}
	return n
}

// TestDirect301PersistsWecomVersion：直投 301 环境快照 → 企微版本落库，且不
// 覆盖 hello 已汇聚的 client_version；既有 301 审计/outbox 旁路行为不变。
func TestDirect301PersistsWecomVersion(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, _ := openV2Session(t, a, m, 0, 0, 0, 1)
	c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(envSnapshot301List), "", nil))
	waitFor(t, 3*time.Second, func() (bool, string) {
		rows := wecomReportRows(t, a, m.deviceID)
		if len(rows) != 1 {
			return false, ""
		}
		if rows[0][1] != "4.1.27" {
			return true, "wecom_version = " + rows[0][1] + ", want 4.1.27"
		}
		if rows[0][2] == "0" || rows[0][2] == "" {
			return false, ""
		}
		return true, ""
	})
	rows := wecomReportRows(t, a, m.deviceID)
	if rows[0][0] != "test-0.1" {
		t.Fatalf("hello client_version 被抹: %v", rows)
	}
	// 既有旁路行为：301 仍审计（device_log）——汇聚不替代审计。
	waitFor(t, 3*time.Second, func() (bool, string) {
		if countAudits(t, a, m.deviceID, `"type":301`) == 0 {
			return false, ""
		}
		return true, ""
	})
}

// TestDirect301WithoutWorkVersionNotConsumed：未携 workVersion 的 301（普通
// 运行日志形态 {"type":301,"log":"…"}）不写企微版本列（不误汇），hello 的
// client_version 保持原值。
func TestDirect301WithoutWorkVersionNotConsumed(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, _ := openV2Session(t, a, m, 0, 0, 0, 1)
	c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(`[{"type":301,"log":"2026-11-12 10:00:00 INFO boot"}]`), "", nil))
	// dispatch 已处理该 item 的证据 = device_log 审计出现；此后断言未写。
	waitFor(t, 3*time.Second, func() (bool, string) {
		if countAudits(t, a, m.deviceID, `"type":301`) == 0 {
			return false, ""
		}
		return true, ""
	})
	rows := wecomReportRows(t, a, m.deviceID)
	if len(rows) != 1 {
		t.Fatalf("device_client_reports 行数 = %d, want 1", len(rows))
	}
	if rows[0][1] != "" || rows[0][2] != "0" {
		t.Fatalf("无 workVersion 的 301 不得写企微版本列: %v", rows)
	}
	if rows[0][0] != "test-0.1" {
		t.Fatalf("hello client_version 被抹: %v", rows)
	}
}

// TestDirect301PersistFailureKeepsSession：落库失败（表被移除）仅日志+审计，
// 不阻断连接——同一会话仍可接收指令下发。
func TestDirect301PersistFailureKeepsSession(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, sessionID := openV2Session(t, a, m, 0, 0, 0, 1)
	if _, err := a.db.Exec(context.Background(), `DROP TABLE device_client_reports`); err != nil {
		t.Fatal(err)
	}
	c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(envSnapshot301List), "", nil))
	// 失败尽力记录的证据 = 失败审计行出现（此刻连接未被关闭）。
	waitFor(t, 3*time.Second, func() (bool, string) {
		if countAudits(t, a, m.deviceID, "301 环境快照落库失败") == 0 {
			return false, ""
		}
		return true, ""
	})
	// 会话仍活：提交+下发指令，读回指令帧。
	res, err := a.pipeline.Submit(context.Background(), scheduler.SubmitRequest{
		Target: m.deviceID, CommandType: 203,
		Payload: `{"type":203,"targetRoom":"外部群测试群","receivedContent":"env-snapshot-301"}`,
	})
	if err != nil {
		t.Fatalf("submit: %v", err)
	}
	_ = res
	if _, err := a.hub.DispatchQueued(context.Background(), m.deviceID); err != nil {
		t.Fatalf("dispatch: %v", err)
	}
	frame := c.readFrame()
	if frame.SocketType != wire.SocketMessageList {
		t.Fatalf("下发帧 socketType = %d（会话应为活）", frame.SocketType)
	}
	plain := c.verifyServerFrame(frame, sessionID)
	if !strings.Contains(string(plain), `"type":203`) {
		t.Fatalf("指令载荷异常: %s", plain)
	}
}

// TestDuplicate301Idempotent：同 eventId 重签重发（端侧 AtLeastOnceQueue
// refreshForResend 同 eventId 新 seq 形态）由 inbound_events 幂等挡在 dispatch
// 之前（不二次落库/不二次审计）；同值不同 eventId（重连后重发）经 UPSERT
// 单行收敛——不产生第二行、终值不变。
func TestDuplicate301Idempotent(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, _ := openV2Session(t, a, m, 0, 0, 0, 1)
	eventID := wire.NewUUID()
	fixed := func(seq int64) func(*wire.FrameMeta) {
		return func(meta *wire.FrameMeta) {
			meta.EventID = eventID
			meta.Seq = seq
		}
	}
	c.send(c.buildFrameResigned(wire.SocketMessageList, json.RawMessage(envSnapshot301List), "", fixed(2)))
	waitFor(t, 3*time.Second, func() (bool, string) {
		rows := wecomReportRows(t, a, m.deviceID)
		return len(rows) == 1 && rows[0][1] == "4.1.27", ""
	})
	firstReportedAt := wecomReportRows(t, a, m.deviceID)[0][2]
	waitFor(t, 3*time.Second, func() (bool, string) {
		return countAudits(t, a, m.deviceID, `"type":301`) == 1, ""
	})
	// 同 eventId 同内容重签（新 seq/nonce/ts）：dup 幂等，无第二次副作用。
	c.send(c.buildFrameResigned(wire.SocketMessageList, json.RawMessage(envSnapshot301List), "", fixed(3)))
	time.Sleep(200 * time.Millisecond)
	if n := countAudits(t, a, m.deviceID, `"type":301`); n != 1 {
		t.Fatalf("同 eventId 重发后 301 审计 = %d, want 1", n)
	}
	if rows := wecomReportRows(t, a, m.deviceID); len(rows) != 1 || rows[0][2] != firstReportedAt {
		t.Fatalf("同 eventId 重发后落库被重复执行: %v", rows)
	}
	// 同值不同 eventId（重连重发形态）：dispatch 再执行，UPSERT 单行收敛。
	c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(envSnapshot301List), "", nil))
	waitFor(t, 3*time.Second, func() (bool, string) {
		return countAudits(t, a, m.deviceID, `"type":301`) == 2, ""
	})
	rows := wecomReportRows(t, a, m.deviceID)
	if len(rows) != 1 {
		t.Fatalf("重复 301 后行数 = %d, want 1（UPSERT 收敛）", len(rows))
	}
	if rows[0][1] != "4.1.27" || rows[0][0] != "test-0.1" {
		t.Fatalf("重复 301 终值异常: %v", rows)
	}
}
