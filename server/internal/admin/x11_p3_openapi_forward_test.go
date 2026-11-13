package admin

// X11-P3（DEC-3，2026-11-14 WAVE4-L2）：registry/组合装配（ImmutableRobotOwnership）
// 下管理台指令提交改走 OpenAPI 通道——服务端拦截改转发（以登记 robot 身份铸造
// 服务端内部短期凭据，经 AuthenticatedCommandAdmissionScope 走与真实 OpenAPI
// 提交完全相同的归属门链）；普通模式行为不变。本测试锁定：
//  1. 普通模式：提交 201、无 channel 字段、零 owner 归属行、零转发凭据铸造；
//  2. registry 模式（未绑定目标）→ 409 OPENAPI_FORWARD_UNAVAILABLE；
//  3. registry 模式（登记+绑定后）→ 201 channel=openapi-forward，指令归属快照
//     robot_id=登记 robot，转发凭据（scope=robot、短期过期）提交后即吊销，
//     铸造+转发审计在案；
//  4. 同幂等键重放 → 重放命中（新铸凭据经 ValidateCommandReplayOwner 归属一致）；
//  5. v1: 前缀目标 → 409 OPENAPI_FORWARD_UNSUPPORTED（归属门结构性要求）；
//  6. 目标绑定未登记 robot → 404 ROBOT_NOT_REGISTERED（铸造路径注册校验）。
import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

func x11p3Count(t *testing.T, f *mutationNoSocketFixture, sql string) string {
	t.Helper()
	got := mutationNoSocketCount(t, f, sql)
	return got
}

