package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"strings"
	"testing"
)

func TestQuery239DisabledSubmissionAndOldQueueRejected(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	for _, dry := range []bool{false, true} {
		r, e := f.svc.Submit(ctx, SubmitRequest{Target: testTarget, CommandType: 239, Payload: `{"type":239}`, RiskClass: RiskL0, DryRun: dry})
		if e == nil || !strings.Contains(e.Error(), "QUERY239_UNAVAILABLE") || r.CommandID != "" {
			t.Fatal(r, e)
		}
	}
	if e := f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "old239", Target: testTarget, CommandType: 239, Payload: `{}`, State: "queued", CreatedAt: *f.now}); e != nil {
		t.Fatal(e)
	}
	rows, e := f.svc.QueuedForTarget(ctx, testTarget, 10)
	if e != nil || len(rows) != 0 {
		t.Fatal("old dispatched", rows, e)
	}
}
