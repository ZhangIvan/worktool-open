package gateway_test

// M3-4 设备域试点（WAVE5-T2a，docs/17 §4.4）：601 成功回执 metaJson.configAck
// → persisted 推进；301 configVersions 块 → runtime 推进；伪版本（>desired 或
// 域未开通）拒收并审计（fail-closed）；未携块/陈旧回报幂等跳过。直投路径全帧
// 级测试（配对→会话→指令下发→回执/301 上报，同 env_snapshot_301_test.go 装配）。

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/wire"
)

// seedDeviceConfigState 直插设备域三态行（测试捷径：生产建行走管理台保存面
// PUT settings/device/{id}/runtime-window——见 admin/config_state_device_test.go）。
func seedDeviceConfigState(t *testing.T, a *testApp, deviceID string, desired, persisted, runtime int64) {
	t.Helper()
	domain := "device." + deviceID + ".runtime_window"
	if _, err := a.db.Exec(context.Background(),
		`INSERT INTO config_state(domain,desired_version,persisted_version,runtime_version,runtime_status,updated_ms)
		 VALUES(?,?,?,?,'unreportable',1) ON CONFLICT(domain) DO UPDATE SET desired_version=excluded.desired_version,
		 persisted_version=excluded.persisted_version, runtime_version=excluded.runtime_version`,
		domain, desired, persisted, runtime); err != nil {
		t.Fatal(err)
	}
}

func deviceConfigState(t *testing.T, a *testApp, deviceID string) (desired, persisted, runtimeVersion int64, status string) {
	t.Helper()
	rows, err := a.db.QueryDump(context.Background(),
		`SELECT desired_version,persisted_version,runtime_version,runtime_status FROM config_state WHERE domain=?`,
		"device."+deviceID+".runtime_window")
	if err != nil || len(rows) != 1 {
		t.Fatalf("config_state 读取: %v %v", rows, err)
	}
	return parseInt64(t, rows[0][0]), parseInt64(t, rows[0][1]), parseInt64(t, rows[0][2]), rows[0][3]
}

func parseInt64(t *testing.T, s string) int64 {
	t.Helper()
	var v int64
	if err := json.Unmarshal([]byte(s), &v); err != nil {
		t.Fatalf("整数解析 %q: %v", s, err)
	}
	return v
}

func countConfigAckRejected(t *testing.T, a *testApp, deviceID string) int {
	t.Helper()
	rows, err := a.db.QueryDump(context.Background(),
		`SELECT detail FROM audit_log WHERE subject=? AND kind='config_ack_rejected'`, deviceID)
	if err != nil {
		t.Fatalf("audit 读取: %v", err)
	}
	return len(rows)
}

// dispatchDeviceConfig601 提交+下发一条 601 并读回指令帧（结果帧前序证据边）。
func dispatchDeviceConfig601(t *testing.T, a *testApp, m *deviceMaterial, version int64) string {
	t.Helper()
	res, err := a.pipeline.Submit(context.Background(), scheduler.SubmitRequest{
		Target: m.deviceID, CommandType: 601,
		Payload: `{"type":601,"domain":"runtime_window","version":` + jsonInt(version) + `,"runtimeWindow":{"enabled":true,"startMinute":480,"endMinute":1320}}`,
	})
	if err != nil {
		t.Fatalf("601 提交: %v", err)
	}
	if _, err := a.hub.DispatchQueued(context.Background(), m.deviceID); err != nil {
		t.Fatalf("601 下发: %v", err)
	}
	return res.CommandID
}

func jsonInt(v int64) string {
	b, _ := json.Marshal(v)
	return string(b)
}

