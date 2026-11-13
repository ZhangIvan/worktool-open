// T3.9 M3-3（W4 L5a）：API token 轮换存储面（docs/17 §3.4）。单事务内完成
// 「旧行 status='revoked' + 新行 INSERT（继承 robot_id/tenant/scope，rotated_from
// = 旧 hash 前 8 位链前驱）」，失败整体回滚（无中间态：旧行不会被单独吊销）。
// 事务容器 = withAuthorizedAdminMutation（writer 锁 + 管理凭据事务内复验）。
// 按前缀定位（与 /admin/tokens 投影 hashPrefix8 同口径；8..64 位小写 hex）：
// 无匹配 ErrNotFound / 多匹配 ErrTokenPrefixAmbiguous / 非 active
// ErrTokenNotActive。P0-3 分持：admin/approver scope 目标不可经本面轮换
// （等价于管理面互铸 scope 令牌）→ ErrTokenScopeForbidden。
package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"time"
)

var (
	// ErrTokenPrefixInvalid：前缀非 8..64 位小写 hex。
	ErrTokenPrefixInvalid = errors.New("sqlite: token 前缀非法（须为 8..64 位小写 hex）")
	// ErrTokenPrefixAmbiguous：前缀命中多枚令牌（不可据此定位）。
	ErrTokenPrefixAmbiguous = errors.New("sqlite: token 前缀命中多枚令牌（请用更长前缀）")
	// ErrTokenNotActive：目标令牌非 active（已吊销/已轮换）。
	ErrTokenNotActive = errors.New("sqlite: 目标令牌非 active 状态")
	// ErrTokenScopeForbidden：P0-3 分持——admin/approver scope 令牌不可经轮换面换发。
	ErrTokenScopeForbidden = errors.New("sqlite: admin/approver scope 令牌不可经本端点轮换（P0-3 分持）")
)

// validRotateTokenPrefix 校验前缀形态（hex 字符 + 长度 8..64；hex 无 LIKE 通配
// 字符，前缀匹配无注入面）。
func validRotateTokenPrefix(p string) bool {
	if len(p) < 8 || len(p) > 64 {
		return false
	}
	for _, c := range p {
		switch {
		case c >= '0' && c <= '9', c >= 'a' && c <= 'f':
		default:
			return false
		}
	}
	return true
}

// RotateAuthorizedAdminToken 原子轮换：定位（前缀）→ 守护（scope/active）→
// 旧行 revoked + 新行 active（rotated_from 链）+ api_token_rotated 审计，同事务。
// 返回旧行（供响应回显继承参数与前驱前缀）。expiresMs>0 时新行带过期，否则
// 不过期（现状兼容口径）。Q9-F2：Immutable 候选装配下业务 robot 新行经
// registeredRobotTx 复验绑定（定制面由 admin 层显式拒绝，存储侧恒为继承式签发）。
func (db *DB) RotateAuthorizedAdminToken(ctx context.Context, adminHash, prefix, newTokenHash string, expiresMs int64, now time.Time) (APIToken, error) {
	if !validRotateTokenPrefix(prefix) || newTokenHash == "" {
		return APIToken{}, ErrTokenPrefixInvalid
	}
	var old APIToken
	err := db.withAuthorizedAdminMutation(ctx, adminHash, func(tx *sql.Tx) error {
		rows, err := tx.QueryContext(ctx, `SELECT token_hash, robot_id, tenant, status, created_ms, COALESCE(scope,'robot') FROM api_tokens WHERE token_hash LIKE ?`, prefix+"%")
		if err != nil {
			return err
		}
		defer rows.Close()
		var matches []APIToken
		for rows.Next() {
			var t APIToken
			var created int64
			if err := rows.Scan(&t.TokenHash, &t.RobotID, &t.Tenant, &t.Status, &created, &t.Scope); err != nil {
				return err
			}
			t.CreatedAt = time.UnixMilli(created)
			matches = append(matches, t)
		}
		if err := rows.Err(); err != nil {
			return err
		}
		switch len(matches) {
		case 0:
			return ErrNotFound
		case 1:
		default:
			return ErrTokenPrefixAmbiguous
		}
		old = matches[0]
		switch old.EffectiveScope() {
		case TokenScopeAdmin, TokenScopeApprover:
			// P0-3 分持：admin/approver 令牌只经各自专用启动打印通道签发，
			// 轮换面换发等价于互铸 → 封死（与签发面 SCOPE_FORBIDDEN 同纪律）。
			return ErrTokenScopeForbidden
		}
		if old.Status != "active" {
			return ErrTokenNotActive
		}
		if db.ImmutableRobotOwnershipEnabled() && old.RobotID != ReservedAdminScopeRobotID && old.RobotID != ReservedApproverScopeRobotID {
			if err := db.registeredRobotTx(ctx, tx, old.RobotID); err != nil {
				return err
			}
		}
		// 旧行吊销（条件写 active：竞态下再次轮换/并发吊销 → 0 行即拒）。
		res, err := tx.ExecContext(ctx, `UPDATE api_tokens SET status='revoked' WHERE token_hash=? AND status='active'`, old.TokenHash)
		if err != nil {
			return err
		}
		n, err := res.RowsAffected()
		if err != nil {
			return err
		}
		if n != 1 {
			return ErrTokenNotActive
		}
		// 新行：继承 robot_id/tenant/scope；rotated_from=旧 hash 前 8 位链前驱
		//（docs/17 §3.3 rotated_from 列语义）。
		var expires any
		if expiresMs > 0 {
			expires = expiresMs
		}
		if _, err := tx.ExecContext(ctx,
			`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms,scope,expires_ms,rotated_from) VALUES(?,?,?,'active',?,?,?,?)`,
			newTokenHash, old.RobotID, old.Tenant, now.UnixMilli(), old.EffectiveScope(), expires, old.TokenHash[:8]); err != nil {
			return err
		}
		// 审计：api_token_rotated 含新旧前缀链（不含原始值——仅存 hash 纪律）。
		return db.InsertAudit(ctx, tx, "api_token_rotated", old.TokenHash[:8],
			fmt.Sprintf("old=%s new=%s robot=%s tenant=%s scope=%s（旧吊销+新签同事务，原始值仅一次返回）",
				old.TokenHash[:8], newTokenHash[:8], old.RobotID, old.Tenant, old.EffectiveScope()), now)
	})
	if err != nil {
		return APIToken{}, err
	}
	return old, nil
}
