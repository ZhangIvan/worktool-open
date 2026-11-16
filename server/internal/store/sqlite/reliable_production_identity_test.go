package sqlite

import (
	"context"
	"testing"
)

// W11 Q2：生产可靠面新 DB 边界。RecoveryAuthorityRealm 供 boot 期 scope 验证
// （缺/半 schema ⇒ fail-closed）；RecoveryIncarnationForDevice 供留存记录归属
// 复验（无会话 token，凭据 join 围栏）。全部使用合成 hash，非任何真实凭据。

func TestRecoveryAuthorityRealmFailClosedWithoutNegotiatedPairing(t *testing.T) {
	db, _, _ := recoveryFixture(t)
	ctx := context.Background()
	if _, err := db.RecoveryAuthorityRealm(ctx); err == nil {
		t.Fatal("从未协商配对的库被放行")
	}
	if _, err := db.Exec(ctx, `CREATE TABLE recovery_authority(id INTEGER)`); err != nil {
		t.Fatal(err)
	}
	if _, err := db.RecoveryAuthorityRealm(ctx); err == nil {
		t.Fatal("半 schema 被放行（不得自动修复）")
	}
}

func TestRecoveryAuthorityRealmMatchesNegotiatedAssertion(t *testing.T) {
	db, d, s := recoveryFixture(t)
	ctx := context.Background()
	first, err := db.RegisterRecoveryPair(ctx, d, s)
	if err != nil {
		t.Fatal(err)
	}
	realm, err := db.RecoveryAuthorityRealm(ctx)
	if err != nil || realm != first.Realm {
		t.Fatalf("boot 验证 realm 与协商断言不等: %q vs %q err=%v", realm, first.Realm, err)
	}
	// 重配对不换 realm（库级常量）。
	d.TokenHash = "synthetic-hash-repair"
	s.SessionID = "synthetic-session-repair"
	second, err := db.RegisterRecoveryPair(ctx, d, s)
	if err != nil {
		t.Fatal(err)
	}
	if second.Realm != first.Realm {
		t.Fatal("重配对更换了 realm")
	}
	realm, err = db.RecoveryAuthorityRealm(ctx)
	if err != nil || realm != first.Realm {
		t.Fatalf("重配对后 realm 漂移: %q err=%v", realm, err)
	}
}

func TestRecoveryIncarnationForDeviceCredentialFence(t *testing.T) {
	db, d, s := recoveryFixture(t)
	ctx := context.Background()
	// 遗留设备（无 recovery_pairings 行）：零身份，不补造。
	if inc, err := db.RecoveryIncarnationForDevice(ctx, d.DeviceID); err != nil || inc != "" {
		t.Fatalf("遗留设备被登记身份: %q %v", inc, err)
	}
	first, err := db.RegisterRecoveryPair(ctx, d, s)
	if err != nil {
		t.Fatal(err)
	}
	inc, err := db.RecoveryIncarnationForDevice(ctx, d.DeviceID)
	if err != nil || inc != first.PairingIncarnation {
		t.Fatalf("协商设备解析失败: %q err=%v", inc, err)
	}
	// 换发（RenewSession CAS）：incarnation 连续保留；旧 tokenHash 无身份（凭据围栏）。
	s.SessionID = "synthetic-session-2"
	if err := db.RenewSession(ctx, d, "synthetic-hash-2", s); err != nil {
		t.Fatal(err)
	}
	if inc, err = db.RecoveryIncarnationForDevice(ctx, d.DeviceID); err != nil || inc != first.PairingIncarnation {
		t.Fatalf("换发破坏 incarnation 连续性: %q err=%v", inc, err)
	}
	if old, err := db.RecoveryIdentityFor(ctx, d.DeviceID, "synthetic-hash-1", 1); err != nil || old != nil {
		t.Fatalf("旧 tokenHash 仍能解析身份: %+v %v", old, err)
	}
	// 非 active 设备：无身份（留存记录复验围栏）。
	if _, err := db.Exec(ctx, `UPDATE devices SET status='paused' WHERE device_id=?`, d.DeviceID); err != nil {
		t.Fatal(err)
	}
	if inc, err = db.RecoveryIncarnationForDevice(ctx, d.DeviceID); err != nil || inc != "" {
		t.Fatalf("paused 设备保留身份: %q %v", inc, err)
	}
}

func TestRecoveryIncarnationForDeviceRePairRotates(t *testing.T) {
	db, d, s := recoveryFixture(t)
	ctx := context.Background()
	first, err := db.RegisterRecoveryPair(ctx, d, s)
	if err != nil {
		t.Fatal(err)
	}
	d.TokenHash = "synthetic-hash-repair"
	s.SessionID = "synthetic-session-repair"
	second, err := db.RegisterRecoveryPair(ctx, d, s)
	if err != nil {
		t.Fatal(err)
	}
	if second.PairingIncarnation == first.PairingIncarnation {
		t.Fatal("重配对未换 incarnation")
	}
	inc, err := db.RecoveryIncarnationForDevice(ctx, d.DeviceID)
	if err != nil || inc != second.PairingIncarnation {
		t.Fatalf("按设备复验未看到新 incarnation: %q err=%v", inc, err)
	}
	// 半 schema（只删一侧断言表）：fail-closed 返回错误（不静默空身份、不修复）。
	if _, err := db.Exec(ctx, `DROP TABLE recovery_pairings`); err != nil {
		t.Fatal(err)
	}
	if _, err := db.RecoveryIncarnationForDevice(ctx, d.DeviceID); err == nil {
		t.Fatal("半 schema 被放行")
	}
}
