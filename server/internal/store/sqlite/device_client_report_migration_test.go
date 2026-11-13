package sqlite

// v7 迁移（device_client_reports 企微版本两列）半迁移状态重启收敛回归
// （W6 审计 LOW finding）：首列 ALTER 成功、次列失败（未登记 v7）的库，重启
// 后必须由 migrateWecomVersionReports 探测缺列补齐再登记，杜绝「已登记 v7 但
// wecom_reported_at 永久缺失 → 301 落库持续静默失败」。注：SQLite DDL 本身
// 支持事务（v8 起迁移已单事务化，见 migration_integrity.go）；v7 保留逐列探测
// 恢复策略，本回归锁定其收敛性。

import (
	"context"
	"path/filepath"
	"testing"
	"time"
)

// halfMigratedWecomDB 构造半迁移库：完整 v7 库 → 摘除 v7 登记 + DROP 指定列
// （等价于「该列的 ALTER 从未完成」的历史状态）。
func halfMigratedWecomDB(t *testing.T, dropColumn string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "wt-half-wecom.db")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	raw, err := openRawCronDB(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := raw.Exec(`DELETE FROM schema_migrations WHERE version IN (7,8,9,10,11); ALTER TABLE device_client_reports DROP COLUMN ` + dropColumn); err != nil {
		t.Fatalf("构造半迁移库（DROP %s）: %v", dropColumn, err)
	}
	if err := raw.Close(); err != nil {
		t.Fatal(err)
	}
	return path
}

func wecomColumnsPresent(t *testing.T, db *DB) (bool, bool) {
	t.Helper()
	rows, err := db.QueryDump(context.Background(),
		`SELECT COUNT(*) FROM pragma_table_info('device_client_reports') WHERE name='wecom_version'`)
	if err != nil || len(rows) != 1 {
		t.Fatalf("探测 wecom_version 失败: %v %v", rows, err)
	}
	rows2, err := db.QueryDump(context.Background(),
		`SELECT COUNT(*) FROM pragma_table_info('device_client_reports') WHERE name='wecom_reported_at'`)
	if err != nil || len(rows2) != 1 {
		t.Fatalf("探测 wecom_reported_at 失败: %v %v", rows2, err)
	}
	return rows[0][0] == "1", rows2[0][0] == "1"
}

// TestWecomVersionMigrationConvergesFromHalfMigration：两个方向的半迁移
// （仅缺 wecom_reported_at / 仅缺 wecom_version）重启后均收敛——缺列补齐、
// v7 登记、301 落库功能恢复。
func TestWecomVersionMigrationConvergesFromHalfMigration(t *testing.T) {
	for _, tc := range []struct {
		name       string
		dropColumn string
	}{
		{"missing_wecom_reported_at", "wecom_reported_at"},
		{"missing_wecom_version", "wecom_version"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			path := halfMigratedWecomDB(t, tc.dropColumn)
			db, err := Open(path)
			if err != nil {
				t.Fatalf("半迁移库重启打开失败（未收敛）: %v", err)
			}
			defer func() { _ = db.Close() }()
			hasVersion, hasReportedAt := wecomColumnsPresent(t, db)
			if !hasVersion || !hasReportedAt {
				t.Fatalf("重启后缺列未补齐: wecom_version=%v wecom_reported_at=%v", hasVersion, hasReportedAt)
			}
			rows, err := db.QueryDump(context.Background(), `SELECT MAX(version) FROM schema_migrations`)
			if err != nil || len(rows) != 1 || rows[0][0] != "11" {
				t.Fatalf("收敛后迁移版本应为 11（v7 收敛 + v8 批次 + v9 时区 + v10 token scope + v11 config 三态）: %v %v", rows, err)
			}
			// 收敛后 301 落库功能可用（不再是静默失败）。
			ctx := context.Background()
			now := time.Now().UTC()
			if err := db.UpsertDevice(ctx, Device{DeviceID: "half-migration-device", Status: "active", TokenVersion: 1, TokenHash: "tok", Ed25519PublicKey: "key", PairedAt: now, UpdatedAt: now}); err != nil {
				t.Fatal(err)
			}
			if err := db.RecordWecomVersion(ctx, "half-migration-device", 1, "tok", "4.1.31", now); err != nil {
				t.Fatalf("收敛后 301 企微版本落库失败: %v", err)
			}
			rows, err = db.QueryDump(ctx, `SELECT wecom_version FROM device_client_reports WHERE device_id='half-migration-device'`)
			if err != nil || len(rows) != 1 || rows[0][0] != "4.1.31" {
				t.Fatalf("落库终值异常: %v %v", rows, err)
			}
			// 幂等：收敛后的完整库再次重启不重复迁移、不破坏数据。
			if err := db.Close(); err != nil {
				t.Fatal(err)
			}
			db2, err := Open(path)
			if err != nil {
				t.Fatalf("收敛库二次重启失败: %v", err)
			}
			defer func() { _ = db2.Close() }()
			rows, err = db2.QueryDump(ctx, `SELECT wecom_version FROM device_client_reports WHERE device_id='half-migration-device'`)
			if err != nil || len(rows) != 1 || rows[0][0] != "4.1.31" {
				t.Fatalf("二次重启后数据漂移: %v %v", rows, err)
			}
		})
	}
}
