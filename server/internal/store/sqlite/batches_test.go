// T3.7 批量合同迁移锁测（docs/17 §1.7 M1）：旧行零值语义保持——v8 加列/建表
// 后既有指令行 batch_id=”/child_key=”/revision/sort_key 零值，队列排序与
// FIFO 语义不因迁移改变；半迁移（缺列）库重启收敛。
package sqlite

import (
	"context"
	"path/filepath"
	"testing"
	"time"
)

// TestBatchMigratePreservesLegacyRows 旧形状库（v7、无批量列/表）经 Open 迁移
// 到 v8：既有行保留且批量列取默认零值；再次 Open 幂等（已 v8 不重复登记）。
func TestBatchMigratePreservesLegacyRows(t *testing.T) {
	dsn := filepath.Join(t.TempDir(), "wt-legacy.db")
	ctx := context.Background()

	// 第一次打开：全量迁移到 v8，注入一条「旧行」（batch 列零值）。
	db, err := Open(dsn)
	if err != nil {
		t.Fatal(err)
	}
	legacyAt := time.Date(2026, 11, 1, 8, 0, 0, 0, time.UTC)
	if err := db.InsertCommand(ctx, nil, Command{
		CommandID: "cmd-legacy-1", Target: "dev-legacy-0001", CommandType: 303,
		Payload: `{"type":303}`, State: "queued", CreatedAt: legacyAt,
	}); err != nil {
		t.Fatal(err)
	}
	// 迁移版本登记断言（严格相邻推进：v1..v11 全登记；v9=cron 时区/v10=token
	// scope/v11=config 三态，T3.8~T3.10）。
	rows, err := db.QueryDump(ctx, `SELECT version FROM schema_migrations ORDER BY version`)
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 11 {
		t.Fatalf("迁移登记须为 v1..v11 共 11 行，got %d", len(rows))
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}

	// 回退到 v7 旧形状（v8 批次列/表 + v9 cron 时区列一并撤）：撤登记 +
	// 撤列/撤表（DROP COLUMN 模拟迁移前库）。
	db2, err := Open(dsn)
	if err != nil {
		t.Fatal(err)
	}
	for _, stmt := range []string{
		`DELETE FROM schema_migrations WHERE version IN (8,9,10,11)`,
		`DROP INDEX IF EXISTS idx_commands_batch`,
		`DROP TABLE IF EXISTS batches`,
		`ALTER TABLE commands DROP COLUMN batch_id`,
		`ALTER TABLE commands DROP COLUMN child_key`,
		`ALTER TABLE commands DROP COLUMN revision`,
		`ALTER TABLE commands DROP COLUMN sort_key`,
		`ALTER TABLE cron_jobs DROP COLUMN timezone`,
		`ALTER TABLE api_tokens DROP COLUMN scope`,
		`ALTER TABLE api_tokens DROP COLUMN expires_ms`,
		`ALTER TABLE api_tokens DROP COLUMN rotated_from`,
		`DROP TABLE IF EXISTS config_state`,
	} {
		if _, err := db2.Exec(ctx, stmt); err != nil {
			t.Fatalf("构造旧形状失败 %q: %v", stmt, err)
		}
	}
	if err := db2.Close(); err != nil {
		t.Fatal(err)
	}

	// 再次 Open：v8 迁移在旧形状上生效，旧行保留 + 零值语义。
	db3, err := Open(dsn)
	if err != nil {
		t.Fatalf("旧形状库迁移 v8 失败: %v", err)
	}
	defer db3.Close()
	cmd, ok, err := db3.GetCommand(ctx, "cmd-legacy-1")
	if err != nil || !ok {
		t.Fatalf("旧行丢失: ok=%v err=%v", ok, err)
	}
	if cmd.BatchID != "" || cmd.ChildKey != "" || cmd.Revision != 0 || cmd.SortKey != 0 {
		t.Fatalf("旧行批量列须零值（非批量指令现状语义）: %+v", cmd)
	}
	if !cmd.CreatedAt.Equal(legacyAt) {
		t.Fatalf("旧行 created_at 被迁移改写: %v != %v", cmd.CreatedAt, legacyAt)
	}
	// batches 表已建；commands 具备全部批量列（间接经 BatchCommands 可查）。
	if _, err := db3.BatchCommands(ctx, "no-such-batch"); err != nil {
		t.Fatalf("批次读路径不可用: %v", err)
	}
	// 队列 FIFO：旧行 sort_key=0 按 created_at 回落（不受排序公式影响）。
	queued, err := db3.QueuedForTarget(ctx, "dev-legacy-0001", 10)
	if err != nil || len(queued) != 1 || queued[0].CommandID != "cmd-legacy-1" {
		t.Fatalf("旧行队列语义改变: %v %v", queued, err)
	}
}
