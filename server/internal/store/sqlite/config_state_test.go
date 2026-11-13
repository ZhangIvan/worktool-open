// T3.10 config_state 迁移回填锁测（docs/17 §4.7 M1）：admin_settings 既有 KV
// 域回填 1/1/1 applied、无值域 0/0/0 applied（默认态）；admin_settings 表
// 缺席（fresh DB sqlite 先开）跳过不报错。
package sqlite

import (
	"context"
	"path/filepath"
	"testing"
	"time"
)

func nowMilli() time.Time { return time.Now().UTC() }

func TestConfigStateMigrationBackfillFromAdminSettings(t *testing.T) {
	dsn := filepath.Join(t.TempDir(), "wt-config.db")
	ctx := context.Background()
	db, err := Open(dsn)
	if err != nil {
		t.Fatal(err)
	}
	// 构造 v10 旧形状 + 既有 KV：guard 有值、encryption 无值、event_callbacks 有值。
	for _, stmt := range []string{
		`CREATE TABLE IF NOT EXISTS admin_settings (key TEXT PRIMARY KEY, value TEXT NOT NULL, updated_ms INTEGER NOT NULL)`,
		`INSERT INTO admin_settings(key,value,updated_ms) VALUES ('guard_config','{"L1Window":60000000000,"L1MaxPerTx":10}',111)`,
		`INSERT INTO admin_settings(key,value,updated_ms) VALUES ('event_callback_config','{"pushEventCallback":true,"pushImage":false}',222)`,
		`DELETE FROM schema_migrations WHERE version=11`,
		`DROP TABLE config_state`,
	} {
		if _, err := db.Exec(ctx, stmt); err != nil {
			t.Fatalf("构造失败 %q: %v", stmt, err)
		}
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	db2, err := Open(dsn)
	if err != nil {
		t.Fatalf("旧形状库迁移 v11 失败: %v", err)
	}
	defer db2.Close()
	guard, ok, err := db2.GetConfigState(ctx, "guard")
	if err != nil || !ok {
		t.Fatalf("guard 行缺失: %v %v", ok, err)
	}
	if guard.DesiredVersion != 1 || guard.PersistedVersion != 1 || guard.RuntimeVersion != 1 || guard.RuntimeStatus != "applied" {
		t.Fatalf("guard 有值域须回填 1/1/1 applied: %+v", guard)
	}
	if !guard.PersistedMs.Valid || guard.PersistedMs.Int64 != 111 {
		t.Fatalf("guard persisted_ms 须取 KV updated_ms: %+v", guard.PersistedMs)
	}
	enc, ok, _ := db2.GetConfigState(ctx, "encryption")
	if !ok || enc.DesiredVersion != 0 || enc.PersistedVersion != 0 || enc.RuntimeVersion != 0 || enc.RuntimeStatus != "applied" {
		t.Fatalf("encryption 无值域须 0/0/0 applied（默认态运行）: %+v", enc)
	}
	ev, ok, _ := db2.GetConfigState(ctx, "event_callbacks")
	if !ok || ev.DesiredVersion != 1 || ev.PersistedVersion != 1 || ev.RuntimeVersion != 1 {
		t.Fatalf("event_callbacks 有值域须 1/1/1: %+v", ev)
	}
	// 登记严格相邻：v1..v11。
	reg, err := db2.QueryDump(ctx, `SELECT version FROM schema_migrations ORDER BY version`)
	if err != nil || len(reg) != 11 {
		t.Fatalf("迁移登记须为 v1..v11: %v %v", reg, err)
	}
	// 幂等：再跑一次回填不动既有行（版本不漂移）。
	if err := db2.EnsureLocalConfigStateTx(ctx, nil); err != nil {
		t.Fatal(err)
	}
	guard2, _, _ := db2.GetConfigState(ctx, "guard")
	if guard2.DesiredVersion != 1 {
		t.Fatalf("幂等回填不得推进版本: %+v", guard2)
	}
}

// TestConfigStateAdvanceMonotonic 版本推进单调：保存推进三版同进；重启恢复
// 标记不回退版本；收敛对齐 desired 不回退。
func TestConfigStateAdvanceMonotonic(t *testing.T) {
	db, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = db.Close() }()
	ctx := context.Background()
	if err := db.EnsureLocalConfigStateTx(ctx, nil); err != nil {
		t.Fatal(err)
	}
	if err := db.AdvanceConfigDesiredTx(ctx, nil, "guard", nowMilli()); err != nil {
		t.Fatal(err)
	}
	cs, _, _ := db.GetConfigState(ctx, "guard")
	if cs.DesiredVersion != 1 || cs.PersistedVersion != 1 || cs.RuntimeVersion != 1 {
		t.Fatalf("首存须 1/1/1: %+v", cs)
	}
	if cs.RestartRestored {
		t.Fatal("保存后 restart_restored 须清零（重放证据只属启动）")
	}
	if err := db.AdvanceConfigDesiredTx(ctx, nil, "guard", nowMilli()); err != nil {
		t.Fatal(err)
	}
	cs, _, _ = db.GetConfigState(ctx, "guard")
	if cs.DesiredVersion != 2 || cs.PersistedVersion != 2 || cs.RuntimeVersion != 2 {
		t.Fatalf("再存须 2/2/2: %+v", cs)
	}
	if err := db.MarkConfigRestartRestored(ctx, "guard", nowMilli()); err != nil {
		t.Fatal(err)
	}
	cs, _, _ = db.GetConfigState(ctx, "guard")
	if !cs.RestartRestored || cs.RuntimeVersion != 2 {
		t.Fatalf("启动恢复标记: %+v", cs)
	}
	// 收敛（同版本）：不回退不漂移。
	if err := db.ReconcileConfigTx(ctx, nil, "guard", nowMilli()); err != nil {
		t.Fatal(err)
	}
	cs2, _, _ := db.GetConfigState(ctx, "guard")
	if cs2.DesiredVersion != 2 || cs2.PersistedVersion != 2 || cs2.RuntimeVersion != 2 {
		t.Fatalf("收敛后须保持 2/2/2: %+v", cs2)
	}
}
