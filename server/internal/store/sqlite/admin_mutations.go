package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"time"
)

var ErrAdminMutationUnauthorized = errors.New("admin mutation: current administrator required")

// withAuthorizedAdminMutation takes the SQLite writer lock before checking the
// current credential. The hash is derived from the authenticated bearer by the
// server, never accepted as a request JSON credential. All mutation/audit writes
// roll back together, including when the caller has already passed HTTP auth.
func (db *DB) withAuthorizedAdminMutation(ctx context.Context, adminHash string, fn func(*sql.Tx) error) error {
	tx, err := db.sql.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	res, err := tx.ExecContext(ctx, `UPDATE api_tokens SET last_used_ms=last_used_ms WHERE token_hash=?`, adminHash)
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n != 1 {
		return ErrAdminMutationUnauthorized
	}
	token, err := db.currentAuthorizationToken(ctx, tx, adminHash)
	if err != nil {
		return err
	}
	if token.RobotID != ReservedAdminScopeRobotID || token.Status != "active" || token.EffectiveScope() != TokenScopeAdmin || token.Expired(time.Now()) {
		return ErrAdminMutationUnauthorized
	}
	if err = fn(tx); err != nil {
		return err
	}
	return tx.Commit()
}

func (db *DB) ApplyAuthorizedAdminGuard(ctx context.Context, adminHash, configJSON string, now time.Time) error {
	return db.withAuthorizedAdminMutation(ctx, adminHash, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `INSERT INTO admin_settings(key,value,updated_ms) VALUES('guard_config',?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_ms=excluded.updated_ms`, configJSON, now.UnixMilli()); err != nil {
			return err
		}
		return db.InsertAudit(ctx, tx, "admin_settings_guard", "", configJSON, now)
	})
}

func (db *DB) IssueAuthorizedAdminRobotToken(ctx context.Context, adminHash, tokenHash, robotID, tenant string, now time.Time) error {
	if robotID == "" || robotID == ReservedAdminScopeRobotID || robotID == ReservedApproverScopeRobotID || tokenHash == "" {
		return ErrAdminMutationUnauthorized
	}
	return db.withAuthorizedAdminMutation(ctx, adminHash, func(tx *sql.Tx) error {
		if db.ImmutableRobotOwnershipEnabled() {
			if err := db.registeredRobotTx(ctx, tx, robotID); err != nil {
				return err
			}
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms) VALUES(?,?,?,'active',?)`, tokenHash, robotID, tenant, now.UnixMilli()); err != nil {
			return err
		}
		return db.InsertAudit(ctx, tx, "admin_openapi_token_issued", robotID, "robot credential issued; raw credential omitted", now)
	})
}

func (db *DB) RevokeAuthorizedAdminRobotTokens(ctx context.Context, adminHash, robotID string, now time.Time) (revoked int64, err error) {
	if robotID == "" || robotID == ReservedAdminScopeRobotID || robotID == ReservedApproverScopeRobotID {
		return 0, ErrAdminMutationUnauthorized
	}
	err = db.withAuthorizedAdminMutation(ctx, adminHash, func(tx *sql.Tx) error {
		res, e := tx.ExecContext(ctx, `UPDATE api_tokens SET status='revoked' WHERE robot_id=? AND status='active'`, robotID)
		if e != nil {
			return e
		}
		revoked, e = res.RowsAffected()
		if e != nil {
			return e
		}
		return db.InsertAudit(ctx, tx, "admin_openapi_token_revoked", robotID, fmt.Sprintf("revoked=%d", revoked), now)
	})
	if err != nil {
		revoked = 0
	}
	return
}

// MutateAuthorizedAdminCallback preserves legacy POST upsert semantics. PUT is
// update-only, so a callback deleted before this transaction cannot be revived.
// URL probing/validation belongs outside this transaction; auth is checked again.
func (db *DB) MutateAuthorizedAdminCallback(ctx context.Context, adminHash, op, robotID string, typ int, callbackURL string, now time.Time) (changed int64, err error) {
	if robotID == "" || robotID == ReservedAdminScopeRobotID || robotID == ReservedApproverScopeRobotID {
		return 0, ErrAdminMutationUnauthorized
	}
	if op != "bind" && op != "update" && op != "delete" {
		return 0, errors.New("invalid callback mutation")
	}
	err = db.withAuthorizedAdminMutation(ctx, adminHash, func(tx *sql.Tx) error {
		var res sql.Result
		var e error
		switch op {
		case "bind":
			res, e = tx.ExecContext(ctx, `INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms) VALUES(?,?,?,?,?) ON CONFLICT(robot_id,type) DO UPDATE SET callback_url=excluded.callback_url,updated_ms=MAX(openapi_callbacks.updated_ms+1,excluded.updated_ms)`, robotID, typ, callbackURL, now.UnixMilli(), now.UnixMilli())
		case "update":
			res, e = tx.ExecContext(ctx, `UPDATE openapi_callbacks SET callback_url=?,updated_ms=MAX(updated_ms+1,?) WHERE robot_id=? AND type=?`, callbackURL, now.UnixMilli(), robotID, typ)
		case "delete":
			res, e = tx.ExecContext(ctx, `DELETE FROM openapi_callbacks WHERE robot_id=? AND type=?`, robotID, typ)
		}
		if e != nil {
			return e
		}
		changed, e = res.RowsAffected()
		if e != nil {
			return e
		}
		if changed == 0 {
			return ErrNotFound
		}
		return db.InsertAudit(ctx, tx, "admin_callback_"+op, robotID, fmt.Sprintf("type=%d", typ), now)
	})
	if err != nil {
		changed = 0
	}
	return
}

// WithAuthorizedAdminMutation rechecks the bearer-derived hash under the writer
// lock. The callback must use tx for all database reads and writes.
func (db *DB) WithAuthorizedAdminMutation(ctx context.Context, adminHash string, fn func(*sql.Tx) error) error {
	return db.withAuthorizedAdminMutation(ctx, adminHash, fn)
}

// Read the same scope/expiry facts as HTTP authentication under the caller's
// transaction. Reserved-name compatibility remains EffectiveScope's contract.
func (db *DB) currentAuthorizationToken(ctx context.Context, tx *sql.Tx, hash string) (APIToken, error) {
	var token APIToken
	token.TokenHash = hash
	err := db.query(ctx, tx)(`SELECT robot_id,tenant,status,scope,expires_ms FROM api_tokens WHERE token_hash=?`, hash).Scan(
		&token.RobotID, &token.Tenant, &token.Status, &token.Scope, &token.ExpiresMs)
	return token, err
}
