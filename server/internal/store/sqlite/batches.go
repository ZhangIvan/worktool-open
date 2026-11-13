// T3.7 批量执行合同（docs/17-ITERATION-DESIGN.md §1，迁移 v8）：
// 管理台「一组独立指令」的批量编排——一批（batchId）聚合多行（childKey），
// 每行一条独立指令、独立受理、独立回执；不做跨设备原子串行/整批全成全败承诺
// （v3 规格 §13.1）。本文件只落存储面：批次根 CRUD + 行级乐观锁/排序键原语。
package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"time"
)

// batchMigrationColumns 为 v8 对 commands 的加列（既有库 ALTER 探测补齐；新库
// base schema 已含）。旧行默认零值 = 非批量指令，全部既有查询/状态机/回执路径
// 零改动。
var batchMigrationColumns = []struct{ name, ddl string }{
	{"batch_id", `ALTER TABLE commands ADD COLUMN batch_id TEXT NOT NULL DEFAULT ''`},
	{"child_key", `ALTER TABLE commands ADD COLUMN child_key TEXT NOT NULL DEFAULT ''`},
	{"revision", `ALTER TABLE commands ADD COLUMN revision INTEGER NOT NULL DEFAULT 0`},
	{"sort_key", `ALTER TABLE commands ADD COLUMN sort_key INTEGER NOT NULL DEFAULT 0`},
}

// migrateBatches v8（T3.7）：batches 表（新库 base schema 已建，此处幂等共建）+
// commands 批量四列（逐列探测、缺即补——SQLite ALTER 无多列原子形态，半迁移
// 状态重启后由此收敛，同 v7 先例）+ 批次索引 + 登记版本。登记序严格相邻
// （v7 之后即 v8）。
func (db *DB) migrateBatches() error {
	var version int
	if err := db.sql.QueryRow(`SELECT COALESCE(MAX(version),0) FROM schema_migrations`).Scan(&version); err != nil {
		return fmt.Errorf("sqlite: 读迁移版本失败: %w", err)
	}
	if version < 8 {
		if _, err := db.sql.Exec(`CREATE TABLE IF NOT EXISTS batches (
  batch_id   TEXT PRIMARY KEY,
  tenant     TEXT NOT NULL DEFAULT '',
  actor      TEXT NOT NULL DEFAULT '',
  note       TEXT NOT NULL DEFAULT '',
  rows_json  TEXT NOT NULL DEFAULT '[]',
  row_count  INTEGER NOT NULL DEFAULT 0,
  status     TEXT NOT NULL DEFAULT 'open',
  created_ms INTEGER NOT NULL
)`); err != nil {
			return fmt.Errorf("sqlite: 迁移 v8（batches 表）失败: %w", err)
		}
		for _, col := range batchMigrationColumns {
			var hasCol int
			if err := db.sql.QueryRow(`SELECT COUNT(*) FROM pragma_table_info('commands') WHERE name=?`, col.name).Scan(&hasCol); err != nil {
				return fmt.Errorf("sqlite: 探测 commands.%s 失败: %w", col.name, err)
			}
			if hasCol == 0 {
				if _, err := db.sql.Exec(col.ddl); err != nil {
					return fmt.Errorf("sqlite: 迁移 v8（commands.%s）失败: %w", col.name, err)
				}
			}
		}
		if _, err := db.sql.Exec(`CREATE INDEX IF NOT EXISTS idx_commands_batch ON commands(batch_id, child_key)`); err != nil {
			return fmt.Errorf("sqlite: 迁移 v8（idx_commands_batch）失败: %w", err)
		}
		if _, err := db.sql.Exec(`INSERT INTO schema_migrations(version, applied_at) VALUES (8, ?)`, time.Now().UnixMilli()); err != nil {
			return fmt.Errorf("sqlite: 登记迁移 v8 失败: %w", err)
		}
	}
	return nil
}