func TestX11P3AdminSubmitForwardsThroughOpenAPIChannel(t *testing.T) {
	f := newMutationNoSocketFixture(t)
	ctx := context.Background()
	// 普通模式与 registry 模式各用一台设备：普通模式的 queued 指令会让绑定
	// 静默门（robotBindingQuiescent）阻断后续绑定——分开设备避免交叉污染。
	for _, dev := range []string{"device-x11p3-normal", "device-x11p3"} {
		if err := f.db.UpsertDevice(ctx, sqlite.Device{DeviceID: dev, Status: "active", PairedAt: time.Unix(100, 0)}); err != nil {
			t.Fatal(err)
		}
	}

	// 1. 普通模式不变：无 channel 字段、零 owner 归属行、零转发凭据铸造。
	w := f.record("POST", "/api/v1/admin/commands",
		`{"target":"device-x11p3-normal","type":503,"params":{},"idempotencyKey":"x11p3-normal-1"}`)
	if w.Code != http.StatusCreated {
		t.Fatalf("普通模式提交应 201，got %d %s", w.Code, w.Body.String())
	}
	var normal map[string]any
	if err := json.Unmarshal(w.Body.Bytes(), &normal); err != nil {
		t.Fatal(err)
	}
	if _, has := normal["channel"]; has {
		t.Fatalf("普通模式不得携带 channel 字段：%v", normal)
	}
	if got := x11p3Count(t, f, `SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='command_robot_owner_candidate'`); got != "0" {
		t.Fatalf("普通模式未启用 registry 装配，归属表不应存在，got %s", got)
	}
	if got := x11p3Count(t, f, `SELECT COUNT(*) FROM audit_log WHERE kind='admin_openapi_forward_token_issued'`); got != "0" {
		t.Fatalf("普通模式不得铸造转发凭据，got %s", got)
	}

	// 2. registry 模式、目标未绑定 robot → 409 OPENAPI_FORWARD_UNAVAILABLE。
	if err := f.db.EnableImmutableRobotOwnershipCandidate(ctx); err != nil {
		t.Fatal(err)
	}
	// 普通模式的指令无归属快照（启用装配不回填；ValidateCommandReplayOwner 语义）。
	if got := x11p3Count(t, f, `SELECT COUNT(*) FROM command_robot_owner_candidate`); got != "0" {
		t.Fatalf("普通模式指令不得有 owner 归属行，got %s", got)
	}
	w = f.record("POST", "/api/v1/admin/commands",
		`{"target":"device-x11p3","type":503,"params":{},"idempotencyKey":"x11p3-fwd-0"}`)
	if w.Code != http.StatusConflict || !strings.Contains(w.Body.String(), "OPENAPI_FORWARD_UNAVAILABLE") {
		t.Fatalf("未绑定目标应 409 OPENAPI_FORWARD_UNAVAILABLE，got %d %s", w.Code, w.Body.String())
	}

	// 登记 + 绑定（与真实运维路径一致：管理台 robots 面）。
	if w := f.record("POST", "/api/v1/admin/robots", `{"robotId":"robot-x11p3"}`); w.Code != http.StatusCreated {
		t.Fatalf("登记 robot 应 201，got %d %s", w.Code, w.Body.String())
	}
	if w := f.record("POST", "/api/v1/admin/robots/robot-x11p3/binding", `{"deviceId":"device-x11p3"}`); w.Code != http.StatusOK {
		t.Fatalf("绑定应 200，got %d %s", w.Code, w.Body.String())
	}

	// 3. registry 模式转发受理：channel=openapi-forward + 归属快照 + 凭据即吊销 + 审计。
	w = f.record("POST", "/api/v1/admin/commands",
		`{"target":"device-x11p3","type":503,"params":{},"idempotencyKey":"x11p3-fwd-1"}`)
	if w.Code != http.StatusCreated {
		t.Fatalf("registry 模式转发提交应 201，got %d %s", w.Code, w.Body.String())
	}
	var fwd map[string]any
	if err := json.Unmarshal(w.Body.Bytes(), &fwd); err != nil {
		t.Fatal(err)
	}
	if fwd["channel"] != "openapi-forward" || fwd["forwardRobotId"] != "robot-x11p3" {
		t.Fatalf("响应应标注转发通道与归属 robot：%v", fwd)
	}
	commandID, _ := fwd["commandId"].(string)
	if commandID == "" {
		t.Fatalf("响应缺 commandId：%v", fwd)
	}
	if got := x11p3Count(t, f, `SELECT COUNT(*) FROM command_robot_owner_candidate WHERE command_id='`+commandID+`' AND robot_id='robot-x11p3' AND device_id='device-x11p3'`); got != "1" {
		t.Fatalf("owner 归属快照应落登记 robot（与 OpenAPI 提交同构），got %s", got)
	}
	if got := x11p3Count(t, f, `SELECT COUNT(*) FROM api_tokens WHERE robot_id='robot-x11p3' AND status='revoked' AND scope='robot' AND expires_ms>0`); got != "1" {
		t.Fatalf("转发凭据应恰好一枚且已吊销（scope=robot、短期过期），got %s", got)
	}
	if got := x11p3Count(t, f, `SELECT COUNT(*) FROM api_tokens WHERE robot_id='robot-x11p3' AND status='active'`); got != "0" {
		t.Fatalf("转发后不得残留 active 转发凭据，got %s", got)
	}
	if got := x11p3Count(t, f, `SELECT COUNT(*) FROM audit_log WHERE kind='admin_openapi_forward_token_issued' AND subject='robot-x11p3'`); got != "1" {
		t.Fatalf("转发凭据铸造应留审计，got %s", got)
	}
	if got := x11p3Count(t, f, `SELECT COUNT(*) FROM audit_log WHERE kind='admin_command_submitted' AND subject='`+commandID+`' AND detail LIKE '%channel=openapi-forward forwardRobot=robot-x11p3%'`); got != "1" {
		t.Fatalf("提交审计应含转发通道注记，got %s", got)
	}

	// 4. 同幂等键重放：新铸凭据经 ValidateCommandReplayOwner（归属一致）返回原指令。
	w = f.record("POST", "/api/v1/admin/commands",
		`{"target":"device-x11p3","type":503,"params":{},"idempotencyKey":"x11p3-fwd-1"}`)
	if w.Code != http.StatusCreated {
		t.Fatalf("幂等重放应 201，got %d %s", w.Code, w.Body.String())
	}
	var replay map[string]any
	if err := json.Unmarshal(w.Body.Bytes(), &replay); err != nil {
		t.Fatal(err)
	}
	if replay["replay"] != true || replay["commandId"] != commandID {
		t.Fatalf("重放应命中原指令（replay=true 同 commandId）：%v", replay)
	}
	if replay["channel"] != "openapi-forward" {
		t.Fatalf("registry 模式重放响应同样标注通道：%v", replay)
	}
	// 重放各铸一枚新凭据且同样即吊销：累计 revoked=2、active=0。
	if got := x11p3Count(t, f, `SELECT COUNT(*) FROM api_tokens WHERE robot_id='robot-x11p3' AND status='revoked'`); got != "2" {
		t.Fatalf("两次提交应累计两枚已吊销转发凭据，got %s", got)
	}
	if got := x11p3Count(t, f, `SELECT COUNT(*) FROM api_tokens WHERE robot_id='robot-x11p3' AND status='active'`); got != "0" {
		t.Fatalf("重放后仍不得残留 active 凭据，got %s", got)
	}

	// 5. v1: 前缀目标 → 409 OPENAPI_FORWARD_UNSUPPORTED。
	w = f.record("POST", "/api/v1/admin/commands",
		`{"target":"v1:robot-x11p3","type":503,"params":{},"idempotencyKey":"x11p3-fwd-v1"}`)
	if w.Code != http.StatusConflict || !strings.Contains(w.Body.String(), "OPENAPI_FORWARD_UNSUPPORTED") {
		t.Fatalf("v1: 目标应 409 OPENAPI_FORWARD_UNSUPPORTED，got %d %s", w.Code, w.Body.String())
	}

	// 6. 绑定未登记 robot（直接落库模拟漂移）→ 铸造路径注册校验 404 ROBOT_NOT_REGISTERED。
	if _, err := f.db.Exec(ctx, `UPDATE devices SET robot_id='robot-ghost' WHERE device_id='device-x11p3'`); err != nil {
		t.Fatal(err)
	}
	w = f.record("POST", "/api/v1/admin/commands",
		`{"target":"device-x11p3","type":503,"params":{},"idempotencyKey":"x11p3-fwd-ghost"}`)
	if w.Code != http.StatusNotFound || !strings.Contains(w.Body.String(), "ROBOT_NOT_REGISTERED") {
		t.Fatalf("未登记 robot 应 404 ROBOT_NOT_REGISTERED，got %d %s", w.Code, w.Body.String())
	}
	if got := x11p3Count(t, f, `SELECT COUNT(*) FROM commands WHERE command_type=503 AND target='device-x11p3'`); got != "1" {
		t.Fatalf("转发面全部失败路径不得入队指令（仅首条成功），got %s", got)
	}
}
