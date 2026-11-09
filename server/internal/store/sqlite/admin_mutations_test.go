package sqlite

import (
	"context"
	"errors"
	"path/filepath"
	"testing"
	"time"
)

func adminMutationDB(t *testing.T) (*DB, string) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "synthetic-admin.db")
	db, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { db.Close() })
	for _, sql := range []string{`CREATE TABLE admin_settings(key TEXT PRIMARY KEY,value TEXT NOT NULL,updated_ms INTEGER NOT NULL)`, `CREATE TABLE openapi_callbacks(robot_id TEXT NOT NULL,type INTEGER NOT NULL,callback_url TEXT NOT NULL,created_ms INTEGER NOT NULL,updated_ms INTEGER NOT NULL,UNIQUE(robot_id,type))`} {
		if _, e := db.Exec(context.Background(), sql); e != nil {
			t.Fatal(e)
		}
	}
	return db, path
}
func TestAuthorizedAdminMutationCurrentScopeAndStatusAreRequired(t *testing.T) {
	db, _ := adminMutationDB(t)
	ctx := context.Background()
	now := time.Now()
	if e := db.InsertAPIToken(ctx, "synthetic-approver", ReservedApproverScopeRobotID, "default", now); e != nil {
		t.Fatal(e)
	}
	if e := db.InsertAPIToken(ctx, "synthetic-revoked", ReservedAdminScopeRobotID, "default", now); e != nil {
		t.Fatal(e)
	}
	if _, e := db.Exec(ctx, `UPDATE api_tokens SET status='revoked' WHERE token_hash='synthetic-revoked'`); e != nil {
		t.Fatal(e)
	}
	for _, hash := range []string{"missing", "synthetic-approver", "synthetic-revoked"} {
		for name, fn := range map[string]func() error{
			"guard": func() error { return db.ApplyAuthorizedAdminGuard(ctx, hash, `{}`, now) },
			"issue": func() error {
				return db.IssueAuthorizedAdminRobotToken(ctx, hash, "synthetic-new", "synthetic-robot", "default", now)
			},
			"revoke": func() error { _, e := db.RevokeAuthorizedAdminRobotTokens(ctx, hash, "synthetic-robot", now); return e },
			"callback": func() error {
				_, e := db.MutateAuthorizedAdminCallback(ctx, hash, "bind", "synthetic-robot", 0, "http://127.0.0.1/synthetic", now)
				return e
			},
		} {
			t.Run(hash+"/"+name, func(t *testing.T) {
				if e := fn(); !errors.Is(e, ErrAdminMutationUnauthorized) {
					t.Fatal(e)
				}
			})
		}
	}
	for _, sql := range []string{`SELECT COUNT(*) FROM admin_settings`, `SELECT COUNT(*) FROM openapi_callbacks`, `SELECT COUNT(*) FROM audit_log`, `SELECT COUNT(*) FROM api_tokens WHERE robot_id='synthetic-robot'`} {
		r, e := db.QueryDump(ctx, sql)
		if e != nil || r[0][0] != "0" {
			t.Fatal(sql, r, e)
		}
	}
}

func TestAuthorizedAdminMutationWriterPrecedenceRejectsCommittedRevocation(t *testing.T) {
	db, path := adminMutationDB(t)
	ctx := context.Background()
	now := time.Now()
	if e := db.InsertAPIToken(ctx, "synthetic-admin", ReservedAdminScopeRobotID, "default", now); e != nil {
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
	if _, e = tx.ExecContext(ctx, `UPDATE api_tokens SET status='revoked' WHERE token_hash='synthetic-admin'`); e != nil {
		t.Fatal(e)
	}
	ready := make(chan struct{})
	done := make(chan error, 1)
	go func() {
		close(ready)
		done <- other.IssueAuthorizedAdminRobotToken(ctx, "synthetic-admin", "synthetic-new", "synthetic-robot", "default", now)
	}()
	<-ready
	if e = tx.Commit(); e != nil {
		t.Fatal(e)
	}
	select {
	case e = <-done:
		if e == nil {
			t.Fatal("revoked authority issued a token")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("cross-handle writer did not finish")
	}
	rows, e := db.QueryDump(ctx, `SELECT COUNT(*) FROM api_tokens WHERE robot_id='synthetic-robot'`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal(rows, e)
	}
	if _, e = db.Exec(ctx, `UPDATE api_tokens SET status='active' WHERE token_hash='synthetic-admin'`); e != nil {
		t.Fatal(e)
	}
	if e = other.IssueAuthorizedAdminRobotToken(ctx, "synthetic-admin", "synthetic-new", "synthetic-robot", "default", now); e != nil {
		t.Fatal("positive control", e)
	}
	rows, e = db.QueryDump(ctx, `SELECT COUNT(*) FROM audit_log WHERE kind='admin_openapi_token_issued'`)
	if e != nil || rows[0][0] != "1" {
		t.Fatal(rows, e)
	}
}