// Batch 为批次根行（docs/17 §1.3；行载荷：草稿存 RowsJSON，受理后权威在 commands）。
type Batch struct {
	BatchID   string
	Tenant    string
	Actor     string
	Note      string
	RowsJSON  string // [{childKey,target,type,params|payload,approvalId?,dryRun?,receipt?{commandId,state,approvalId,submittedMs}}]
	RowCount  int
	Status    string // open | submitted | closed
	CreatedAt time.Time
}

// ErrBatchNotFound 批次根不存在（管理面 404 映射）。
var ErrBatchNotFound = errors.New("sqlite: 批次不存在")

// InsertBatch 落批次根（建批端点；batchId 服务端生成）。
func (db *DB) InsertBatch(ctx context.Context, b Batch) error {
	_, err := db.sql.ExecContext(ctx, `
INSERT INTO batches(batch_id, tenant, actor, note, rows_json, row_count, status, created_ms)
VALUES (?,?,?,?,?,?,?,?)`,
		b.BatchID, b.Tenant, b.Actor, b.Note, b.RowsJSON, b.RowCount, b.Status, b.CreatedAt.UnixMilli())
	return err
}

// GetBatch 取批次根（管理面聚合读/行编辑/提交前置）。
func (db *DB) GetBatch(ctx context.Context, batchID string) (Batch, bool, error) {
	return db.getBatch(ctx, nil, batchID)
}

// GetBatchTx 事务内取批次根（连接池 MaxOpenConns(1) 下，持事务期间禁止
// 非事务绑定查询——同事务读回必须走本变体，否则自等死锁）。
func (db *DB) GetBatchTx(ctx context.Context, tx *sql.Tx, batchID string) (Batch, bool, error) {
	return db.getBatch(ctx, tx, batchID)
}

func (db *DB) getBatch(ctx context.Context, tx *sql.Tx, batchID string) (Batch, bool, error) {
	row := db.query(ctx, tx)(`
SELECT batch_id, tenant, actor, note, rows_json, row_count, status, created_ms FROM batches WHERE batch_id=?`, batchID)
	var b Batch
	var created int64
	if err := row.Scan(&b.BatchID, &b.Tenant, &b.Actor, &b.Note, &b.RowsJSON, &b.RowCount, &b.Status, &created); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return Batch{}, false, nil
		}
		return Batch{}, false, err
	}
	b.CreatedAt = time.UnixMilli(created)
	return b, true, nil
}

// UpdateBatchRowsTx 同事务覆写批次行集（行编辑/提交回执登记；rows_json 与
// row_count/status 一并推进）。expectedRows 为乐观前置（-1 = 不校验）。
func (db *DB) UpdateBatchRowsTx(ctx context.Context, tx *sql.Tx, batchID, rowsJSON string, rowCount int, status string) error {
	res, err := db.exec(ctx, tx)(`UPDATE batches SET rows_json=?, row_count=?, status=? WHERE batch_id=?`,
		rowsJSON, rowCount, status, batchID)
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n == 0 {
		return ErrBatchNotFound
	}
	return nil
}

