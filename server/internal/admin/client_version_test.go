package admin

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"net/http"
	"testing"
)

func TestDeviceClientVersionProjection(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	d := sqlite.Device{DeviceID: "version-device", Status: "active", TokenVersion: 1, TokenHash: "token-one", Ed25519PublicKey: "key-one", PairedAt: *f.now, UpdatedAt: *f.now}
	if err := f.db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	check := func(want string) {
		t.Helper()
		status, body := f.call(t, http.MethodGet, "/api/v1/admin/devices", "", true)
		if status != 200 {
			t.Fatal(status)
		}
		item := body["devices"].([]any)[0].(map[string]any)
		if item["clientVersion"] != want {
			t.Fatalf("version got %v want %q", item, want)
		}
		if want == "" && item["clientVersionReportedAtMs"] != float64(0) {
			t.Fatal(item)
		}
	}
	check("")
	if err := f.db.RecordClientVersion(ctx, d.DeviceID, 1, "token-one", "0.1.0-lab", *f.now); err != nil {
		t.Fatal(err)
	}
	check("0.1.0-lab")
	d.Ed25519PublicKey = "key-two"
	d.TokenHash = "token-two"
	if err := f.db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	check("")
	if err := f.db.RecordClientVersion(ctx, d.DeviceID, 1, "token-one", "late", *f.now); err == nil {
		t.Fatal("old identity late write accepted")
	}
	if err := f.db.RecordClientVersion(ctx, d.DeviceID, 1, "token-two", "new", *f.now); err != nil {
		t.Fatal(err)
	}
	check("new")
	d.TokenVersion = 2
	if err := f.db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	check("")
	if err := f.db.RecordClientVersion(ctx, d.DeviceID, 1, "token-one", "stale", *f.now); err == nil {
		t.Fatal("stale token accepted")
	}
	check("")
	if err := f.db.RecordClientVersion(ctx, d.DeviceID, 2, "token-two", "", *f.now); err != nil {
		t.Fatal(err)
	}
	check("")
}
