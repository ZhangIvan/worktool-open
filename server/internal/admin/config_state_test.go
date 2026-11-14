// T3.10 配置三态管理面锁测（docs/17 §4.7 M1+M2）：本地域迁移/兜底回填三版
// 相等；保存推进版本（value 形状不变）；收敛端点同版本幂等重放/版本推进新键；
// 失败保持 pending + config_reconcile_failed 审计不自动重试。
package admin

import (
	"context"
	"encoding/json"
	"net/http"
	"testing"
)

// assertVersionsEqual 断言三版相等（回填语义）。
func assertVersionsEqual(t *testing.T, block map[string]any, want float64, note string) {
	t.Helper()
	versions, ok := block["versions"].(map[string]any)
	if !ok {
		t.Fatalf("%s：缺 versions 块: %v", note, block)
	}
	if versions["desired"] != want || versions["persisted"] != want || versions["runtime"] != want {
		t.Fatalf("%s：三版须相等=%v: %v", note, want, versions)
	}
}

// TestConfigStateBackfillApplied M1：本地域迁移后三版相等（fresh fixture 无
// KV → 0/0/0 applied 默认态；有 KV 域随保存推进为 1/1/1 仍相等）。
func TestConfigStateBackfillApplied(t *testing.T) {
	f := newFixture(t)
	st, out := f.call(t, http.MethodGet, "/api/v1/admin/settings", "", true)
	if st != http.StatusOK {
		t.Fatalf("settings 读取失败: %d %v", st, out)
	}
	for _, domain := range []string{"guard", "encryption", "eventCallbacks"} {
		block := out[domain].(map[string]any)
		cs, ok := block["configState"].(map[string]any)
		if !ok {
			t.Fatalf("%s 缺 configState 版本块（additive 投影）: %v", domain, block)
		}
		assertVersionsEqual(t, cs, float64(0), domain+"（无 KV 默认态）")
		if cs["runtimeStatus"] != "applied" {
			t.Fatalf("%s 默认态 runtimeStatus 须 applied: %v", domain, cs)
		}
		// 旧字段保留输出（现状展示向后兼容，docs/17 §4.6.2；encryption 域
		// 现状本无 source 字段——不存在即无需保留）。
		if domain != "encryption" {
			if _, ok := block["source"]; !ok {
				t.Fatalf("%s 旧 source 字段须保留: %v", domain, block)
			}
		}
	}
	// 保存后有值域推进 1/1/1 仍三版相等。
	if st, _ := f.call(t, http.MethodPut, "/api/v1/admin/settings/encryption", `{"enabled":true}`, true); st != http.StatusOK {
		t.Fatal(st)
	}
	cs, _, err := f.s.db.GetConfigState(context.Background(), "encryption")
	if err != nil || cs.DesiredVersion != 1 || cs.PersistedVersion != 1 || cs.RuntimeVersion != 1 {
		t.Fatalf("encryption 保存后须 1/1/1: %+v %v", cs, err)
	}
	// 启动重放：ApplyPersistedSettings 成功 → restartRestored=1（有持久值域）。
	if err := f.s.ApplyPersistedSettings(context.Background()); err != nil {
		t.Fatal(err)
	}
	cs, _, _ = f.s.db.GetConfigState(context.Background(), "encryption")
	if !cs.RestartRestored {
		t.Fatalf("启动重放成功须置 restart_restored: %+v", cs)
	}
	guard, _, _ := f.s.db.GetConfigState(context.Background(), "guard")
	if guard.RestartRestored {
		t.Fatalf("无持久值域不得虚标 restart_restored: %+v", guard)
	}
}

