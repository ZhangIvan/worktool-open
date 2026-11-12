package admin

// W2C（CAP-VERSION P4）：/api/v1/admin/devices 投影企微版本——来源=301 环境
// 快照 workVersion 落库（device_client_reports.wecom_version），与 hello 观察
// 的 client_version 同行不同列、互不覆盖；重配对/token fence 与 client_version
// 同口径。

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"net/http"
	"testing"
)

func TestDeviceWecomVersionProjection(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	d := sqlite.Device{DeviceID: "wecom-device", Status: "active", TokenVersion: 1, TokenHash: "token-one", Ed25519PublicKey: "key-one", PairedAt: *f.now, UpdatedAt: *f.now}
	if err := f.db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	check := func(wantClient, wantWecom string) {
		t.Helper()
		status, body := f.call(t, http.MethodGet, "/api/v1/admin/devices", "", true)
		if status != 200 {
			t.Fatal(status)
		}
		item := body["devices"].([]any)[0].(map[string]any)
		if item["clientVersion"] != wantClient || item["wecomVersion"] != wantWecom {
			t.Fatalf("projection got client=%v wecom=%v want client=%q wecom=%q", item["clientVersion"], item["wecomVersion"], wantClient, wantWecom)
		}
		if wantWecom == "" && item["wecomVersionReportedAtMs"] != float64(0) {
			t.Fatal(item)
		}
	}
	check("", "")
	// hello 观察与 301 快照同表互不覆盖。
	if err := f.db.RecordClientVersion(ctx, d.DeviceID, 1, "token-one", "app-0.1.0", *f.now); err != nil {
		t.Fatal(err)
	}
	if err := f.db.RecordWecomVersion(ctx, d.DeviceID, 1, "token-one", "4.1.27", *f.now); err != nil {
		t.Fatal(err)
	}
	check("app-0.1.0", "4.1.27")
	// 新 hello 接管（同 token 会话周期重启/App 升级重连）：hello 是本行身份
	// 观察权威且无企微承载字段——wecom 两列一并复位为未上报，待本会话的
	// 301 快照（端侧会话建立必发）重新落库（W6 审计 MEDIUM 修复语义）。
	if err := f.db.RecordClientVersion(ctx, d.DeviceID, 1, "token-one", "app-0.2.0", *f.now); err != nil {
		t.Fatal(err)
	}
	check("app-0.2.0", "")
	// 本会话 301 快照到达后恢复投影。
	if err := f.db.RecordWecomVersion(ctx, d.DeviceID, 1, "token-one", "4.1.28", *f.now); err != nil {
		t.Fatal(err)
	}
	check("app-0.2.0", "4.1.28")
	// 旧 token 会话的 301 快照不落（fence 同 client_version 口径）。
	if err := f.db.RecordWecomVersion(ctx, d.DeviceID, 1, "token-x", "9.9.9", *f.now); err == nil {
		t.Fatal("stale token wecom write accepted")
	}
	check("app-0.2.0", "4.1.28")
	// 重复 301（UPSERT）单行收敛，值不变。
	if err := f.db.RecordWecomVersion(ctx, d.DeviceID, 1, "token-one", "4.1.28", *f.now); err != nil {
		t.Fatal(err)
	}
	check("app-0.2.0", "4.1.28")
	// 重配对（身份/凭据变更）后旧快照不再投影——如实「未上报」。
	d.Ed25519PublicKey = "key-two"
	d.TokenHash = "token-two"
	if err := f.db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	check("", "")
}

// TestDeviceWecomVersionNoResidueAcrossRePairing（W6 审计 MEDIUM 回归）：旧身份
// 301 快照落库后同 device_id 换身份重配对，新身份 hello 接管（UPSERT UPDATE
// 分支刷新行身份列）——旧行残留的企微版本不得被投影为新身份的观察；新身份
// 301 到达后投影新值。
func TestDeviceWecomVersionNoResidueAcrossRePairing(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	d := sqlite.Device{DeviceID: "wecom-repair-device", Status: "active", TokenVersion: 1, TokenHash: "token-one", Ed25519PublicKey: "key-one", PairedAt: *f.now, UpdatedAt: *f.now}
	if err := f.db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	// 旧身份：hello + 301 环境快照（企微版本 4.1.27）。
	if err := f.db.RecordClientVersion(ctx, d.DeviceID, 1, "token-one", "app-old", *f.now); err != nil {
		t.Fatal(err)
	}
	if err := f.db.RecordWecomVersion(ctx, d.DeviceID, 1, "token-one", "4.1.27", *f.now); err != nil {
		t.Fatal(err)
	}
	// 同 device_id 重配对：新身份/新凭据。
	d.Ed25519PublicKey = "key-two"
	d.TokenHash = "token-two"
	if err := f.db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	// 新身份 hello 接管：行身份列被刷新为新身份（JOIN 此刻匹配本行）——
	// 残留的旧身份企微版本必须在接管时清零，不得投影 4.1.27。
	if err := f.db.RecordClientVersion(ctx, d.DeviceID, 1, "token-two", "app-new", *f.now); err != nil {
		t.Fatal(err)
	}
	status, body := f.call(t, http.MethodGet, "/api/v1/admin/devices", "", true)
	if status != 200 {
		t.Fatal(status)
	}
	item := body["devices"].([]any)[0].(map[string]any)
	if item["clientVersion"] != "app-new" || item["wecomVersion"] != "" || item["wecomVersionReportedAtMs"] != float64(0) {
		t.Fatalf("新身份 hello 接管后旧身份企微版本残留投影: %v", item)
	}
	// 新身份 301 快照到达：投影新值（恢复路径完整）。
	if err := f.db.RecordWecomVersion(ctx, d.DeviceID, 1, "token-two", "4.1.30", *f.now); err != nil {
		t.Fatal(err)
	}
	_, body = f.call(t, http.MethodGet, "/api/v1/admin/devices", "", true)
	item = body["devices"].([]any)[0].(map[string]any)
	if item["clientVersion"] != "app-new" || item["wecomVersion"] != "4.1.30" {
		t.Fatalf("新身份 301 后投影异常: %v", item)
	}
}
