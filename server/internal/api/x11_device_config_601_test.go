package api

// X11 四模式矩阵补 601 行（WAVE5-T2a，M3-4 设备域试点）：601 设备运行时段配置
// 下发在四种部署形态（M0 legacy / M1 D2 / M2 registry / M3 组合）下的行为——
// 提交面均放行入队（L0：设备本地配置写，非 retained 面、非保留面 opt-in 面、
// 非 L2 审批面）；registry/组合装配下与一切指令同尺走归属门链（OwnerScope 缺
// 失=拒，真实 robot scope=放行）。601 结果帧（type>509 扩展段单点）被
// wire.IsExecResult 识别（6xx 回执同构 ExecCallbackBean，602+ 未登记不识别）。

import (
	"context"
	"encoding/json"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

const x11Config601Payload = `{"type":601,"domain":"runtime_window","version":1,"runtimeWindow":{"enabled":true,"startMinute":480,"endMinute":1320}}`

// ensureM2RegistryIdentity：M2（registry 且 d2 关闭）走 fixture 早退路径，不含
// robot/绑定身份链——此处按同型补齐（admin 登记 robot + 配对设备 + 绑定 + robot
// 令牌），使 601 可携真实 owner scope 提交。
func ensureM2RegistryIdentity(t *testing.T, db *sqlite.DB) {
	t.Helper()
	ctx := context.Background()
	now := time.Now()
	if err := db.InsertAPIToken(ctx, x11AdminHash, sqlite.ReservedAdminScopeRobotID, "default", now); err != nil {
		t.Fatal(err)
	}
	if err := db.RegisterRobotCandidate(ctx, x11AdminHash, x11RobotA, now); err != nil {
		t.Fatal(err)
	}
	if err := db.RegisterDevicePair(ctx,
		sqlite.Device{DeviceID: x11DeviceID, Status: "active", Ed25519PublicKey: "synthetic-key-x11", DeviceX25519Public: "synthetic-x", TokenHash: "synthetic-hash-x11", TokenVersion: 1, PairedAt: now},
		sqlite.Session{SessionID: "synthetic-pair-x11-m2", DeviceID: x11DeviceID, CreatedAt: now}); err != nil {
		t.Fatal(err)
	}
	if _, err := db.ChangeRobotBindingCandidate(ctx, x11AdminHash, x11RobotA, x11DeviceID, false, now); err != nil {
		t.Fatal(err)
	}
	if err := db.InsertAPIToken(ctx, sha256Hex(x11OpenAPIRawA), x11RobotA, "default", now); err != nil {
		t.Fatal(err)
	}
}

// submit601 在指定装配下提交 601（registry 装配携真实 robot owner scope——与
// 一切业务指令同链；非 registry 装配无归属门）。
func submit601(t *testing.T, s *Server, db *sqlite.DB, registry bool) scheduler.SubmitResult {
	t.Helper()
	req := scheduler.SubmitRequest{
		Tenant: "default", Actor: "x11-config-601", Operation: "x11config601",
		Key: "config-601-" + time.Now().Format("150405.000000000"),
		Target: x11DeviceID, CommandType: 601, Payload: x11Config601Payload,
	}
	if registry {
		token, ok, err := db.GetAPIToken(context.Background(), sha256Hex(x11OpenAPIRawA))
		if err != nil || !ok {
			t.Fatal(err, ok)
		}
		req.OwnerScope = sqlite.AuthenticatedCommandAdmissionScope(token)
	}
	res, err := s.Pipeline.Submit(context.Background(), req)
	if err != nil {
		t.Fatalf("601 提交失败: %v", err)
	}
	return res
}

// TestX11DeploymentMatrix601Row：四模式行为行——M0/M1（无 registry）直接入队；
// M2/M3 registry 装配下真实 robot scope 入队（缺 scope=归属门拒，与一切指令同
// 尺不放宽）；入队指令 risk=L0（分级表已实现名单内）。
func TestX11DeploymentMatrix601Row(t *testing.T) {
	modes := []struct {
		name     string
		registry bool
		d2       bool
	}{
		{name: "M0-legacy", registry: false, d2: false},
		{name: "M1-d2", registry: false, d2: true},
		{name: "M2-registry", registry: true, d2: false},
		{name: "M3-combined", registry: true, d2: true},
	}
	for _, mode := range modes {
		t.Run(mode.name, func(t *testing.T) {
			s, db, _, _ := x11CombinedFixture(t, mode.registry, mode.d2)
			if mode.registry && !mode.d2 {
				ensureM2RegistryIdentity(t, db)
			}
			res := submit601(t, s, db, mode.registry)
			if res.State != "queued" {
				t.Fatalf("601 四模式均应入队（L0 非门拒面）: %+v", res)
			}
			cmd, ok, err := db.GetCommand(context.Background(), res.CommandID)
			if err != nil || !ok {
				t.Fatal(err, ok)
			}
			if cmd.CommandType != 601 || cmd.RiskClass != "L0" {
				t.Fatalf("入队指令须 601/L0: %+v", cmd)
			}
			// registry 装配无 scope 拒（归属门不因配置指令放宽）。
			if mode.registry {
				_, err := s.Pipeline.Submit(context.Background(), scheduler.SubmitRequest{
					Tenant: "default", Actor: "x11-config-601", Operation: "x11config601-noscope",
					Key: "config-601-noscope-" + time.Now().Format("150405.000000000"),
					Target: x11DeviceID, CommandType: 601, Payload: x11Config601Payload,
				})
				if err == nil {
					t.Fatal("registry 装配下缺 OwnerScope 的 601 不得放行（归属门同尺）")
				}
			}
		})
	}
}

// Test601ExecResultFrameRecognized：601 结果帧（ExecCallbackBean 同构，type=601
// >509 上游段）被 wire.IsExecResult 识别并可解码 configAck；602+（未登记）不
// 识别（6xx 段单点白名单，防整段裸放）。
func Test601ExecResultFrameRecognized(t *testing.T) {
	items := []json.RawMessage{json.RawMessage(`{"type":601,"errorCode":0,"timeCost":3,"metaJson":"{\"dispatchId\":\"c1\",\"configAck\":{\"domain\":\"runtime_window\",\"version\":1}}"}`)}
	if !wire.IsExecResult(items[0]) {
		t.Fatal("601 结果帧须被 IsExecResult 识别（6xx 设备配置段回执同构）")
	}
	r, err := wire.DecodeExecResult(items[0])
	if err != nil {
		t.Fatal(err)
	}
	claim, present, cerr := wire.ConfigAckClaimFromResult(r)
	if cerr != nil || !present || claim == nil || claim.Domain != "runtime_window" || claim.Version != 1 {
		t.Fatalf("configAck 解析: claim=%v present=%v err=%v", claim, present, cerr)
	}
	// 未登记 602：不识别（防 6xx 整段裸放）。
	unregistered := json.RawMessage(`{"type":602,"errorCode":0,"timeCost":1}`)
	if wire.IsExecResult(unregistered) {
		t.Fatal("602（未登记）不得被识别为执行结果")
	}
	// 非 601 回执携带 configAck 字样：不解析不授信（present=false）。
	other := json.RawMessage(`{"type":203,"errorCode":0,"metaJson":"{\"configAck\":{\"domain\":\"runtime_window\",\"version\":9}}"}`)
	r2, _ := wire.DecodeExecResult(other)
	if _, present, _ := wire.ConfigAckClaimFromResult(r2); present {
		t.Fatal("非 601 回执的 configAck 字样不得授信")
	}
}