// TestDeviceConfigAckAdvancesPersisted：601 成功回执携 configAck → persisted
// 推进到回执版本（desired 内单调）；runtime 不动（归 301 通道）；陈旧/重复回报
// 幂等不回退。
func TestDeviceConfigAckAdvancesPersisted(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, sessionID := openV2Session(t, a, m, 0, 0, 0, 1)
	seedDeviceConfigState(t, a, m.deviceID, 2, 0, 0)

	commandID := dispatchDeviceConfig601(t, a, m, 2)
	frame := c.readFrame()
	if frame.SocketType != wire.SocketMessageList {
		t.Fatalf("指令帧 socketType = %d", frame.SocketType)
	}
	plain := c.verifyServerFrame(frame, sessionID)
	if !strings.Contains(string(plain), `"type":601`) {
		t.Fatalf("下发载荷非 601: %s", plain)
	}

	// 设备回执：errorCode=0 + metaJson.configAck{domain,version=2}。
	result := c.buildFrame(wire.SocketRawConfirm, json.RawMessage(`[{"type":601,"errorCode":0,"runTime":"2026-11-14 10:00:00","timeCost":5,"successList":[],"failList":[],"metaJson":"{\"dispatchId\":\"`+commandID+`\",\"configAck\":{\"domain\":\"runtime_window\",\"version\":2}}"}]`), commandID, nil)
	c.send(result)
	waitFor(t, 3*time.Second, func() (bool, string) {
		_, persisted, _, _ := deviceConfigState(t, a, m.deviceID)
		return persisted == 2, ""
	})
	desired, persisted, runtimeVersion, status := deviceConfigState(t, a, m.deviceID)
	if desired != 2 || persisted != 2 || runtimeVersion != 0 {
		t.Fatalf("configAck 后须 2/2/0（runtime 归 301 通道）: %d/%d/%d", desired, persisted, runtimeVersion)
	}
	if status != "pending" {
		t.Fatalf("runtime 未回报前须 pending: %s", status)
	}

	// 陈旧重复回报（version=1 < persisted=2）：幂等不回退、无推进、无拒收审计。
	commandID2 := dispatchDeviceConfig601(t, a, m, 1)
	c.readFrame() // 消费指令帧
	stale := c.buildFrame(wire.SocketRawConfirm, json.RawMessage(`[{"type":601,"errorCode":0,"timeCost":1,"metaJson":"{\"dispatchId\":\"`+commandID2+`\",\"configAck\":{\"domain\":\"runtime_window\",\"version\":1}}"}]`), commandID2, nil)
	c.send(stale)
	time.Sleep(200 * time.Millisecond)
	_, persisted, _, _ = deviceConfigState(t, a, m.deviceID)
	if persisted != 2 {
		t.Fatalf("陈旧回报不得回退 persisted: %d", persisted)
	}
	if n := countConfigAckRejected(t, a, m.deviceID); n != 0 {
		t.Fatalf("陈旧回报（≤persisted）非伪版本，不应拒收审计: %d", n)
	}
}

// TestDeviceConfigAckPseudoVersionRejected：回执版本 > desired = 伪版本——
// fail-closed 拒收（零推进）+ config_ack_rejected 审计；未开通域（无 config_state
// 行）同样拒收。
func TestDeviceConfigAckPseudoVersionRejected(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, sessionID := openV2Session(t, a, m, 0, 0, 0, 1)
	seedDeviceConfigState(t, a, m.deviceID, 2, 0, 0)

	commandID := dispatchDeviceConfig601(t, a, m, 99)
	c.readFrame() // 消费指令帧（会话内下发给同设备；载荷 version=99 为测试构造的伪版本）
	pseudo := c.buildFrame(wire.SocketRawConfirm, json.RawMessage(`[{"type":601,"errorCode":0,"timeCost":1,"metaJson":"{\"dispatchId\":\"`+commandID+`\",\"configAck\":{\"domain\":\"runtime_window\",\"version\":99}}"}]`), commandID, nil)
	c.send(pseudo)
	waitFor(t, 3*time.Second, func() (bool, string) {
		return countConfigAckRejected(t, a, m.deviceID) == 1, ""
	})
	_, persisted, runtimeVersion, _ := deviceConfigState(t, a, m.deviceID)
	if persisted != 0 || runtimeVersion != 0 {
		t.Fatalf("伪版本不得推进: %d/%d", persisted, runtimeVersion)
	}
	_ = sessionID
}

