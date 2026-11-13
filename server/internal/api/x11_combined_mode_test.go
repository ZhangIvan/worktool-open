package api

// X11（2026-11-13；W6 复核通过后转正）：D2 × ImmutableRobotOwnership 组合模式
// 行为矩阵。组合面消费端逐项验证：
//   - retained 家族（503/505/506/507、239 附 504）→ 既有 D2 接纳链放行（归属校验不放宽）；
//   - 非 retained 家族（511/512/513/515、普通 504）→ 组合与纯 registry 部署一致拒绝；
//   - 纯 registry 部署（D2 关闭）行为与 4d8a153 基线逐字节一致（全量拒绝）；
//   - 纯 D2 部署（registry 关闭）行为不变。
// 直接方法级测试（真 SQLite + 真调度/留存装配；无网络、无设备会话）。

import (
	"context"
	"encoding/json"
	"errors"
	"net/http/httptest"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
)

const (
	x11AdminHash = "x11-admin-hash"
	x11RobotA    = "x11-robot"
	x11RobotB    = "x11-robot-b"
	x11DeviceID  = "x11-device"
	// 与 cmd/x11-seed 的令牌口径一致（api 测试内自铸第二把 robot 令牌）。
	x11OpenAPIRawA = "x11-openapi-raw-token"
	x11OpenAPIRawB = "x11-openapi-raw-token-b"
)

func x11CombinedFixture(t *testing.T, registry bool, d2 bool) (*Server, *sqlite.DB, context.Context, *sqlite.QueryRetention) {
	t.Helper()
	s, db := newEventsServer(t)
	s.Machine = statemachine.Default()
	s.Pipeline = scheduler.New(db, s.Machine)
	now := time.Now()
	if registry {
		if err := db.EnableImmutableRobotOwnershipCandidate(context.Background()); err != nil {
			t.Fatal(err)
		}
	}
	if !d2 {
		return s, db, nil, nil
	}
	q, err := db.OpenRuntimeQueryRetention(context.Background(), true, "", "", true)
	if err != nil {
		t.Fatal(err)
	}
	if err = s.EnableQueryRetention(q); err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	if registry {
		// registry 装配下的合法身份链：配对不带 robot_id（candidate fence 拒绝
		// 携带绑定的 upsert）→ 显式登记机器人 → ChangeRobotBindingCandidate 绑定。
		if err = db.InsertAPIToken(ctx, x11AdminHash, sqlite.ReservedAdminScopeRobotID, "default", now); err != nil {
			t.Fatal(err)
		}
		if err = db.RegisterRobotCandidate(ctx, x11AdminHash, x11RobotA, now); err != nil {
			t.Fatal(err)
		}
		if err = db.RegisterDevicePair(ctx,
			sqlite.Device{DeviceID: x11DeviceID, Status: "active", Ed25519PublicKey: "synthetic-key-x11", DeviceX25519Public: "synthetic-x", TokenHash: "synthetic-hash-x11", TokenVersion: 1, PairedAt: now},
			sqlite.Session{SessionID: "synthetic-pair-x11", DeviceID: x11DeviceID, CreatedAt: now}); err != nil {
			t.Fatal(err)
		}
		if _, err = db.ChangeRobotBindingCandidate(ctx, x11AdminHash, x11RobotA, x11DeviceID, false, now); err != nil {
			t.Fatal(err)
		}
		if err = db.InsertAPIToken(ctx, sha256Hex(x11OpenAPIRawA), x11RobotA, "default", now); err != nil {
			t.Fatal(err)
		}
		owner, found, err := db.CurrentPairingOwnerTx(ctx, nil, x11DeviceID)
		if err != nil || !found {
			t.Fatal(owner, err)
		}
		ctx = sqlite.WithPairingOwner(ctx, owner)
	} else {
		ctx = queryPairFixture(t, db, x11DeviceID, x11RobotA, now)
	}
	return s, db, ctx, q
}

func x11Enroll(t *testing.T, db *sqlite.DB, ctx context.Context, id string, typ int, payload string) {
	t.Helper()
	if err := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: "x11-device", CommandType: typ, Payload: payload, State: "running", CreatedAt: time.Now().UTC()}); err != nil {
		t.Fatal(err)
	}
}

