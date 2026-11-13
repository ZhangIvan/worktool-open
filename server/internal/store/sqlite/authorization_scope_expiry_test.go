package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"testing"
	"time"
)

func TestAuthorizationExpiryEquality(t *testing.T) {
	at := time.UnixMilli(1700000000000)
	tok := APIToken{ExpiresMs: sql.NullInt64{Int64: at.UnixMilli(), Valid: true}}
	if tok.Expired(at.Add(-time.Nanosecond)) || !tok.Expired(at) || !tok.Expired(at.Add(time.Nanosecond)) {
		t.Fatal("expiry equality must reject")
	}
}
func TestAuthorizationAdminScopeExpiryRechecked(t *testing.T) {
	for _, mode := range []string{"downgraded", "expired"} {
		t.Run(mode, func(t *testing.T) {
			db, _ := adminMutationDB(t)
			ctx := context.Background()
			at := time.Now()
			if e := db.InsertAPIToken(ctx, "auth", ReservedAdminScopeRobotID, "default", at); e != nil {
				t.Fatal(e)
			}
			var e error
			if mode == "downgraded" {
				_, e = db.Exec(ctx, `UPDATE api_tokens SET scope='readonly' WHERE token_hash='auth'`)
			} else {
				_, e = db.Exec(ctx, `UPDATE api_tokens SET expires_ms=? WHERE token_hash='auth'`, at.Add(-time.Second).UnixMilli())
			}
			if e != nil {
				t.Fatal(e)
			}
			n, e := db.MutateAuthorizedAdminCallback(ctx, "auth", "bind", "synthetic", 11, "http://127.0.0.1/synthetic", at)
			if !errors.Is(e, ErrAdminMutationUnauthorized) || n != 0 {
				t.Fatalf("bypass changed=%d error=%v", n, e)
			}
			for _, table := range []string{"openapi_callbacks", "audit_log"} {
				var n int
				if e := db.sql.QueryRow(`SELECT count(*) FROM ` + table).Scan(&n); e != nil || n != 0 {
					t.Fatal(table, n, e)
				}
			}
		})
	}
}
func TestAuthorizationCronScopeExpiryRechecked(t *testing.T) {
	for _, mode := range []string{"downgraded", "expired"} {
		t.Run(mode, func(t *testing.T) {
			db, _ := creationStoreDB(t)
			ctx := context.Background()
			var e error
			if mode == "downgraded" {
				_, e = db.Exec(ctx, `UPDATE api_tokens SET scope='readonly' WHERE token_hash=?`, creationTestOwner)
			} else {
				_, e = db.Exec(ctx, `UPDATE api_tokens SET expires_ms=? WHERE token_hash=?`, creationTestNow.UnixMilli(), creationTestOwner)
			}
			if e != nil {
				t.Fatal(e)
			}
			_, e = db.CreateAuthorizedCronCreation(ctx, creationTestOwner, creationTestKey(creationTestNow, 1), creationTestDigest, func() time.Time { return creationTestNow }, creationStoreInsert(db, "must-not-create"))
			if !errors.Is(e, ErrAdminMutationUnauthorized) {
				t.Fatal("cron bypass", e)
			}
			creationCounts(t, db, 0, 0, 0)
		})
	}
}
func TestAuthorizationCommandScopeExpiryRechecked(t *testing.T) {
	for _, mode := range []string{"downgraded", "expired"} {
		t.Run(mode, func(t *testing.T) {
			db, scope, c := commandOwnerFixture(t)
			ctx := context.Background()
			var e error
			if mode == "downgraded" {
				_, e = db.Exec(ctx, `UPDATE api_tokens SET scope='readonly' WHERE token_hash=?`, scope.tokenHash)
			} else {
				_, e = db.Exec(ctx, `UPDATE api_tokens SET expires_ms=? WHERE token_hash=?`, time.Now().Add(-time.Second).UnixMilli(), scope.tokenHash)
			}
			if e != nil {
				t.Fatal(e)
			}
			tx, e := db.Tx(ctx)
			if e != nil {
				t.Fatal(e)
			}
			defer tx.Rollback()
			e = db.InsertCommandWithRobotOwnerCandidate(ctx, tx, c, scope)
			if !errors.Is(e, ErrCommandRobotOwnerCandidate) {
				t.Fatal("command bypass", e)
			}
		})
	}
}

