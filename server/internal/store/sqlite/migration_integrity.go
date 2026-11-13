// V2-MIG 迁移完整性基座（SERVER-REMAINING-READONLY-FINDINGS 第 3 项关闭）：
// v8–v11 迁移从「顺序 autocommit」改为「单版本单事务」（SQLite 的 DDL——含
// ALTER TABLE/CREATE TABLE/CREATE INDEX——原生支持事务，多步加列在同一事务内
// 原子提交；旧注释「SQLite ALTER 不能事务/无多列原子形态」的说法不正确，已
// 更正为：单条 ALTER 语句一次只能加一列，但多条 DDL 可组进同一事务）。
// 任一步失败整体回滚：不再产生「源已改而版本号未推进」的半迁移残留；逐元素
// 幂等探测（含类型/默认/约束全量形状校验）仅用于收敛历史库已存在的良形残留
// 列，malformed 同名对象（同列名异类型/默认/约束）一律拒绝而非误判已迁移。
package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"time"
)

// migrationFaultInjector 为测试专用故障注入钩子（生产恒 nil）。每个迁移步骤
// （ALTER/CREATE/backfill/版本登记）执行前调用；返回非 nil 错误即模拟该步
// 失败。仅 migration_fault_injection_test.go 使用，非测试代码不得设置。
var migrationFaultInjector func(step string) error

// migrationFault 触发一次步骤级故障注入（nil 钩子 = no-op）。
func migrationFault(step string) error {
	if migrationFaultInjector == nil {
		return nil
	}
	if err := migrationFaultInjector(step); err != nil {
		return fmt.Errorf("sqlite: 注入故障 %s: %w", step, err)
	}
	return nil
}

// migrateVersioned 以单事务执行一个版本的迁移：步骤 → 登记版本 → 该版本属主
// 对象全量形状校验，三者原子（任一失败整体回滚）。登记序严格相邻：库版本必须
// 恰为 version-1 才执行（杜绝跳号/乱序登记）。
func (db *DB) migrateVersioned(version int, steps func(tx *sql.Tx) error) error {
	var current int
	if err := db.sql.QueryRow(`SELECT COALESCE(MAX(version),0) FROM schema_migrations`).Scan(&current); err != nil {
		return fmt.Errorf("sqlite: 读迁移版本失败: %w", err)
	}
	if current >= version {
		return nil
	}
	if current != version-1 {
		return fmt.Errorf("sqlite: 迁移 v%d 需库版本恰为 v%d（登记序严格相邻），got v%d", version, version-1, current)
	}
	return db.withTx(context.Background(), func(tx *sql.Tx) error {
		if err := steps(tx); err != nil {
			return err
		}
		if err := migrationFault(fmt.Sprintf("v%d.register", version)); err != nil {
			return err
		}
		if _, err := tx.Exec(`INSERT INTO schema_migrations(version, applied_at) VALUES (?, ?)`, version, time.Now().UnixMilli()); err != nil {
			return fmt.Errorf("sqlite: 登记迁移 v%d 失败: %w", version, err)
		}
		// 登记后全量形状校验（列名+类型+默认+关键约束）：登记与形状同事务——
		// 形状不符整体回滚，不产生「已登记但形状错」的库，同名异形对象拒绝。
		return verifyMigrationShapesVersion(tx, version)
	})
}

// migColumn 为迁移属主列的期望形状（pragma_table_info 投影：类型 + NOT NULL +
// 默认值字面量 + 主键位）。dflt 为 SQLite 存储的默认值原文：空串默认存为两个
// 单引号、文本默认（如 robot/UTC/[]）存为带单引号原文、数值默认存为数字原文；
// noDflt 表示无默认（dflt_value 为 NULL）。
type migColumn struct {
	name    string
	typ     string
	notNull bool
	dflt    string
	noDflt  bool
	pk      bool
}

// migQueryRower 兼容 *sql.DB 与 *sql.Tx 的单行查询器（同 verifyCronSchemaShape
// 先例）。
type migQueryRower interface {
	QueryRow(query string, args ...any) *sql.Row
}

// verifyMigTableShape 校验表内属主列的全量形状（存在性 + 类型 + NOT NULL +
// 默认值 + 主键位）。缺列或任一维度不符即报错（malformed 同名对象拒绝路径）。
func verifyMigTableShape(q migQueryRower, table string, cols []migColumn) error {
	for _, c := range cols {
		var typ string
		var notNull int
		var dflt sql.NullString
		var pk int
		err := q.QueryRow(`SELECT type, "notnull", dflt_value, pk FROM pragma_table_info(?) WHERE name=?`, table, c.name).Scan(&typ, &notNull, &dflt, &pk)
		if errors.Is(err, sql.ErrNoRows) {
			return fmt.Errorf("sqlite: 形状校验失败：%s.%s 缺列", table, c.name)
		}
		if err != nil {
			return fmt.Errorf("sqlite: 形状校验失败（%s.%s）: %w", table, c.name, err)
		}
		if typ != c.typ {
			return fmt.Errorf("sqlite: 形状校验失败：%s.%s 类型 %q 应为 %q", table, c.name, typ, c.typ)
		}
		if (notNull == 1) != c.notNull {
			return fmt.Errorf("sqlite: 形状校验失败：%s.%s NOT NULL 不符（got %d want %v）", table, c.name, notNull, c.notNull)
		}
		if c.noDflt {
			if dflt.Valid {
				return fmt.Errorf("sqlite: 形状校验失败：%s.%s 不应有默认值（got %q）", table, c.name, dflt.String)
			}
		} else if !dflt.Valid || dflt.String != c.dflt {
			return fmt.Errorf("sqlite: 形状校验失败：%s.%s 默认值不符（got %q want %q）", table, c.name, dflt.String, c.dflt)
		}
		if (pk > 0) != c.pk {
			return fmt.Errorf("sqlite: 形状校验失败：%s.%s 主键位不符", table, c.name)
		}
	}
	return nil
}