// 组合模式：retained 503/506 走 D2 接纳链成功；511/普通 504 保持拒绝；
// 无 pairing-owner 会话归属的 retained 推送同样被 D2 链拒绝（校验未放宽）。
func TestX11CombinedModeRetainedAdmittedOrdinaryRejected(t *testing.T) {
	s, db, ctx, q := x11CombinedFixture(t, true, true)
	if !db.ImmutableRobotOwnershipEnabled() {
		t.Fatal("registry assembly missing")
	}
	x11Enroll(t, db, ctx, "x11-cmd-503", 503, `{"type":503}`)
	x11Enroll(t, db, ctx, "x11-cmd-506", 506, `{"type":506}`)

	// retained 503/506：经 D2 链接纳（enrollment + pairing owner + 当前归属复核）。
	body503 := json.RawMessage(`{"type":503,"name":"synthetic","corporation":"","alias":"","gender":"","job":"","phone":"","showName":"","sumInfo":"","workSign":""}`)
	if ok, err := s.HandleQueryResult(ctx, "x11-device", "x11-cmd-503", body503); err != nil || !ok {
		t.Fatalf("retained 503 in combined mode: ok=%v err=%v", ok, err)
	}
	if ok, err := s.HandleQueryResult(ctx, "x11-device", "x11-cmd-506", json.RawMessage(`{"type":506,"corpList":["x11"]}`)); err != nil || !ok {
		t.Fatalf("retained 506 in combined mode: ok=%v err=%v", ok, err)
	}
	if _, err := q.Record(context.Background(), "x11-device", "x11-cmd-503", time.Now(), false); err != nil {
		t.Fatal(err)
	}

	// 非 retained 家族：组合模式下保持 registry 拒绝（运行时降级项）。
	for _, item := range []string{
		`{"type":511,"messageId":"m","date":"d","meetingInfoList":[{"x":1}]}`,
		`{"type":515,"groupName":"g","groupRemark":"r"}`,
		`{"type":504,"qrcode":"plain"}`,
		`not-json`,
	} {
		if ok, err := s.HandleQueryResult(ctx, "x11-device", "", json.RawMessage(item)); !errors.Is(err, sqlite.ErrEventProvenanceCandidate) || ok {
			t.Fatalf("ordinary push %q must stay registry-rejected in combined mode: ok=%v err=%v", item, ok, err)
		}
	}

	// 无会话归属的 retained 推送：D2 链自身拒绝（ErrQueryEventOwnerMissing），不放宽。
	if ok, err := s.HandleQueryResult(context.Background(), "x11-device", "x11-cmd-503", body503); !errors.Is(err, sqlite.ErrQueryEventOwnerMissing) || ok {
		t.Fatalf("retained without pairing owner must fail owner check: ok=%v err=%v", ok, err)
	}

	// 未 enrollment 的 retained 推送：D2 链拒绝（无既有归属可对账）。
	if ok, err := s.HandleQueryResult(ctx, "x11-device", "x11-unknown", body503); err == nil || ok {
		t.Fatalf("unretained/unenrolled command must not admit: ok=%v err=%v", ok, err)
	}
}

// 组合模式：239 附 504（精确 extraText 标记）经 D2 链接纳；普通 504 拒绝。
func TestX11CombinedMode239AttachedAdmitted(t *testing.T) {
	s, db, ctx, _ := x11CombinedFixture(t, true, true)
	bindRobotCallback(t, db, "x11-robot", 0, "http://localhost/x11-qr")
	x11Enroll(t, db, ctx, "x11-cmd-239", 239, `{"type":239}`)
	if ok, err := s.HandleQueryResult(ctx, "x11-device", "x11-cmd-239", json.RawMessage(qr239Body)); err != nil || !ok {
		t.Fatalf("239 attached 504 in combined mode: ok=%v err=%v", ok, err)
	}
	if ok, err := s.HandleQueryResult(ctx, "x11-device", "", json.RawMessage(`{"type":504,"qrcode":"plain"}`)); !errors.Is(err, sqlite.ErrEventProvenanceCandidate) || ok {
		t.Fatalf("plain 504 must stay rejected: ok=%v err=%v", ok, err)
	}
}

