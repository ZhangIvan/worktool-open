package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"testing"
)

func TestIndependentReviewOrdinaryThenReliableConflict(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	now := *f.now
	q, e := f.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if e != nil {
		t.Fatal(e)
	}
	f.svc.QueryRetention = q
	ctx = queryPairFixture(t, f.db, testTarget, "synthetic", *f.now)
	if _, e = f.db.OpenSyntheticReliableInbox(ctx, sqlite.DefaultReliableLimits()); e != nil {
		t.Fatal(e)
	}
	e = f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "cross-route", Target: testTarget, CommandType: 506, Payload: `{}`, State: "running", CreatedAt: now})
	if e != nil {
		t.Fatal(e)
	}
	if _, e = q.Admit(ctx, testTarget, "cross-route", json.RawMessage(`{"type":506,"corpList":[]}`), now); e != nil {
		t.Fatal(e)
	}
	if _, e = f.svc.HandleResult(ctx, "cross-route", &wire.ExecResult{Type: 506, ErrorCode: 0}); e != nil {
		t.Fatal(e)
	}
	tx, e := f.db.Tx(ctx)
	if e != nil {
		t.Fatal(e)
	}
	_, e = f.svc.HandleReliableResultTx(ctx, tx, testTarget, "cross-route", &wire.ExecResult{Type: 506, ErrorCode: 1}, json.RawMessage(`[{"type":506,"errorCode":1}]`))
	if e != nil {
		t.Logf("reliable conflict returns %v", e)
		tx.Rollback()
	} else if e = tx.Commit(); e != nil {
		t.Fatal(e)
	}
	r, e := q.Record(ctx, testTarget, "cross-route", now, false)
	if e != nil {
		t.Fatal(e)
	}
	t.Logf("after contradictory receipt: data=%s delivery=%s", r.DataState, r.DeliveryState)
	_, ok, e := q.AcquirePermit(ctx, "cross-route", now)
	if e != nil {
		t.Fatal(e)
	}
	if ok {
		t.Fatal("send permit acquired after contradictory reliable failure")
	}
}
