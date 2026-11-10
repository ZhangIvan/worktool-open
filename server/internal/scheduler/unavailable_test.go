package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"fmt"
	"strings"
	"testing"
)

func TestExplicitUnavailableTypesCannotSubmitDryRunOrCron(t *testing.T) {
	for _, typ := range []int{215, 216, 217, 231, 232, 241, 242} {
		t.Run(fmt.Sprint(typ), func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			payload := fmt.Sprintf(`{"type":%d}`, typ)
			for _, dry := range []bool{false, true} {
				r, e := f.svc.Submit(ctx, SubmitRequest{Target: testTarget, CommandType: typ, Payload: payload, DryRun: dry, RiskClass: RiskL0, ApprovalID: "cannot-override"})
				if e == nil || !strings.Contains(e.Error(), "COMMAND_UNAVAILABLE") || r.CommandID != "" || r.ApprovalID != "" {
					t.Fatalf("admitted %v %v", r, e)
				}
			}
			if _, e := f.svc.CreateCronJob(ctx, CronJobInput{Name: "blocked", Target: testTarget, CommandType: typ, Payload: payload, CronExpr: "* * * * *"}); e == nil || !strings.Contains(e.Error(), "COMMAND_UNAVAILABLE") {
				t.Fatalf("cron allowed %v", e)
			}
			id := fmt.Sprintf("legacy-unavailable-%d", typ)
			if e := f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: testTarget, CommandType: typ, Payload: payload, State: "queued", DryRun: true, CreatedAt: *f.now}); e != nil {
				t.Fatal(e)
			}
			if _, e := f.svc.ExecuteDryRun(ctx, id); e == nil {
				t.Fatal("legacy unavailable dryrun succeeded")
			}
			row, _, _ := f.db.GetCommand(ctx, id)
			if row.State != "queued" {
				t.Fatal("legacy task changed")
			}
			if _, e := f.db.Exec(ctx, `UPDATE commands SET dry_run=0 WHERE command_id=?`, id); e != nil {
				t.Fatal(e)
			}
			pending, e := f.svc.QueuedForTarget(ctx, testTarget, 64)
			if e != nil || len(pending) != 0 {
				t.Fatal("legacy unavailable dispatched")
			}
		})
	}
}
