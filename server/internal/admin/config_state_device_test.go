package admin

// M3-4 设备域试点（WAVE5-T2a，docs/17 §4.4/§4.7 M3）：保存面 PUT device/{id}/
// runtime-window（desired+1，persisted/runtime 不动）+ 设备域 reconcile 下发
// 601（幂等键 config-<domain>-<desiredVersion> 四元组——同版本重发命中重放、
// 版本推进后新键）+ 未知域/未开通域/参数越界拒收。本地域语义回归由
// config_state_test.go 既有锁覆盖（本文件不动其断言面）。

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
)

func seedM34Device(t *testing.T, f *fixture, deviceID string) {
	t.Helper()
	seedDevice(t, f, deviceID, "")
}

// TestDeviceRuntimeWindowPutAdvancesDesired：保存面推进 desired（每次 +1），
// persisted/runtime 不动（等待设备双回报）；GET settings deviceConfigs 节投影；
// 参数越界/未知设备/缺字段拒收。
func TestDeviceRuntimeWindowPutAdvancesDesired(t *testing.T) {
	f := newFixture(t)
	seedM34Device(t, f, "dev-m34")
	const body = `{"enabled":true,"startMinute":480,"endMinute":1320}`
	for i := 1; i <= 2; i++ {
		st, out := f.call(t, "PUT", "/api/v1/admin/settings/device/dev-m34/runtime-window", body, true)
		if st != 200 {
			t.Fatalf("第 %d 次保存失败: %d %v", i, st, out)
		}
		if out["domain"] != "device.dev-m34.runtime_window" {
			t.Fatalf("全域键形态: %v", out["domain"])
		}
		block, ok := out["configState"].(map[string]any)
		if !ok {
			t.Fatalf("PUT 响应须带 configState 版本块: %v", out)
		}
		versions := block["versions"].(map[string]any)
		if versions["desired"] != float64(i) || versions["persisted"] != float64(0) || versions["runtime"] != float64(0) {
			t.Fatalf("设备域保存只推 desired（persisted/runtime 待设备双回报）: %v", versions)
		}
	}
	// 幂等重存同值也推进版本（desired 语义=每次保存+1，值相同≠版本相同）。
	// GET settings deviceConfigs 节：键=全域、含期望值与三态块。
	st, out := f.call(t, "GET", "/api/v1/admin/settings", "", true)
	if st != 200 {
		t.Fatal(st)
	}
	configs, ok := out["deviceConfigs"].([]any)
	if !ok || len(configs) != 1 {
		t.Fatalf("deviceConfigs 节缺或条数错: %v", out["deviceConfigs"])
	}
	entry := configs[0].(map[string]any)
	if entry["domain"] != "device.dev-m34.runtime_window" || entry["deviceId"] != "dev-m34" {
		t.Fatalf("deviceConfigs 条目形态: %v", entry)
	}
	rw, ok := entry["runtimeWindow"].(map[string]any)
	if !ok || rw["enabled"] != true || rw["startMinute"] != float64(480) {
		t.Fatalf("期望值投影: %v", entry["runtimeWindow"])
	}
	cs := entry["configState"].(map[string]any)
	if cs["versions"].(map[string]any)["desired"] != float64(2) {
		t.Fatalf("deviceConfigs 三态块: %v", cs)
	}
	// 参数越界 / 缺字段 / 未知设备。
	if st, _ := f.call(t, "PUT", "/api/v1/admin/settings/device/dev-m34/runtime-window", `{"enabled":true,"startMinute":1500,"endMinute":1320}`, true); st != 400 {
		t.Fatalf("越界分钟须 400: %d", st)
	}
	if st, _ := f.call(t, "PUT", "/api/v1/admin/settings/device/dev-m34/runtime-window", `{"enabled":true,"startMinute":480}`, true); st != 400 {
		t.Fatalf("缺 endMinute 须 400: %d", st)
	}
	if st, _ := f.call(t, "PUT", "/api/v1/admin/settings/device/unknown-dev/runtime-window", body, true); st != 404 {
		t.Fatalf("未知设备须 404: %d", st)
	}
	// 未保存过的设备不出现在 deviceConfigs。
	seedM34Device(t, f, "dev-bare")
	if st, out := f.call(t, "GET", "/api/v1/admin/settings", "", true); st != 200 {
		t.Fatal(st)
	} else if configs := out["deviceConfigs"].([]any); len(configs) != 1 {
		t.Fatalf("未保存设备不得入 deviceConfigs: %v", configs)
	}
}