// TestDeviceConfigAckUnopenedDomainRejected：域未开通（无 config_state 行）的
// 回报=不可信（无 desired 合同）——拒收审计，不自动建行。
func TestDeviceConfigAckUnopenedDomainRejected(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, _ := openV2Session(t, a, m, 0, 0, 0, 1)
	// 不建 config_state 行（设备从未被保存过运行时段）。
	commandID := dispatchDeviceConfig601(t, a, m, 3)
	c.readFrame()
	ack := c.buildFrame(wire.SocketRawConfirm, json.RawMessage(`[{"type":601,"errorCode":0,"timeCost":1,"metaJson":"{\"dispatchId\":\"`+commandID+`\",\"configAck\":{\"domain\":\"runtime_window\",\"version\":3}}"}]`), commandID, nil)
	c.send(ack)
	waitFor(t, 3*time.Second, func() (bool, string) {
		return countConfigAckRejected(t, a, m.deviceID) == 1, ""
	})
	rows, err := a.db.QueryDump(context.Background(), `SELECT count(*) FROM config_state WHERE domain LIKE 'device.%'`)
	if err != nil || rows[0][0] != "0" {
		t.Fatalf("未开通域不得自动建行: %v %v", rows, err)
	}
}

// TestDevice301ConfigVersionsAdvancesRuntime：301 configVersions 块 → runtime
// 推进；三态收敛（persisted==runtime==desired → applied）；未携块不动；伪版本
// 拒收审计。
func TestDevice301ConfigVersionsAdvancesRuntime(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, _ := openV2Session(t, a, m, 0, 0, 0, 1)
	seedDeviceConfigState(t, a, m.deviceID, 2, 2, 0)

	snap := `[{"type":301,"appVersion":"1.0.0","workVersion":"4.1.27","resolution":"1080x1920","processSessionId":"p-2","previousExitReason":"first_run","configVersions":{"runtime_window":2}}]`
	c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(snap), "", nil))
	waitFor(t, 3*time.Second, func() (bool, string) {
		_, _, runtimeVersion, _ := deviceConfigState(t, a, m.deviceID)
		return runtimeVersion == 2, ""
	})
	_, persisted, runtimeVersion, status := deviceConfigState(t, a, m.deviceID)
	if persisted != 2 || runtimeVersion != 2 || status != "applied" {
		t.Fatalf("301 推进后须 2/2 applied（双回报齐→已生效）: %d/%d %s", persisted, runtimeVersion, status)
	}

	// 伪版本 301（version=7 > desired=2）：拒收审计、不推进。
	pseudoSnap := `[{"type":301,"workVersion":"4.1.27","configVersions":{"runtime_window":7}}]`
	c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(pseudoSnap), "", nil))
	waitFor(t, 3*time.Second, func() (bool, string) {
		return countConfigAckRejected(t, a, m.deviceID) == 1, ""
	})
	_, _, runtimeVersion, _ = deviceConfigState(t, a, m.deviceID)
	if runtimeVersion != 2 {
		t.Fatalf("伪版本 301 不得推进 runtime: %d", runtimeVersion)
	}

	// 未携 configVersions 的普通 301（旧端设备）：无回报能力，零动作零审计。
	plain301 := `[{"type":301,"log":"2026-11-14 10:00:00 INFO tick"}]`
	c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(plain301), "", nil))
	waitFor(t, 3*time.Second, func() (bool, string) {
		return countDeviceLogAudits(t, a, m.deviceID) >= 1, ""
	})
	if n := countConfigAckRejected(t, a, m.deviceID); n != 1 {
		t.Fatalf("无 configVersions 块的 301 不产生拒收审计: %d", n)
	}
}

func countDeviceLogAudits(t *testing.T, a *testApp, deviceID string) int {
	t.Helper()
	rows, err := a.db.QueryDump(context.Background(), `SELECT count(*) FROM audit_log WHERE subject=? AND kind='device_log'`, deviceID)
	if err != nil || len(rows) != 1 {
		t.Fatalf("audit 读取: %v %v", rows, err)
	}
	return int(parseInt64(t, rows[0][0]))
}