// BatchCommands 返回批次全部已受理行（batch_id 命中；按 child_key 排序稳定投影）。
func (db *DB) BatchCommands(ctx context.Context, batchID string) ([]Command, error) {
	rows, err := db.sql.QueryContext(ctx, `
SELECT command_id, target, command_type, payload, state, epoch, seq, event_id, risk_class, dry_run, created_at, dispatched_at, ack_deadline, terminal_at, terminal_state, batch_id, child_key, revision, sort_key
FROM commands WHERE batch_id = ? ORDER BY created_at, command_id`, batchID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return collectCommands(rows)
}

// CommandByChildKey 按批次行键取已受理指令（幂等重试找回原 commandId 的读路径）。
func (db *DB) CommandByChildKey(ctx context.Context, batchID, childKey string) (Command, bool, error) {
	row := db.sql.QueryRowContext(ctx, `
SELECT command_id, target, command_type, payload, state, epoch, seq, event_id, risk_class, dry_run, created_at, dispatched_at, ack_deadline, terminal_at, terminal_state, batch_id, child_key, revision, sort_key
FROM commands WHERE batch_id = ? AND child_key = ?`, batchID, childKey)
	return scanCommand(row)
}

// ErrRevisionConflict 为队列行乐观锁冲突（If-Match 条件更新 0 行生效）。
// 调用方回 409 REVISION_CONFLICT 并附当前行快照（commandId/state/revision/sortKey）。
var ErrRevisionConflict = errors.New("sqlite: 队列行乐观锁冲突（revision 不匹配）")

// ClaimQueuedRevisionTx 条件占用队列行（乐观锁写门，T3.7）：仅当 state='queued'
// 且 revision 匹配时 revision+1 并返回 true；0 行生效（并发迁出/已改）返回
// ErrRevisionConflict + 当前行快照。取消/清队等行操作在同一事务内先经此门再走
// 状态机迁移（UpdateCommandState 里的 revision+1 不受影响——单调递增不变量保持）。
func (db *DB) ClaimQueuedRevisionTx(ctx context.Context, tx *sql.Tx, commandID string, expectedRevision int64) (Command, error) {
	res, err := db.exec(ctx, tx)(`UPDATE commands SET revision=revision+1 WHERE command_id=? AND state='queued' AND revision=?`,
		commandID, expectedRevision)
	if err != nil {
		return Command{}, err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return Command{}, err
	}
	if n == 0 {
		cur, ok, qerr := db.GetCommandForUpdate(ctx, tx, commandID)
		if qerr != nil {
			return Command{}, qerr
		}
		if !ok {
			return Command{}, ErrNotFound
		}
		return cur, ErrRevisionConflict
	}
	cmd, ok, err := db.GetCommandForUpdate(ctx, tx, commandID)
	if err != nil || !ok {
		return Command{}, err
	}
	return cmd, nil
}

// SetQueueSortKeyFrontTx 插队排序键写入（T3.7 sort_key）：取目标当前队首行
// sort_key-1（队首 sort_key=0 → -1），created_at 永不改写（耗时统计恢复真实；
// docs/17 §1.6.4 created_at 改写路径退役）。条件含 revision 乐观锁（0 行生效
// → ErrRevisionConflict + 快照）。返回写入的 sort_key。
func (db *DB) SetQueueSortKeyFrontTx(ctx context.Context, tx *sql.Tx, commandID, target string, expectedRevision int64) (int64, error) {
	q := db.query(ctx, tx)
	var head sql.NullInt64
	if err := q(`SELECT sort_key FROM commands WHERE target=? AND state='queued' ORDER BY CASE WHEN sort_key<>0 THEN sort_key ELSE created_at END, created_at, rowid LIMIT 1`, target).Scan(&head); err != nil {
		return 0, err
	}
	next := head.Int64 - 1 // 队首未重排（0）→ -1；已插队（负）→ 更前
	res, err := db.exec(ctx, tx)(`UPDATE commands SET sort_key=?, revision=revision+1 WHERE command_id=? AND state='queued' AND revision=?`,
		next, commandID, expectedRevision)
	if err != nil {
		return 0, err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return 0, err
	}
	if n == 0 {
		cur, ok, qerr := db.GetCommandForUpdate(ctx, tx, commandID)
		if qerr != nil {
			return 0, qerr
		}
		if !ok {
			return 0, ErrNotFound
		}
		return cur.SortKey, ErrRevisionConflict
	}
	return next, nil
}

// ErrBatchRevisionConflict rejects stale whole-draft writes without merging receipts.
var ErrBatchRevisionConflict = errors.New("batch changed; read current state before retry")

func (db *DB) UpdateBatchRowsCASTx(ctx context.Context, tx *sql.Tx, batchID, expected, rowsJSON string, rowCount int, status string) error {
	res, err := db.exec(ctx, tx)(`UPDATE batches SET rows_json=?,row_count=?,status=? WHERE batch_id=? AND rows_json=?`, rowsJSON, rowCount, status, batchID, expected)
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n != 1 {
		return ErrBatchRevisionConflict
	}
	return nil
}