// TestGuardPutIncrementsDesiredVersion M1：保存推进版本（每次 +1），value
// 形状不变（admin_settings KV JSON 字段集不变，既有读方零破坏）。
func TestGuardPutIncrementsDesiredVersion(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	const body = `{"l1WindowSeconds":120,"l1MaxPerTx":5,"whitelistDefaultDeny":true}`
	for i := 1; i <= 2; i++ {
		st, out := f.call(t, http.MethodPut, "/api/v1/admin/settings/guard", body, true)
		if st != http.StatusOK {
			t.Fatalf("第 %d 次保存失败: %d %v", i, st, out)
		}
		cs, _, err := f.s.db.GetConfigState(ctx, "guard")
		if err != nil || cs.DesiredVersion != int64(i) || cs.PersistedVersion != int64(i) || cs.RuntimeVersion != int64(i) {
			t.Fatalf("第 %d 次保存后版本须 %d/%d/%d: %+v %v", i, i, i, i, cs, err)
		}
		if cs.RuntimeStatus != "applied" {
			t.Fatalf("本地域保存即三态同进 applied: %+v", cs)
		}
		block, ok := out["configState"].(map[string]any)
		if !ok {
			t.Fatalf("PUT 响应须带版本块: %v", out)
		}
		assertVersionsEqual(t, block, float64(i), "guard PUT 响应")
	}
	// value 形状不变：KV JSON 仅 GuardConfig 三字段（旧读方零破坏）。
	raw, ok, err := f.s.settingGet(ctx, settingsKeyGuard)
	if err != nil || !ok {
		t.Fatalf("KV 读取: %v %v", ok, err)
	}
	var probe map[string]any
	if err := json.Unmarshal([]byte(raw), &probe); err != nil {
		t.Fatal(err)
	}
	if len(probe) != 3 {
		t.Fatalf("value 形状漂移: %v", probe)
	}
	for _, k := range []string{"L1Window", "L1MaxPerTx", "WhitelistDefaultDeny"} {
		if _, ok := probe[k]; !ok {
			t.Fatalf("value 字段缺失 %s: %v", k, probe)
		}
	}
}

// TestReconcileIdempotentPerVersion M2：同版本重发命中重放；版本推进后新键。
func TestReconcileIdempotentPerVersion(t *testing.T) {
	f := newFixture(t)
	if st, _ := f.call(t, http.MethodPut, "/api/v1/admin/settings/guard",
		`{"l1WindowSeconds":120,"l1MaxPerTx":5,"whitelistDefaultDeny":true}`, true); st != http.StatusOK {
		t.Fatal(st)
	}
	// 未知域拒收；设备域试点域已开通（M3-4，WAVE5-T2a）——试点域按设备分支
	// 处置（未知设备=404），未立卡 field-group（扩域逐域立卡）维持 400。
	if st, out := f.call(t, http.MethodPost, "/api/v1/admin/settings/unknown_domain/reconcile", "", true); st != http.StatusBadRequest {
		t.Fatalf("未知域须 400: %d %v", st, out)
	}
	if st, out := f.call(t, http.MethodPost, "/api/v1/admin/settings/device.d1.float_window/reconcile", "", true); st != http.StatusBadRequest {
		t.Fatalf("非试点 field-group 须 400（扩域逐域立卡）: %d %v", st, out)
	}
	if st, out := f.call(t, http.MethodPost, "/api/v1/admin/settings/device.d1.runtime_window/reconcile", "", true); st != http.StatusNotFound {
		t.Fatalf("试点域未知设备须 404（设备域分支开通，M3-4）: %d %v", st, out)
	}
	st, out := f.call(t, http.MethodPost, "/api/v1/admin/settings/guard/reconcile", "", true)
	if st != http.StatusOK || out["replay"] != false || out["reconciled"] != true {
		t.Fatalf("首次收敛失败: %d %v", st, out)
	}
	// 同版本重发：幂等键命中 → replay=true，版本不变。
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/settings/guard/reconcile", "", true)
	if st != http.StatusOK || out["replay"] != true {
		t.Fatalf("同版本重发须命中重放: %d %v", st, out)
	}
	// 保存推进版本（1→2）后收敛：新键（replay=false）。
	if st, _ := f.call(t, http.MethodPut, "/api/v1/admin/settings/guard",
		`{"l1WindowSeconds":180,"l1MaxPerTx":7,"whitelistDefaultDeny":false}`, true); st != http.StatusOK {
		t.Fatal(st)
	}
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/settings/guard/reconcile", "", true)
	if st != http.StatusOK || out["replay"] != false {
		t.Fatalf("版本推进后须新键收敛: %d %v", st, out)
	}
	versions := out["versions"].(map[string]any)
	if versions["desired"] != float64(2) || versions["persisted"] != float64(2) {
		t.Fatalf("收敛后版本: %v", versions)
	}
}

