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
	if err := f.db.RecordClientVersion(ctx, d.DeviceID, 1, "token-one", "app-0.2.0", *f.now); err != nil {
		t.Fatal(err)
	}
	check("app-0.2.0", "4.1.27")
	// 旧 token 会话的 301 快照不落（fence 同 client_version 口径）。
	if err := f.db.RecordWecomVersion(ctx, d.DeviceID, 1, "token-x", "9.9.9", *f.now); err == nil {
		t.Fatal("stale token wecom write accepted")
	}
	check("app-0.2.0", "4.1.27")
	// 重复 301（UPSERT）单行收敛，值不变。
	if err := f.db.RecordWecomVersion(ctx, d.DeviceID, 1, "token-one", "4.1.27", *f.now); err != nil {
		t.Fatal(err)
	}
	check("app-0.2.0", "4.1.27")
	// 重配对（身份/凭据变更）后旧快照不再投影——如实「未上报」。
	d.Ed25519PublicKey = "key-two"
	d.TokenHash = "token-two"
	if err := f.db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	check("", "")
}
