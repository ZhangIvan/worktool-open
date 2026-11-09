package scheduler

import (
	"context"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

func TestQuery503BreakerCountsOnlyFirstCommittedResult(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	q, e := f.db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	*f.now = time.Now().UTC()
	f.svc.QueryRetention = q
	ctx = queryPairFixture(t, f.db, testTarget, "fixture", *f.now)
	if e = f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "503-breaker", Target: testTarget, CommandType: 503, Payload: `{"type":503}`, State: "running", CreatedAt: *f.now}); e != nil {
		t.Fatal(e)
	}
	if _, e = f.db.Exec(ctx, `CREATE TRIGGER receipt_failure BEFORE INSERT ON query503_receipt_v1 BEGIN SELECT RAISE(ABORT,'fault');END`); e != nil {
		t.Fatal(e)
	}
	result := &wire.ExecResult{Type: 503, ErrorCode: 1, TimeCost: 23}
	call := func() error {
		return f.svc.HandleQuery503DurableResult(ctx, testTarget, "503-breaker", "result-event", strings.Repeat("a", 64), result)
	}
	if e = call(); e == nil {
		t.Fatal("failure acknowledged")
	}
	if len(f.svc.breaker.samples) != 0 {
		t.Fatal("uncommitted sample counted")
	}
	if _, e = f.db.Exec(ctx, `DROP TRIGGER receipt_failure`); e != nil {
		t.Fatal(e)
	}
	if e = call(); e != nil {
		t.Fatal(e)
	}
	if len(f.svc.breaker.samples) != 1 {
		t.Fatal("committed sample absent")
	}
	if e = call(); e != nil {
		t.Fatal(e)
	}
	if len(f.svc.breaker.samples) != 1 {
		t.Fatal("duplicate sample counted")
	}
	found, e := q.Query503ReceiptProbe(ctx, testTarget, "503-breaker", "result", "result-event", strings.Repeat("a", 64), *f.now)
	if e != nil || !found || len(f.svc.breaker.samples) != 1 {
		t.Fatal("probe not read-only", found, e)
	}
	if e = f.svc.HandleQuery503DurableResult(ctx, testTarget, "503-breaker", "contradictory-event", strings.Repeat("b", 64), &wire.ExecResult{Type: 503, ErrorCode: 0, TimeCost: 90}); e == nil {
		t.Fatal("contradictory terminal acknowledged")
	}
	rows, e := f.db.QueryDump(ctx, `SELECT terminal_conflict FROM query_retention_enrollment_v1 WHERE command_id='503-breaker'`)
	if e != nil || rows[0][0] != "1" {
		t.Fatal("terminal contradiction not durable", rows, e)
	}
	found, e = q.Query503ReceiptProbe(ctx, testTarget, "503-breaker", "result", "result-event", strings.Repeat("a", 64), *f.now)
	if e == nil || found || len(f.svc.breaker.samples) != 1 {
		t.Fatal("conflicting old receipt confirmed", found, e)
	}
}
