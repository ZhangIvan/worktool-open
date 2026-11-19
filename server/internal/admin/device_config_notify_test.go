package admin

// 307 config_notification 联动（2026-11-19 生产收敛 WF1）：保存面成功后向设备
// 尽力下发 307（幂等键 config-notify-<domain>-<desiredVersion>；失败仅审计不
// 回滚保存；paused/未绑定 robot 跳过）。与 601 reconcile 并存：307=通知拉取，
// 601=人工收敛兜底。

import (
	"context"
	"strings"
	"testing"
)

// 保存成功 → 307 入队（同版本重存幂等重放；desired 推进后新键）。
func TestRuntimeWindowPutNotifiesDevice307(t *testing.T) {
	f := newFixture(t)
	seedM34Device(t, f, "dev-notify")
	const body = `{"enabled":true,"startMinute":480,"endMinute":1320}`
	st, out := f.call(t, "PUT", "/api/v1/admin/settings/device/dev-notify/runtime-window", body, true)
	if st != 200 {
		t.Fatalf("保存失败: %d %v", st, out)
	}
	notify, ok := out["notify"].(map[string]any)
	if !ok || notify["dispatched"] != true {
		t.Fatalf("307 通知须 dispatched: %v", out["notify"])
	}
	if notify["commandId"] == "" || notify["commandId"] == nil {
		t.Fatalf("307 通知须带 commandId: %v", notify)
	}
	commandID, _ := notify["commandId"].(string)
	rows, err := f.db.QueryDump(context.Background(), `SELECT command_type,target,payload FROM commands WHERE command_id = ?`, commandID)
	if err != nil || len(rows) != 1 {
		t.Fatalf("307 指令行查询: %v %v", err, rows)
	}
	if rows[0][0] != "307" || rows[0][1] != "dev-notify" || !strings.Contains(rows[0][2], `"type":307`) {
		t.Fatalf("307 指令行错: %v", rows)
	}
	// 幂等键形态留证：config-notify-<domain>-<desiredVersion>。
	// 幂等键形态留证（四元组尾段=操作键 config-notify-<domain>-<desiredVersion>）。
	idem, _ := f.db.QueryDump(context.Background(), `SELECT key FROM idempotency_keys WHERE key LIKE '%|config.notify|config-notify-device.dev-notify.runtime_window-1'`)
	if len(idem) != 1 || !strings.HasSuffix(idem[0][0], "|config.notify|config-notify-device.dev-notify.runtime_window-1") {
		t.Fatalf("307 幂等键: %v", idem)
	}
	// 同版本重存（desired=2 推进）→ 新键新指令；两枚 307 各一条。
	st, out = f.call(t, "PUT", "/api/v1/admin/settings/device/dev-notify/runtime-window", body, true)
	if st != 200 {
		t.Fatal(st, out)
	}
	if n := out["notify"].(map[string]any); n["dispatched"] != true || n["replay"] != false {
		t.Fatalf("desired 推进后须新指令非重放: %v", n)
	}
	typeRows, _ := f.db.QueryDump(context.Background(), `SELECT count(*) FROM commands WHERE command_type = 307 AND target = 'dev-notify'`)
	if typeRows[0][0] != "2" {
		t.Fatalf("应有两条 307: %v", typeRows)
	}
	// 审计留痕：dispatched 事件两枚。
	audit, _ := f.db.QueryDump(context.Background(), `SELECT count(*) FROM audit_log WHERE kind = 'config_notify_dispatched'`)
	if audit[0][0] != "2" {
		t.Fatalf("config_notify_dispatched 审计: %v", audit)
	}
}

// paused 设备：保存仍成功（desired 已登记），通知跳过并审计。
func TestRuntimeWindowPutNotifySkipsPausedDevice(t *testing.T) {
	f := newFixture(t)
	seedM34Device(t, f, "dev-paused-n")
	if _, err := f.db.Exec(context.Background(), `UPDATE devices SET status = 'paused' WHERE device_id = 'dev-paused-n'`); err != nil {
		t.Fatal(err)
	}
	st, out := f.call(t, "PUT", "/api/v1/admin/settings/device/dev-paused-n/runtime-window", `{"enabled":false,"startMinute":0,"endMinute":1439}`, true)
	if st != 200 {
		t.Fatalf("paused 保存仍须成功: %d %v", st, out)
	}
	notify := out["notify"].(map[string]any)
	if notify["dispatched"] != false || !strings.Contains(notify["error"].(string), "paused") {
		t.Fatalf("paused 通知须跳过: %v", notify)
	}
	rows, _ := f.db.QueryDump(context.Background(), `SELECT count(*) FROM commands WHERE command_type = 307 AND target = 'dev-paused-n'`)
	if rows[0][0] != "0" {
		t.Fatalf("paused 不应有 307: %v", rows)
	}
	audit, _ := f.db.QueryDump(context.Background(), `SELECT count(*) FROM audit_log WHERE kind = 'config_notify_skipped'`)
	if audit[0][0] != "1" {
		t.Fatalf("config_notify_skipped 审计: %v", audit)
	}
}
