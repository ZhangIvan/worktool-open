// S9 设备暂停门回归（2026-11-10 语义统一）：REST 面 /openapi/v1 与 compat 面
// /wework/sendRawMessage 向 paused 设备提交 → 409 + 兼容码 101019；
// active 设备照常受理；compat Deps 未注入 DevicePaused（旧装配）行为不变。
// 与管理面 handleCommandSubmit 同语义（此前仅管理面有门、兼容面静默入队）。
package api

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

func upsertGateDevice(t *testing.T, f *openapiFixture, status string) {
	t.Helper()
	ctx := context.Background()
	at := time.Date(2026, 11, 10, 0, 0, 0, 0, time.UTC)
	if err := f.db.UpsertDevice(ctx, sqlite.Device{
		DeviceID: "device-s9-gate", RobotID: f.robot, Status: status,
		TokenHash: "synthetic", TokenVersion: 1, PairedAt: at,
	}); err != nil {
		t.Fatal(err)
	}
}

func TestOpenAPIDevicePausedGate(t *testing.T) {
	f := newOpenAPIFixture(t)
	body := `{"type":203,"roomType":1,"targetRoom":"合成外部群","receivedContent":"S9 门回归","at":[],"atList":[]}`

	// active：照常受理（queued/dryrun 皆可；此处非 dryrun → queued）
	upsertGateDevice(t, f, "active")
	status, env := f.post(t, body, nil)
	if status != http.StatusOK {
		t.Fatalf("active 设备提交应受理：HTTP=%d env=%v", status, env)
	}

	// paused：409 + 101019
	upsertGateDevice(t, f, "paused")
	f.idemSeq++
	status, env = f.post(t, body, nil)
	if status != http.StatusConflict {
		t.Fatalf("paused 设备提交应 409：HTTP=%d env=%v", status, env)
	}
	if code, _ := env["code"].(float64); int(code) != 101019 {
		t.Fatalf("paused 门兼容码应为 101019：env=%v", env)
	}

	// 恢复 active 后可再次提交（恢复语义；换载荷避开 101014 入队去重——首条仍在队列）
	upsertGateDevice(t, f, "active")
	f.idemSeq++
	status, env = f.post(t,
		`{"type":203,"roomType":1,"targetRoom":"合成外部群","receivedContent":"S9 门回归-恢复后重发","at":[],"atList":[]}`, nil)
	if status != http.StatusOK {
		t.Fatalf("恢复 active 后应受理：HTTP=%d env=%v", status, env)
	}
}

func TestOpenAPIDevicePausedGateUnknownDeviceUnaffected(t *testing.T) {
	// 无设备行的纯 v1 命名空间机器人：不拦截（与管理面 resolveDeviceForTarget ok=false 同语义）
	f := newOpenAPIFixture(t)
	body := `{"type":203,"roomType":1,"targetRoom":"合成外部群","receivedContent":"无设备行不拦","at":[],"atList":[]}`
	status, env := f.post(t, body, nil)
	if status != http.StatusOK {
		t.Fatalf("无设备行提交不应被暂停门拦截：HTTP=%d env=%v", status, env)
	}
}

func TestCompatDevicePausedGate(t *testing.T) {
	f := newOpenAPIFixture(t)
	upsertGateDevice(t, f, "paused")
	req, err := http.NewRequest(http.MethodPost, f.srv.URL+"/wework/sendRawMessage?robotId="+f.robot,
		strings.NewReader(`{"socketType":2,"list":[{"type":203,"roomType":1,"targetRoom":"合成群","receivedContent":"compat 门","at":[],"atList":[]}]}`))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+f.token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusConflict {
		t.Fatalf("compat 面 paused 设备应 409：HTTP=%d", resp.StatusCode)
	}
	var env map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&env)
	if code, _ := env["code"].(float64); int(code) != 101019 {
		t.Fatalf("compat 面兼容码应为 101019：env=%v", env)
	}
}
