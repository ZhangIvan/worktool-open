// T3.9 API token scope/expiry（docs/17-ITERATION-DESIGN.md §3，迁移 v10）：
// api_tokens 落显式 scope 列（admin/approver/readonly/robot 四枚举）与过期时间
// expires_ms，把「保留 robot_id 编码 scope」的过渡实现收编为显式单一事实源
// （sqlite.go ReservedAdminScopeRobotID 注释预告的 W-M5 收编点）。robot_id 列
// 保留不删（robot scope 业务寻址仍需要；admin/approver 行旧值仅历史可读）。
package sqlite

import (
	"context"
	"database/sql"
	"fmt"
	"time"
)

// Token scope 枚举（T3.9 §3.3；单一事实源 = scope 列，双读期回落 robot_id
// 保留值判定）。
const (
	TokenScopeAdmin    = "admin"    // 管理面全部（现状 admin 令牌口径）
	TokenScopeApprover = "approver" // 决议面专用（P0-3 口径不变）
	TokenScopeReadonly = "readonly" // 管理面只读投影（面＝M3 卡；M2 期签出后 fail-closed 不可用）
	TokenScopeRobot    = "robot"    // 兼容面业务令牌（现状 robot 令牌；列默认值）
)

// migrateAPITokenScope v10（T3.9）：api_tokens 三列（既有库 ALTER 探测补齐，
// 新库 base schema 已含）+ 一次性回填（robot_id 保留值 → scope）。登记序严格
// 相邻（v9 之后即 v10）。
func (db *DB) migrateAPITokenScope() error {
	var version int
	if err := db.sql.QueryRow(`SELECT COALESCE(MAX(version),0) FROM schema_migrations`).Scan(&version); err != nil {
		return fmt.Errorf("sqlite: 读迁移版本失败: %w", err)
	}
	if version < 10 {
		for _, col := range []struct{ name, ddl string }{
			{"scope", `ALTER TABLE api_tokens ADD COLUMN scope TEXT NOT NULL DEFAULT 'robot'`},
			{"expires_ms", `ALTER TABLE api_tokens ADD COLUMN expires_ms INTEGER`},
			{"rotated_from", `ALTER TABLE api_tokens ADD COLUMN rotated_from TEXT NOT NULL DEFAULT ''`},
		} {
			var hasCol int
			if err := db.sql.QueryRow(`SELECT COUNT(*) FROM pragma_table_info('api_tokens') WHERE name=?`, col.name).Scan(&hasCol); err != nil {
				return fmt.Errorf("sqlite: 探测 api_tokens.%s 失败: %w", col.name, err)
			}
			if hasCol == 0 {
				if _, err := db.sql.Exec(col.ddl); err != nil {
					return fmt.Errorf("sqlite: 迁移 v10（api_tokens.%s）失败: %w", col.name, err)
				}
			}
		}
		// 一次性回填：保留名 → 对应 scope；其余保持列默认 'robot'。此后签发侧
		// 显式写 scope（InsertAPIToken 派生 + InsertAPITokenScoped 显式）。
		for _, bt := range []struct{ robotID, scope string }{
			{ReservedAdminScopeRobotID, TokenScopeAdmin},
			{ReservedApproverScopeRobotID, TokenScopeApprover},
		} {
			if _, err := db.sql.Exec(`UPDATE api_tokens SET scope=? WHERE robot_id=?`, bt.scope, bt.robotID); err != nil {
				return fmt.Errorf("sqlite: 迁移 v10（回填 scope=%s）失败: %w", bt.scope, err)
			}
		}
		if _, err := db.sql.Exec(`INSERT INTO schema_migrations(version, applied_at) VALUES (10, ?)`, time.Now().UnixMilli()); err != nil {
			return fmt.Errorf("sqlite: 登记迁移 v10 失败: %w", err)
		}
	}
	return nil
}

// EffectiveScope 双读判定单一来源（T3.9 §3.5：迁移后先双读，scope 列非默认值
// 优先，否则回落 robot_id 保留值编码——两路径结果一致由
// TestScopeDualReadParity 锁定；收编为单读后本函数语义不变）。
func (t APIToken) EffectiveScope() string {
	if t.Scope != "" && t.Scope != TokenScopeRobot {
		return t.Scope
	}
	// 列为默认（'robot'/空——含 v10 前半迁移窗口）：回落 robot_id 保留值编码。
	switch t.RobotID {
	case ReservedAdminScopeRobotID:
		return TokenScopeAdmin
	case ReservedApproverScopeRobotID:
		return TokenScopeApprover
	}
	return TokenScopeRobot
}

// Expired 按给定时刻判定过期（NULL = 不过期，现状兼容）。
func (t APIToken) Expired(now time.Time) bool {
	return t.ExpiresMs.Valid && !now.Before(time.UnixMilli(t.ExpiresMs.Int64))
}

// InsertAPITokenScoped 显式 scope/有效期签发（管理面扩展签发口，T3.9）。
// rotatedFrom 为轮换链前驱 hash 前 8 位（本期签发恒空，rotate 端点=M3 卡）。
func (db *DB) InsertAPITokenScoped(ctx context.Context, tokenHash, robotID, tenant, scope string, expiresMs int64, at time.Time) error {
	var expires any
	if expiresMs > 0 {
		expires = expiresMs
	}
	if db.ImmutableRobotOwnershipEnabled() && robotID != ReservedAdminScopeRobotID && robotID != ReservedApproverScopeRobotID {
		return db.withTx(ctx, func(tx *sql.Tx) error {
			if _, e := tx.ExecContext(ctx, `UPDATE robot_registry_candidate SET created_ms=created_ms WHERE robot_id=?`, robotID); e != nil {
				return e
			}
			if e := db.registeredRobotTx(ctx, tx, robotID); e != nil {
				return e
			}
			_, e := tx.ExecContext(ctx,
				`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms,scope,expires_ms,rotated_from) VALUES(?,?,?,'active',?,?,?,'')`,
				tokenHash, robotID, tenant, at.UnixMilli(), scope, expires)
			return e
		})
	}
	_, err := db.sql.ExecContext(ctx,
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms,scope,expires_ms,rotated_from) VALUES(?,?,?,'active',?,?,?,'')`,
		tokenHash, robotID, tenant, at.UnixMilli(), scope, expires)
	return err
}