// 纯 registry 部署（D2 关闭）：行为与基线一致——一切查询推送拒绝。
func TestX11PureRegistryModeUnchanged(t *testing.T) {
	s, _, _, _ := x11CombinedFixture(t, true, false)
	for _, item := range []string{
		`{"type":503,"corpList":["x"]}`,
		`{"type":506,"corpList":["x"]}`,
		`{"type":511,"messageId":"m","date":"d","meetingInfoList":[{"x":1}]}`,
		qr239Body,
		`not-json`,
	} {
		if ok, err := s.HandleQueryResult(context.Background(), "x11-device", "cmd", json.RawMessage(item)); !errors.Is(err, sqlite.ErrEventProvenanceCandidate) || ok {
			t.Fatalf("pure registry mode must reject all pushes (%q): ok=%v err=%v", item, ok, err)
		}
	}
}

// 纯 D2 部署（registry 关闭）：retained 家族照常接纳；普通 511 推送不再被
// ErrEventProvenanceCandidate 拒绝（走普通 outbox 面，与基线一致）。
func TestX11PureD2ModeUnchanged(t *testing.T) {
	s, _, ctx, _ := x11CombinedFixture(t, false, true)
	x11Enroll(t, s.DB, ctx, "x11-cmd-503", 503, `{"type":503}`)
	body503 := json.RawMessage(`{"type":503,"name":"synthetic","corporation":"","alias":"","gender":"","job":"","phone":"","showName":"","sumInfo":"","workSign":""}`)
	if ok, err := s.HandleQueryResult(ctx, "x11-device", "x11-cmd-503", body503); err != nil || !ok {
		t.Fatalf("retained 503 in pure D2 mode: ok=%v err=%v", ok, err)
	}
	ok, err := s.HandleQueryResult(ctx, "x11-device", "", json.RawMessage(`{"type":511,"messageId":"m","date":"d","meetingInfoList":[{"x":1}]}`))
	if errors.Is(err, sqlite.ErrEventProvenanceCandidate) {
		t.Fatalf("pure D2 mode must not apply registry rejection to ordinary pushes")
	}
	if err != nil || !ok {
		t.Fatalf("ordinary 511 in pure D2 mode should enqueue via outbox: ok=%v err=%v", ok, err)
	}
}

// ---- W6 整改：组合模式重绑定/撤销竞态下 retained 与 candidate 归属交叉验证 ----
//
// 交付文件 P1 转正条件：验证 token 重绑/撤销发生在 retained 查询接纳与
// candidate 校验之间时，两条归属链各自按冻结快照裁决、不交叉污染：
//   场景A（重绑定竞态）：提交后设备重绑 robot B →
//     - D2 retained 接纳：frozen pairing-owner(A) ≠ 当前归属(B) → ErrQueryOwnerChanged 拒绝；
//     - candidate 重放：B 被拒（captured owner A）、A 仍可重放（captured 快照权威，
//       重绑不迁移命令）；结果可见性与 exec_result 投递路由同样只认 A。
//   场景B（撤销竞态）：提交后吊销 robot A 令牌 →
//     - D2 retained 接纳：pairing-owner 归属未变 → 照常接纳（D2 链不消费 api_tokens）；
//     - candidate 面：吊销令牌的提交/重放被拒（事务内 scope 复核）；
//     - candidate 归属快照不受吊销影响（仍为 A，无污染、无迁移）。

// x11RaceEnroll 经真实提交链落一条 506：OwnerScope 门 →
// InsertCommandWithRobotOwnerCandidate（candidate 快照）→ 同事务 D2 enrollment。
func x11RaceEnroll(t *testing.T, s *Server, rawToken, idemKey string) string {
	t.Helper()
	ctx := context.Background()
	token, ok, err := s.DB.GetAPIToken(ctx, sha256Hex(rawToken))
	if err != nil || !ok {
		t.Fatal(err, ok)
	}
	res, err := s.Pipeline.Submit(ctx, scheduler.SubmitRequest{
		OwnerScope: sqlite.AuthenticatedCommandAdmissionScope(token),
		Tenant:     "default", Actor: "openapi:" + x11RobotA, Operation: "x11race",
		Key: idemKey, Target: x11DeviceID, CommandType: 506, Payload: `{"type":506}`, RiskClass: "L0",
	})
	if err != nil || res.State != "queued" {
		t.Fatalf("race enroll submit: res=%+v err=%v", res, err)
	}
	return res.CommandID
}