// verifyMigObject 校验 schema 对象（表/索引）存在。
func verifyMigObject(q migQueryRower, typ, name string) error {
	var n int
	if err := q.QueryRow(`SELECT count(*) FROM sqlite_master WHERE type=? AND name=?`, typ, name).Scan(&n); err != nil {
		return fmt.Errorf("sqlite: 形状校验失败（%s %s）: %w", typ, name, err)
	}
	if n != 1 {
		return fmt.Errorf("sqlite: 形状校验失败：%s %s 缺失", typ, name)
	}
	return nil
}

// v8 属主对象：batches 表 + commands 批量四列 + idx_commands_batch。
var migBatchesTableShape = []migColumn{
	{name: "batch_id", typ: "TEXT", pk: true, noDflt: true},
	{name: "tenant", typ: "TEXT", notNull: true, dflt: "''"},
	{name: "actor", typ: "TEXT", notNull: true, dflt: "''"},
	{name: "note", typ: "TEXT", notNull: true, dflt: "''"},
	{name: "rows_json", typ: "TEXT", notNull: true, dflt: "'[]'"},
	{name: "row_count", typ: "INTEGER", notNull: true, dflt: "0"},
	{name: "status", typ: "TEXT", notNull: true, dflt: "'open'"},
	{name: "created_ms", typ: "INTEGER", notNull: true, noDflt: true},
}

var migBatchCommandsShape = []migColumn{
	{name: "batch_id", typ: "TEXT", notNull: true, dflt: "''"},
	{name: "child_key", typ: "TEXT", notNull: true, dflt: "''"},
	{name: "revision", typ: "INTEGER", notNull: true, dflt: "0"},
	{name: "sort_key", typ: "INTEGER", notNull: true, dflt: "0"},
}

// v9 属主对象：cron_jobs.timezone。
var migCronTimezoneShape = []migColumn{
	{name: "timezone", typ: "TEXT", notNull: true, dflt: "'UTC'"},
}

// v10 属主对象：api_tokens scope 三列。
var migTokenScopeShape = []migColumn{
	{name: "scope", typ: "TEXT", notNull: true, dflt: "'robot'"},
	{name: "expires_ms", typ: "INTEGER", noDflt: true},
	{name: "rotated_from", typ: "TEXT", notNull: true, dflt: "''"},
}

// v11 属主对象：config_state 表。
var migConfigStateShape = []migColumn{
	{name: "domain", typ: "TEXT", pk: true, noDflt: true},
	{name: "desired_version", typ: "INTEGER", notNull: true, dflt: "0"},
	{name: "persisted_version", typ: "INTEGER", notNull: true, dflt: "0"},
	{name: "persisted_ms", typ: "INTEGER", noDflt: true},
	{name: "runtime_version", typ: "INTEGER", notNull: true, dflt: "0"},
	{name: "runtime_status", typ: "TEXT", notNull: true, dflt: "'unreportable'"},
	{name: "last_applied_ms", typ: "INTEGER", noDflt: true},
	{name: "restart_restored", typ: "INTEGER", notNull: true, dflt: "0"},
	{name: "updated_ms", typ: "INTEGER", notNull: true, noDflt: true},
}

// verifyMigrationShapesVersion 校验单个版本（8–11）属主对象的全量形状。
func verifyMigrationShapesVersion(q migQueryRower, version int) error {
	switch version {
	case 8:
		if err := verifyMigObject(q, "table", "batches"); err != nil {
			return err
		}
		if err := verifyMigTableShape(q, "batches", migBatchesTableShape); err != nil {
			return err
		}
		if err := verifyMigTableShape(q, "commands", migBatchCommandsShape); err != nil {
			return err
		}
		return verifyMigObject(q, "index", "idx_commands_batch")
	case 9:
		return verifyMigTableShape(q, "cron_jobs", migCronTimezoneShape)
	case 10:
		return verifyMigTableShape(q, "api_tokens", migTokenScopeShape)
	case 11:
		if err := verifyMigObject(q, "table", "config_state"); err != nil {
			return err
		}
		return verifyMigTableShape(q, "config_state", migConfigStateShape)
	}
	return nil
}

// verifyMigrationShapesV8Through11 校验 v8–v11 全部属主对象形状（迁移完成后的
// 每次 Open 终检：历史半迁移残留或库外直插的同名异形对象不再被静默接受）。
func verifyMigrationShapesV8Through11(q migQueryRower) error {
	for v := 8; v <= 11; v++ {
		if err := verifyMigrationShapesVersion(q, v); err != nil {
			return err
		}
	}
	return nil
}
