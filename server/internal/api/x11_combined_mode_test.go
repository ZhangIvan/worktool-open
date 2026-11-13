package api

// X11（PROVISIONAL，2026-11-13）：D2 × ImmutableRobotOwnership 组合模式行为矩阵。
// 组合面消费端逐项验证：
//   - retained 家族（503/505/506/507、239 附 504）→ 既有 D2 接纳链放行（归属校验不放宽）；
//   - 非 retained 家族（511/512/513/515、普通 504）→ 组合与纯 registry 部署一致拒绝；
//   - 纯 registry 部署（D2 关闭）行为与 4d8a153 基线逐字节一致（全量拒绝）；
//   - 纯 D2 部署（registry 关闭）行为不变。
// 直接方法级测试（真 SQLite + 真调度/留存装配；无网络、无设备会话）。

import (
	"context"
	"encoding/json"
	"errors"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

func x11CombinedFixture(t *testing.T, registry bool, d2 bool) (*Server, *sqlite.DB, context.Context, *sqlite.QueryRetention) {
	t.Helper()
	s, db := newEventsServer(t)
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
		ctx = context.Background()
		adminHash := "x11-admin-hash"
		if err = db.InsertAPIToken(ctx, adminHash, sqlite.ReservedAdminScopeRobotID, "default", now); err != nil {
			t.Fatal(err)
		}
		if err = db.RegisterRobotCandidate(ctx, adminHash, "x11-robot", now); err != nil {
			t.Fatal(err)
		}
		if err = db.RegisterDevicePair(ctx,
			sqlite.Device{DeviceID: "x11-device", Status: "active", Ed25519PublicKey: "synthetic-key-x11", DeviceX25519Public: "synthetic-x", TokenHash: "synthetic-hash-x11", TokenVersion: 1, PairedAt: now},
			sqlite.Session{SessionID: "synthetic-pair-x11", DeviceID: "x11-device", CreatedAt: now}); err != nil {
			t.Fatal(err)
		}
		if _, err = db.ChangeRobotBindingCandidate(ctx, adminHash, "x11-robot", "x11-device", false, now); err != nil {
			t.Fatal(err)
		}
		owner, found, err := db.CurrentPairingOwnerTx(ctx, nil, "x11-device")
		if err != nil || !found {
			t.Fatal(owner, err)
		}
		ctx = sqlite.WithPairingOwner(ctx, owner)
	} else {
		ctx = queryPairFixture(t, db, "x11-device", "x11-robot", now)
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