func x11RaceReplay(t *testing.T, s *Server, rawToken, idemKey string) error {
	t.Helper()
	ctx := context.Background()
	token, ok, err := s.DB.GetAPIToken(ctx, sha256Hex(rawToken))
	if err != nil || !ok {
		t.Fatal(err, ok)
	}
	_, err = s.Pipeline.Submit(ctx, scheduler.SubmitRequest{
		OwnerScope: sqlite.AuthenticatedCommandAdmissionScope(token),
		Tenant:     "default", Actor: "openapi:" + x11RobotA, Operation: "x11race",
		Key: idemKey, Target: x11DeviceID, CommandType: 506, Payload: `{"type":506}`, RiskClass: "L0",
	})
	return err
}

func x11RaceResultStatus(t *testing.T, s *Server, rawToken, robot, commandID string) int {
	t.Helper()
	r := httptest.NewRequest("GET", "http://synthetic.invalid/openapi/v1/robots/"+robot+"/commands/"+commandID, nil)
	r.SetPathValue("robotId", robot)
	r.SetPathValue("commandId", commandID)
	r.Header.Set("Authorization", "Bearer "+rawToken)
	w := httptest.NewRecorder()
	s.HandleOpenAPIResult(w, r)
	return w.Code
}

func TestX11CombinedOwnershipRaceCrossValidation(t *testing.T) {
	ctx := context.Background()
	now := time.Now()

	t.Run("rebind race between retained admission and candidate checks", func(t *testing.T) {
		s, db, pairCtx, _ := x11CombinedFixture(t, true, true)
		// 竞态对手 robot B：显式登记 + 令牌（登记先于任何绑定/回调行，满足冲突检查）。
		if err := db.RegisterRobotCandidate(ctx, x11AdminHash, x11RobotB, now); err != nil {
			t.Fatal(err)
		}
		if err := db.InsertAPIToken(ctx, sha256Hex(x11OpenAPIRawB), x11RobotB, "default", now); err != nil {
			t.Fatal(err)
		}

		const key = "x11-race-rebind"
		cmdID := x11RaceEnroll(t, s, x11OpenAPIRawA, key)
		if owner, known, err := db.CommandRobotOwnerCandidate(ctx, cmdID); err != nil || !known || owner != x11RobotA {
			t.Fatalf("candidate owner snapshot: %s %v %v", owner, known, err)
		}
		rows, err := db.QueryDump(ctx, `SELECT COUNT(*) FROM query_retention_enrollment_v1 WHERE command_id=?`, cmdID)
		if err != nil || len(rows) != 1 || rows[0][0] != "1" {
			t.Fatalf("D2 enrollment missing: %v %v", rows, err)
		}

		// 竞态窗口在管理面被结构性关闭：未决指令（queued）期间任何重绑/解绑都被
		// robotBindingQuiescent 拒绝（ErrRobotBindingBlocked）——重绑定竞态对
		// 合法管理路径不可达，这是第一层防线，须固化断言。
		if _, err := db.ChangeRobotBindingCandidate(ctx, x11AdminHash, x11RobotA, x11DeviceID, true, now); !errors.Is(err, sqlite.ErrRobotBindingBlocked) {
			t.Fatalf("unbind during unresolved command must be blocked, got: %v", err)
		}
		if _, err := db.ChangeRobotBindingCandidate(ctx, x11AdminHash, x11RobotB, x11DeviceID, false, now); !errors.Is(err, sqlite.ErrRobotBindingBlocked) && !errors.Is(err, sqlite.ErrRobotBindingConflict) {
			t.Fatalf("rebind during unresolved command must be blocked or conflict, got: %v", err)
		}

		// 第二层防线（对抗性历史直改，沿用既有测试纪律的 deliberate adversarial
		// mutation）：绕过管理面直接改 devices.robot_id 后，D2 链与 candidate 链
		// 仍各自按冻结快照裁决、不交叉污染。
		if _, err := db.Exec(ctx, `UPDATE devices SET robot_id=? WHERE device_id=?`, x11RobotB, x11DeviceID); err != nil {
			t.Fatal(err)
		}

		// D2 retained 接纳：frozen enrollment owner(A) ≠ 当前 pairing owner(B) → 拒绝。
		if ok, err := s.HandleQueryResult(pairCtx, x11DeviceID, cmdID, json.RawMessage(`{"type":506,"corpList":["race"]}`)); !errors.Is(err, sqlite.ErrQueryOwnerChanged) || ok {
			t.Fatalf("retained admission after rebind must fail owner check: ok=%v err=%v", ok, err)
		}

		// candidate 重放：B（今日映射）被拒；A（captured 快照）仍可重放。
		if err := x11RaceReplay(t, s, x11OpenAPIRawB, key); !errors.Is(err, sqlite.ErrCommandRobotOwnerCandidate) {
			t.Fatalf("rebind must not transfer replay to today's robot: err=%v", err)
		}
		if err := x11RaceReplay(t, s, x11OpenAPIRawA, key); err != nil {
			t.Fatalf("captured owner replay must survive rebind: err=%v", err)
		}

		// 结果可见性：重绑后 B 404、A 200（allowed 只认 candidate 快照）。
		if code := x11RaceResultStatus(t, s, x11OpenAPIRawB, x11RobotB, cmdID); code != 404 {
			t.Fatalf("robot B must not see A's command: %d", code)
		}
		if code := x11RaceResultStatus(t, s, x11OpenAPIRawA, x11RobotA, cmdID); code != 200 {
			t.Fatalf("robot A must retain visibility: %d", code)
		}

		// exec_result 投递路由：只认 captured owner A 的 type=1 回调。
		bindRobotCallback(t, db, x11RobotA, 1, "http://synthetic.invalid/a")
		bindRobotCallback(t, db, x11RobotB, 1, "http://synthetic.invalid/b")
		worker, err := NewOutboxWorker(db, OutboxConfig{}, testLogger{t})
		if err != nil {
			t.Fatal(err)
		}
		if err := db.EnqueueOutbox(ctx, nil, "exec_result", cmdID, json.RawMessage(`{"errorCode":0}`), now); err != nil {
			t.Fatal(err)
		}
		url, err := worker.callbackURLFor(ctx, sqlite.OutboxItem{CommandID: cmdID, Kind: "exec_result"})
		if err != nil || url != "http://synthetic.invalid/a" {
			t.Fatalf("exec_result routing must follow captured owner A: url=%q err=%v", url, err)
		}
		// candidate 快照未被重绑污染。
		if owner, known, err := db.CommandRobotOwnerCandidate(ctx, cmdID); err != nil || !known || owner != x11RobotA {
			t.Fatalf("candidate snapshot polluted by rebind: %s %v %v", owner, known, err)
		}
	})

	t.Run("revocation race between retained admission and candidate checks", func(t *testing.T) {
		s, db, pairCtx, _ := x11CombinedFixture(t, true, true)
		const key = "x11-race-revoke"
		cmdID := x11RaceEnroll(t, s, x11OpenAPIRawA, key)

		// 竞态注入：吊销 robot A 全部令牌（openapi 令牌随之失效）。
		if _, err := db.RevokeAuthorizedAdminRobotTokens(ctx, x11AdminHash, x11RobotA, now); err != nil {
			t.Fatal(err)
		}

		// D2 retained 接纳：归属链 = pairing-owner（设备凭据），不消费 api_tokens → 照常接纳。
		if ok, err := s.HandleQueryResult(pairCtx, x11DeviceID, cmdID, json.RawMessage(`{"type":506,"corpList":["race"]}`)); err != nil || !ok {
			t.Fatalf("token revocation must not break pairing-owner retained admission: ok=%v err=%v", ok, err)
		}

		// candidate 面：吊销令牌的重放与新提交都被拒（事务内 scope 复核 status）。
		if err := x11RaceReplay(t, s, x11OpenAPIRawA, key); !errors.Is(err, sqlite.ErrCommandRobotOwnerCandidate) {
			t.Fatalf("revoked token replay must be rejected: err=%v", err)
		}
		if err := db.InsertAPIToken(ctx, sha256Hex("x11-openapi-rotated-raw"), x11RobotA, "default", now); err != nil {
			t.Fatal(err)
		}
		if code := x11RaceResultStatus(t, s, "x11-openapi-rotated-raw", x11RobotA, cmdID); code != 200 {
			t.Fatalf("re-issued robot-A token must see captured-owner command: %d", code)
		}

		// 快照不受吊销影响（仍为 A；无迁移、无污染）。
		if owner, known, err := db.CommandRobotOwnerCandidate(ctx, cmdID); err != nil || !known || owner != x11RobotA {
			t.Fatalf("candidate snapshot polluted by revocation: %s %v %v", owner, known, err)
		}
	})
}