func TestAuthorizationAdminFallbackParity(t *testing.T) {
	for _, sc := range []string{TokenScopeRobot, "", TokenScopeAdmin} {
		t.Run(sc, func(t *testing.T) {
			db, _ := adminMutationDB(t)
			ctx := context.Background()
			now := time.Now()
			if e := db.InsertAPIToken(ctx, "synthetic-admin", ReservedAdminScopeRobotID, "default", now); e != nil {
				t.Fatal(e)
			}
			if _, e := db.Exec(ctx, `UPDATE api_tokens SET scope=? WHERE token_hash='synthetic-admin'`, sc); e != nil {
				t.Fatal(e)
			}
			if e := db.ApplyAuthorizedAdminGuard(ctx, "synthetic-admin", `{}`, now); e != nil {
				t.Fatal("reserved fallback changed", e)
			}
		})
	}
}
func TestAuthorizationAdminExpiryAfterWriterWaitUsesFreshTime(t *testing.T) {
	db, path := adminMutationDB(t)
	ctx := context.Background()
	oldHTTPTime := time.Now()
	expiry := oldHTTPTime.Add(150 * time.Millisecond)
	if e := db.InsertAPITokenScoped(ctx, "synthetic-admin", ReservedAdminScopeRobotID, "default", TokenScopeAdmin, expiry.UnixMilli(), oldHTTPTime); e != nil {
		t.Fatal(e)
	}
	other, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	defer other.Close()
	tx, e := db.Tx(ctx)
	if e != nil {
		t.Fatal(e)
	}
	defer tx.Rollback()
	if _, e = tx.ExecContext(ctx, `UPDATE api_tokens SET last_used_ms=last_used_ms WHERE token_hash='synthetic-admin'`); e != nil {
		t.Fatal(e)
	}
	started := make(chan struct{})
	done := make(chan error, 1)
	go func() {
		close(started)
		done <- other.ApplyAuthorizedAdminGuard(ctx, "synthetic-admin", `{}`, oldHTTPTime)
	}()
	<-started
	if wait := time.Until(expiry.Add(30 * time.Millisecond)); wait > 0 {
		time.Sleep(wait)
	}
	if e = tx.Commit(); e != nil {
		t.Fatal(e)
	}
	select {
	case e := <-done:
		if !errors.Is(e, ErrAdminMutationUnauthorized) {
			t.Fatal("stale HTTP time authorized expired token", e)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("writer wait did not finish")
	}
	var n int
	if e = db.sql.QueryRow(`SELECT count(*) FROM admin_settings`).Scan(&n); e != nil || n != 0 {
		t.Fatal(n, e)
	}
}

// Explicit scope cannot replace the existing reserved admin identity requirement.
func TestAuthorizationAdminReservedIdentityStillRequired(t *testing.T) {
	for _, robot := range []string{ReservedApproverScopeRobotID, "synthetic-robot"} {
		t.Run(robot, func(t *testing.T) {
			db, _ := adminMutationDB(t)
			ctx := context.Background()
			now := time.Now()
			if e := db.InsertAPITokenScoped(ctx, "wrong-identity", robot, "default", TokenScopeAdmin, 0, now); e != nil {
				t.Fatal(e)
			}
			if e := db.ApplyAuthorizedAdminGuard(ctx, "wrong-identity", `{}`, now); !errors.Is(e, ErrAdminMutationUnauthorized) {
				t.Fatal("explicit scope escalated non-admin identity", e)
			}
			var n int
			if e := db.sql.QueryRow(`SELECT count(*) FROM admin_settings`).Scan(&n); e != nil || n != 0 {
				t.Fatal(n, e)
			}
		})
	}
}
func TestAuthorizationCronReservedIdentityStillRequired(t *testing.T) {
	for _, robot := range []string{ReservedApproverScopeRobotID, "synthetic-robot"} {
		t.Run(robot, func(t *testing.T) {
			db, _ := creationStoreDB(t)
			ctx := context.Background()
			if _, e := db.Exec(ctx, `UPDATE api_tokens SET robot_id=?,scope='admin' WHERE token_hash=?`, robot, creationTestOwner); e != nil {
				t.Fatal(e)
			}
			_, e := db.CreateAuthorizedCronCreation(ctx, creationTestOwner, creationTestKey(creationTestNow, 1), creationTestDigest, func() time.Time { return creationTestNow }, creationStoreInsert(db, "must-not-create"))
			if !errors.Is(e, ErrAdminMutationUnauthorized) {
				t.Fatal("explicit scope escalated cron identity", e)
			}
			creationCounts(t, db, 0, 0, 0)
		})
	}
}
