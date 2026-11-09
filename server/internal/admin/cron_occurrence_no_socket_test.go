package admin

import (
	"cn.worktool.open/server/internal/scheduler"
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestCronManualReadProjectionAndDeletedJob(t *testing.T) {
	f := newMutationNoSocketFixture(t)
	ctx := context.Background()
	now := time.Date(2026, 11, 2, 10, 0, 0, 0, time.UTC)
	f.s.pipeline.Now = func() time.Time { return now }
	j, e := f.s.pipeline.CreateCronJob(ctx, scheduler.CronJobInput{Target: "synthetic", CommandType: 203, Payload: `{"type":203,"private":"not-in-status"}`, CronExpr: "* * * * *"})
	if e != nil {
		t.Fatal(e)
	}
	now = now.Add(time.Minute)
	if _, e = f.db.Exec(ctx, `CREATE TRIGGER fail_command BEFORE INSERT ON commands BEGIN SELECT RAISE(ABORT,'synthetic'); END`); e != nil {
		t.Fatal(e)
	}
	if _, e = f.s.pipeline.TickCron(ctx); e == nil {
		t.Fatal("expected storage failure")
	}
	if _, e = f.db.Exec(ctx, `DROP TRIGGER fail_command`); e != nil {
		t.Fatal(e)
	}
	now = now.Add(24 * time.Hour)
	if _, e = f.s.pipeline.TickCron(ctx); e != nil {
		t.Fatal(e)
	}
	for _, deleted := range []bool{false, true} {
		if deleted {
			if e = f.s.pipeline.DeleteCronJob(ctx, j.JobID, "test"); e != nil {
				t.Fatal(e)
			}
		}
		w := f.record(http.MethodGet, "/api/v1/admin/cron-jobs", "")
		if w.Code != 200 {
			t.Fatalf("read %d %s", w.Code, w.Body.String())
		}
		var data struct {
			Occurrences []map[string]any `json:"occurrences"`
		}
		if e = json.Unmarshal(w.Body.Bytes(), &data); e != nil {
			t.Fatal(e)
		}
		if len(data.Occurrences) != 1 || data.Occurrences[0]["admissionState"] != "manual_review" || data.Occurrences[0]["blockedReasonCode"] != "recovery_horizon_exceeded" || data.Occurrences[0]["firstStartedAtMs"] == nil || strings.Contains(w.Body.String(), "not-in-status") {
			t.Fatalf("manual projection: %s", w.Body.String())
		}
	}
	if _, e = f.db.Exec(ctx, `ALTER TABLE cron_occurrences RENAME TO synthetic_unavailable`); e != nil {
		t.Fatal(e)
	}
	if w := f.record(http.MethodGet, "/api/v1/admin/cron-jobs", ""); w.Code < 500 {
		t.Fatalf("storage error hidden %d %s", w.Code, w.Body.String())
	}
}
