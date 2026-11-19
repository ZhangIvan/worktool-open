package api

// 307 配置快照拉取面回归（2026-11-19 生产收敛 WF1）：
// GET /api/v2/device-config——设备凭据认证、只读投影、fail-closed 数据失配。
// 快照形状=601 载荷减 type（domain+version=desired+runtimeWindow 三键）。

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/gateway"
	"cn.worktool.open/server/internal/store/sqlite"
)

func deviceConfigTestDevice(t *testing.T, f *openapiFixture, device string) string {
	t.Helper()
	sum := sha256.Sum256([]byte("synthetic-snapshot-token:" + device))
	token := hex.EncodeToString(sum[:])
	err := f.db.UpsertDevice(context.Background(), sqlite.Device{DeviceID: device,
		DeviceName: "synthetic", Ed25519PublicKey: "synthetic-key:" + device, DeviceX25519Public: strings.Repeat("1", 64),
		TokenHash: sha256Hex(token), TokenVersion: 1, Status: "active", PairedAt: *f.now, UpdatedAt: *f.now})
	if err != nil {
		t.Fatal(err)
	}
	f.api.Hub.PutCred(&gateway.LiveCred{DeviceID: device, TokenHex: token, TokenVersion: 1})
	return token
}


// seedDeviceConfigDesired 镜像 PUT 保存面写 KV+desired（真实施储路径）。
func seedDeviceConfigDesired(t *testing.T, f *openapiFixture, domain, value string) {
	t.Helper()
	ctx := context.Background()
	tx, err := f.db.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, `INSERT INTO admin_settings(key,value,updated_ms) VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_ms=excluded.updated_ms`,
		domain, value, time.Now().UTC().UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if err = f.db.BumpDeviceConfigDesiredTx(ctx, tx, domain, time.Now().UTC()); err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(); err != nil {
		t.Fatal(err)
	}
}

func deviceConfigSnapshotRequest(f *openapiFixture, device, token string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(http.MethodGet, "/api/v2/device-config", nil)
	r.Header.Set("X-Device-ID", device)
	r.Header.Set("Authorization", "Bearer "+token)
	w := httptest.NewRecorder()
	f.api.HandleDeviceConfigSnapshot(w, r)
	return w
}

// 合法凭据 + desired 已登记 → 快照投影 desired 版本与 KV 期望值；只读（版本不推进）。
func TestDeviceConfigSnapshotServesDesiredDomain(t *testing.T) {
	f := newOpenAPIFixture(t)
	device := "device-snap-01"
	token := deviceConfigTestDevice(t, f, device)
	seedDeviceConfigDesired(t, f, "device."+device+".runtime_window", `{"enabled":true,"startMinute":480,"endMinute":1320}`)
	w := deviceConfigSnapshotRequest(f, device, token)
	if w.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", w.Code, w.Body.String())
	}
	var resp struct {
		DeviceID string `json:"deviceId"`
		Domains  []struct {
			Domain        string          `json:"domain"`
			Version       int64           `json:"version"`
			RuntimeWindow json.RawMessage `json:"runtimeWindow"`
		} `json:"domains"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	if resp.DeviceID != device || len(resp.Domains) != 1 || resp.Domains[0].Domain != "runtime_window" ||
		resp.Domains[0].Version != 1 || string(resp.Domains[0].RuntimeWindow) != `{"enabled":true,"startMinute":480,"endMinute":1320}` {
		t.Fatalf("snapshot mismatch: %+v", resp)
	}
	// 只读：再次拉取版本不变（无推进副作用）。
	w2 := deviceConfigSnapshotRequest(f, device, token)
	if w2.Code != http.StatusOK || !strings.Contains(w2.Body.String(), `"version":1`) {
		t.Fatalf("second pull changed: %d %s", w2.Code, w2.Body.String())
	}
}

// 未登记期望（desired=0/无行）→ 空 domains（设备侧=诚实失败保持旧配置）。
func TestDeviceConfigSnapshotEmptyWithoutDesired(t *testing.T) {
	f := newOpenAPIFixture(t)
	device := "device-snap-02"
	token := deviceConfigTestDevice(t, f, device)
	w := deviceConfigSnapshotRequest(f, device, token)
	if w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"domains":[]`) {
		t.Fatalf("status=%d body=%s", w.Code, w.Body.String())
	}
}

// 无凭据/错凭据/未知设备 → 401（不区分原因，防探测）。
func TestDeviceConfigSnapshotRejectsBadCredentials(t *testing.T) {
	f := newOpenAPIFixture(t)
	device := "device-snap-03"
	token := deviceConfigTestDevice(t, f, device)
	cases := []struct {
		name, device, token string
	}{
		{"anonymous", device, ""},
		{"wrong token", device, strings.Repeat("a", 64)},
		{"unknown device", "device-unknown-xx", token},
	}
	for _, tc := range cases {
		r := httptest.NewRequest(http.MethodGet, "/api/v2/device-config", nil)
		r.Header.Set("X-Device-ID", tc.device)
		if tc.token != "" {
			r.Header.Set("Authorization", "Bearer "+tc.token)
		}
		w := httptest.NewRecorder()
		f.api.HandleDeviceConfigSnapshot(w, r)
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("%s: status=%d", tc.name, w.Code)
		}
	}
}

// 非 GET 方法 → 405。
func TestDeviceConfigSnapshotMethodGuard(t *testing.T) {
	f := newOpenAPIFixture(t)
	device := "device-snap-04"
	token := deviceConfigTestDevice(t, f, device)
	r := httptest.NewRequest(http.MethodPost, "/api/v2/device-config", nil)
	r.Header.Set("X-Device-ID", device)
	r.Header.Set("Authorization", "Bearer "+token)
	w := httptest.NewRecorder()
	f.api.HandleDeviceConfigSnapshot(w, r)
	if w.Code != http.StatusMethodNotAllowed {
		t.Fatalf("status=%d", w.Code)
	}
}

// 影子行在而 KV 缺失（数据失配）→ 500 fail-closed，不投影伪快照。
func TestDeviceConfigSnapshotFailsClosedOnKvMismatch(t *testing.T) {
	f := newOpenAPIFixture(t)
	device := "device-snap-05"
	token := deviceConfigTestDevice(t, f, device)
	seedDeviceConfigDesired(t, f, "device."+device+".runtime_window", `{"enabled":true,"startMinute":0,"endMinute":1439}`)
	// 人为制造失配：删除 KV 保留 config_state 行。
	if _, err := f.db.Exec(context.Background(), `DELETE FROM admin_settings WHERE key = ?`, "device."+device+".runtime_window"); err != nil {
		t.Fatal(err)
	}
	w := deviceConfigSnapshotRequest(f, device, token)
	if w.Code != http.StatusInternalServerError || !strings.Contains(w.Body.String(), "CONFIG_UNAVAILABLE") {
		t.Fatalf("status=%d body=%s", w.Code, w.Body.String())
	}
}