// TestDeviceReconcileDispatchesConfigCommand：reconcile 开通试点域——按 desired
// 下发 601（载荷=KV 期望值+版本）；同版本重发命中管线幂等重放（replay=true 且
// 不产生第二条指令）；desired 推进后新键新指令；下发不推进三态（下发≠生效）。
func TestDeviceReconcileDispatchesConfigCommand(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	seedM34Device(t, f, "dev-m34")
	domain := "device.dev-m34.runtime_window"

	// 未保存先 reconcile：409（desired=0 无可收敛）。
	if st, out := f.call(t, "POST", "/api/v1/admin/settings/device.dev-m34.runtime_window/reconcile", "", true); st != 409 {
		t.Fatalf("desired=0 须 409: %d %v", st, out)
	}
	// 未开通 field-group（扩域逐域立卡前维持 400）。
	if st, _ := f.call(t, "POST", "/api/v1/admin/settings/device.dev-m34.float_window/reconcile", "", true); st != 400 {
		t.Fatalf("非试点域须 400: %d", st)
	}
	// 未知设备域：404。
	if st, _ := f.call(t, "POST", "/api/v1/admin/settings/device.nope.runtime_window/reconcile", "", true); st != 404 {
		t.Fatalf("未知设备须 404: %d", st)
	}

	// 保存（desired=1）→ reconcile → 601 入队（target=deviceId、payload 携期望值+版本）。
	if st, _ := f.call(t, "PUT", "/api/v1/admin/settings/device/dev-m34/runtime-window",
		`{"enabled":true,"startMinute":540,"endMinute":1200}`, true); st != 200 {
		t.Fatal(st)
	}
	st, out := f.call(t, "POST", "/api/v1/admin/settings/device.dev-m34.runtime_window/reconcile", "", true)
	if st != 200 || out["dispatched"] != true || out["replay"] != false || out["commandType"] != float64(601) {
		t.Fatalf("首次收敛失败: %d %v", st, out)
	}
	commandID, _ := out["commandId"].(string)
	rows, err := f.s.db.QueryDump(ctx, `SELECT target,command_type,payload,state FROM commands WHERE command_id=?`, commandID)
	if err != nil || len(rows) != 1 {
		t.Fatalf("601 指令行: %v %v", rows, err)
	}
	if rows[0][0] != "dev-m34" || rows[0][1] != "601" {
		t.Fatalf("指令 target/type: %v", rows)
	}
	var payload map[string]any
	if err := json.Unmarshal([]byte(rows[0][2]), &payload); err != nil {
		t.Fatal(err)
	}
	if payload["domain"] != "runtime_window" || payload["version"] != float64(1) {
		t.Fatalf("载荷域/版本: %v", payload)
	}
	window, _ := payload["runtimeWindow"].(map[string]any)
	if window["startMinute"] != float64(540) || window["enabled"] != true {
		t.Fatalf("载荷期望值: %v", window)
	}
	// 下发≠生效：三态零推进（persisted/runtime 仍 0）。
	cs, _, _ := f.s.db.GetConfigState(ctx, domain)
	if cs.PersistedVersion != 0 || cs.RuntimeVersion != 0 {
		t.Fatalf("下发不得推进三态: %+v", cs)
	}

	// 同版本重发：管线幂等命中 → replay=true，无第二条指令。
	st, out = f.call(t, "POST", "/api/v1/admin/settings/device.dev-m34.runtime_window/reconcile", "", true)
	if st != 200 || out["replay"] != true || out["commandId"] != commandID {
		t.Fatalf("同版本重发须命中重放（同 commandId）: %d %v", st, out)
	}
	if rows, _ := f.s.db.QueryDump(ctx, `SELECT count(*) FROM commands WHERE command_type=601`); rows[0][0] != "1" {
		t.Fatalf("同版本重发不得产生第二条 601: %v", rows)
	}

	// 保存推进 desired=2 → reconcile 新键（replay=false、第二条 601）。
	if st, _ := f.call(t, "PUT", "/api/v1/admin/settings/device/dev-m34/runtime-window",
		`{"enabled":false,"startMinute":600,"endMinute":1100}`, true); st != 200 {
		t.Fatal(st)
	}
	st, out = f.call(t, "POST", "/api/v1/admin/settings/device.dev-m34.runtime_window/reconcile", "", true)
	if st != 200 || out["replay"] != false {
		t.Fatalf("版本推进后须新键收敛: %d %v", st, out)
	}
	if rows, _ := f.s.db.QueryDump(ctx, `SELECT count(*) FROM commands WHERE command_type=601`); rows[0][0] != "2" {
		t.Fatalf("版本推进后应有第二条 601: %v", rows)
	}
	// 幂等键形态留证（config-<domain>-<desiredVersion> 四元组）。
	idemRows, _ := f.s.db.QueryDump(ctx, `SELECT key FROM idempotency_keys WHERE key LIKE '%config.reconcile|config-device.dev-m34.runtime_window-%' ORDER BY created_at`)
	if len(idemRows) != 2 {
		t.Fatalf("config-<domain>-<desiredVersion> 幂等键应两枚（v1/v2）: %v", idemRows)
	}
	if !strings.Contains(idemRows[0][0], "-1") || !strings.Contains(idemRows[1][0], "-2") {
		t.Fatalf("幂等键版本后缀: %v", idemRows)
	}
}