// TestReconcileFailureStaysPending M2：失败保持 pending + config_reconcile_
// failed 审计，不自动重试（无后台重试路径——再触发仍失败仍 pending）。
func TestReconcileFailureStaysPending(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	if st, _ := f.call(t, http.MethodPut, "/api/v1/admin/settings/guard",
		`{"l1WindowSeconds":120,"l1MaxPerTx":5,"whitelistDefaultDeny":true}`, true); st != http.StatusOK {
		t.Fatal(st)
	}
	// 构造 pending + 损坏 KV：desired SQL 推到 2（模拟收敛滞后），KV 值损坏。
	if _, err := f.s.db.Exec(ctx, `UPDATE config_state SET desired_version=2 WHERE domain='guard'`); err != nil {
		t.Fatal(err)
	}
	if _, err := f.s.db.Exec(ctx, `UPDATE admin_settings SET value='corrupt-not-json' WHERE key='guard_config'`); err != nil {
		t.Fatal(err)
	}
	st, out := f.call(t, http.MethodPost, "/api/v1/admin/settings/guard/reconcile", "", true)
	if st != http.StatusConflict {
		t.Fatalf("损坏 KV 收敛须 409: %d %v", st, out)
	}
	cs, _, _ := f.s.db.GetConfigState(ctx, "guard")
	if cs.DesiredVersion != 2 || cs.PersistedVersion != 1 || cs.RuntimeVersion != 1 {
		t.Fatalf("失败须保持 pending（desired>persisted 不推进）: %+v", cs)
	}
	rows, err := f.s.db.QueryDump(ctx, `SELECT kind FROM audit_log WHERE kind='config_reconcile_failed'`)
	if err != nil || len(rows) != 1 {
		t.Fatalf("config_reconcile_failed 审计: %v %v", rows, err)
	}
	// 不自动重试：再次触发仍失败、审计再记一行（人工触发留痕），状态仍 pending。
	st, _ = f.call(t, http.MethodPost, "/api/v1/admin/settings/guard/reconcile", "", true)
	if st != http.StatusConflict {
		t.Fatal(st)
	}
	cs, _, _ = f.s.db.GetConfigState(ctx, "guard")
	if cs.PersistedVersion != 1 || cs.RuntimeVersion != 1 {
		t.Fatalf("重复失败仍不得推进: %+v", cs)
	}
	// 修复 KV 后人工再触发 → 收敛成功，pending 消除。
	if _, err := f.s.db.Exec(ctx,
		`UPDATE admin_settings SET value='{"L1Window":120000000000,"L1MaxPerTx":5,"WhitelistDefaultDeny":true}' WHERE key='guard_config'`); err != nil {
		t.Fatal(err)
	}
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/settings/guard/reconcile", "", true)
	if st != http.StatusOK {
		t.Fatalf("修复后收敛须成功: %d %v", st, out)
	}
	cs, _, _ = f.s.db.GetConfigState(ctx, "guard")
	if cs.DesiredVersion != 2 || cs.PersistedVersion != 2 || cs.RuntimeVersion != 2 {
		t.Fatalf("修复后须收敛 2/2/2: %+v", cs)
	}
}
