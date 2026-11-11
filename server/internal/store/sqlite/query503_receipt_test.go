package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const test503Body = `{"type":503,"name":"fixture","corporation":"","alias":"","gender":"","job":"","phone":"","showName":"","sumInfo":"","workSign":""}`

func receipt503Fixture(t *testing.T) (*DB, *QueryRetention, context.Context, time.Time) {
	t.Helper()
	db := openTestDB(t)
	ctx := context.Background()
	q, e := db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	now := time.Now().UTC()
	// Runtime assembly has a callback registry even when no receiver is registered.
	if _, e := db.Exec(ctx, `CREATE TABLE IF NOT EXISTS openapi_callbacks(id INTEGER PRIMARY KEY,robot_id TEXT NOT NULL,type INTEGER NOT NULL,callback_url TEXT NOT NULL,updated_ms INTEGER NOT NULL,UNIQUE(robot_id,type))`); e != nil {
		t.Fatal(e)
	}
	ctx = queryRetentionOwnedDevice(t, db, "test503", now)
	if e = db.InsertCommand(ctx, nil, Command{CommandID: "cmd", Target: "test503", CommandType: 503, Payload: `{"type":503}`, State: "running", CreatedAt: now}); e != nil {
		t.Fatal(e)
	}
	return db, q, ctx, now
}

func TestQuery503ReceiptAtomicBodyAndReadOnlyProbe(t *testing.T) {
	db, q, ctx, now := receipt503Fixture(t)
	digest := strings.Repeat("a", 64)
	if _, e := db.Exec(ctx, `CREATE TRIGGER fail_receipt BEFORE INSERT ON query503_receipt_v1 BEGIN SELECT RAISE(ABORT,'fault');END`); e != nil {
		t.Fatal(e)
	}
	put := func() error {
		return q.CommitQuery503Receipt(ctx, "test503", "cmd", "body", "body-event", digest, json.RawMessage(test503Body), false, now, nil)
	}
	if e := put(); e == nil {
		t.Fatal("receipt failure accepted")
	}
	for _, table := range []string{"query_retention_v1", "query503_receipt_v1", "inbound_events"} {
		var n int
		if e := db.sql.QueryRow(`SELECT count(*) FROM ` + table).Scan(&n); e != nil || n != 0 {
			t.Fatal("partial commit", table, n, e)
		}
	}
	if _, e := db.Exec(ctx, `DROP TRIGGER fail_receipt`); e != nil {
		t.Fatal(e)
	}
	if e := put(); e != nil {
		t.Fatal(e)
	}
	var before, after int64
	db.sql.QueryRow(`SELECT total_changes()`).Scan(&before)
	found, e := q.Query503ReceiptProbe(ctx, "test503", "cmd", "body", "body-event", digest, now)
	db.sql.QueryRow(`SELECT total_changes()`).Scan(&after)
	if e != nil || !found || before != after {
		t.Fatal("probe wrote or missed", found, before, after, e)
	}
	if e := put(); e != nil {
		t.Fatal("duplicate", e)
	}
	if e = q.CommitQuery503Receipt(ctx, "test503", "cmd", "body", "different-event", digest, json.RawMessage(test503Body), false, now, nil); e == nil {
		t.Fatal("phase identity replaced")
	}
	if found, e = q.Query503ReceiptProbe(context.Background(), "test503", "cmd", "body", "body-event", digest, now); e == nil || found {
		t.Fatal("ownerless probe")
	}
	if found, e = q.Query503ReceiptProbe(ctx, "test503", "cmd", "body", "body-event", digest, now.Add(49*time.Hour)); e == nil || found {
		t.Fatal("expired probe")
	}
	cfg, e := q.Config(ctx)
	if e != nil {
		t.Fatal(e)
	}
	if e = q.transaction(ctx, func(tx *sql.Tx) error { return q.SetConfigTx(ctx, tx, cfg.Version, "B", false, "fixture", now) }); e != nil {
		t.Fatal(e)
	}
	if found, e = q.Query503ReceiptProbe(ctx, "test503", "cmd", "body", "body-event", digest, now); e == nil || found {
		t.Fatal("disabled probe")
	}
	cfg, _ = q.Config(ctx)
	if e = q.transaction(ctx, func(tx *sql.Tx) error { return q.SetConfigTx(ctx, tx, cfg.Version, "B", true, "fixture", now) }); e != nil {
		t.Fatal(e)
	}
	if found, e = q.Query503ReceiptProbe(ctx, "test503", "cmd", "body", "body-event", digest, now); e == nil || found {
		t.Fatal("disable/re-enable resurrected")
	}
}

func TestQuery503ResultRollbackAndMissingBody(t *testing.T) {
	db, q, ctx, now := receipt503Fixture(t)
	digest := strings.Repeat("b", 64)
	called := false
	apply := func(tx *sql.Tx) error {
		called = true
		_, e := tx.Exec(`UPDATE devices SET token_version=99 WHERE device_id='test503'`)
		if e != nil {
			return e
		}
		return errors.New("scheduler failure")
	}
	if e := q.CommitQuery503Receipt(ctx, "test503", "cmd", "result", "result-event", digest, nil, true, now, apply); e == nil || called {
		t.Fatal("success without body")
	}
	if e := q.CommitQuery503Receipt(ctx, "test503", "cmd", "body", "body-event", strings.Repeat("a", 64), json.RawMessage(test503Body), false, now, nil); e != nil {
		t.Fatal(e)
	}
	if e := q.CommitQuery503Receipt(ctx, "test503", "cmd", "result", "result-event", digest, nil, true, now, apply); e == nil || !called {
		t.Fatal("result apply not atomic")
	}
	var v, n int
	db.sql.QueryRow(`SELECT token_version FROM devices WHERE device_id='test503'`).Scan(&v)
	db.sql.QueryRow(`SELECT count(*) FROM query503_receipt_v1 WHERE phase='result'`).Scan(&n)
	if v != 1 || n != 0 {
		t.Fatal("rolled back result changed state", v, n)
	}
}

func TestQuery503RuntimeDoesNotUpgradeHistoricalCommand(t *testing.T) {
	db := openTestDB(t)
	ctx := queryRetentionOwnedDevice(t, db, "test503", time.Now())
	if e := db.InsertCommand(ctx, nil, Command{CommandID: "old", Target: "test503", CommandType: 503, Payload: `{"type":503}`, State: "running", CreatedAt: time.Now()}); e != nil {
		t.Fatal(e)
	}
	q, e := db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	enabled, e := q.UsesQuery503Receipts(ctx, "old")
	if e != nil || enabled {
		t.Fatal("old upgraded", e)
	}
}

func TestQuery503ReceiptSurvivesDatabaseReopen(t *testing.T) {
	path := filepath.Join(t.TempDir(), "durable.db")
	db, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	ctx := context.Background()
	q, e := db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	now := time.Now().UTC()
	// Runtime assembly has a callback registry even when no receiver is registered.
	if _, e := db.Exec(ctx, `CREATE TABLE IF NOT EXISTS openapi_callbacks(id INTEGER PRIMARY KEY,robot_id TEXT NOT NULL,type INTEGER NOT NULL,callback_url TEXT NOT NULL,updated_ms INTEGER NOT NULL,UNIQUE(robot_id,type))`); e != nil {
		t.Fatal(e)
	}
	ctx = queryRetentionOwnedDevice(t, db, "test503", now)
	if e = db.InsertCommand(ctx, nil, Command{CommandID: "cmd", Target: "test503", CommandType: 503, Payload: `{"type":503}`, State: "running", CreatedAt: now}); e != nil {
		t.Fatal(e)
	}
	digest := strings.Repeat("a", 64)
	if e = q.CommitQuery503Receipt(ctx, "test503", "cmd", "body", "body-event", digest, json.RawMessage(test503Body), false, now, nil); e != nil {
		t.Fatal(e)
	}
	if e = db.Close(); e != nil {
		t.Fatal(e)
	}
	db, e = Open(path)
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	q, e = db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	found, e := q.Query503ReceiptProbe(ctx, "test503", "cmd", "body", "body-event", digest, now.Add(time.Second))
	if e != nil || !found {
		t.Fatal("durable probe lost after reopen", found, e)
	}
}

func TestQuery503DifferentBodyCommitsSuppressionWithoutReceipt(t *testing.T) {
	db, q, ctx, now := receipt503Fixture(t)
	digest := strings.Repeat("a", 64)
	if e := q.CommitQuery503Receipt(ctx, "test503", "cmd", "body", "body-event", digest, json.RawMessage(test503Body), false, now, nil); e != nil {
		t.Fatal(e)
	}
	changed := strings.Replace(test503Body, "fixture", "different", 1)
	if e := q.CommitQuery503Receipt(ctx, "test503", "cmd", "body", "changed-event", strings.Repeat("b", 64), json.RawMessage(changed), false, now, nil); e == nil {
		t.Fatal("conflict acknowledged")
	}
	rows, e := db.QueryDump(ctx, `SELECT data_state,delivery_state FROM query_retention_v1 WHERE command_id='cmd'`)
	if e != nil || rows[0][0] != "conflict" || rows[0][1] != "suppressed" {
		t.Fatal("conflict not durable", rows, e)
	}
	found, e := q.Query503ReceiptProbe(ctx, "test503", "cmd", "body", "body-event", digest, now)
	if e == nil || found {
		t.Fatal("old body confirmed despite conflict")
	}
	rows, e = db.QueryDump(ctx, `SELECT count(*) FROM query503_receipt_v1`)
	if e != nil || rows[0][0] != "1" {
		t.Fatal("conflicting confirmation inserted", rows, e)
	}
}
