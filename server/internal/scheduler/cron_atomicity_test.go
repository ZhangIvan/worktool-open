package scheduler

import (
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"errors"
	"fmt"
	"path/filepath"
	"strconv"
	"testing"
	"time"
)

func TestCronMutationAuditRollback(t *testing.T) {
	for _, op := range []string{"create", "enable", "disable", "delete"} {
		t.Run(op, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			in := CronJobInput{Name: "synthetic", Target: "synthetic", CommandType: 503, Payload: `{"type":503}`, CronExpr: "* * * * *"}
			id := ""
			initial := op != "enable"
			if op != "create" {
				j, e := f.svc.CreateCronJob(ctx, in)
				if e != nil {
					t.Fatal(e)
				}
				id = j.JobID
				if !initial {
					if e = f.svc.SetCronJobEnabled(ctx, id, false, "test"); e != nil {
						t.Fatal(e)
					}
				}
			}
			countAudits := func() int {
				rows, e := f.db.QueryDump(ctx, `SELECT COUNT(*) FROM audit_log`)
				if e != nil || len(rows) != 1 {
					t.Fatalf("audit query: %v %v", rows, e)
				}
				n, e := strconv.Atoi(rows[0][0])
				if e != nil {
					t.Fatal(e)
				}
				return n
			}
			beforeAudit := countAudits()

			if _, e := f.db.Exec(ctx, `CREATE TRIGGER reject_cron_audit BEFORE INSERT ON audit_log WHEN NEW.kind LIKE 'cron_job_%' BEGIN SELECT RAISE(ABORT,'synthetic audit failure'); END`); e != nil {
				t.Fatal(e)
			}
			for attempt := 0; attempt < 2; attempt++ {
				var e error
				switch op {
				case "create":
					_, e = f.svc.CreateCronJob(ctx, in)
				case "enable":
					e = f.svc.SetCronJobEnabled(ctx, id, true, "test")
				case "disable":
					e = f.svc.SetCronJobEnabled(ctx, id, false, "test")
				case "delete":
					e = f.svc.DeleteCronJob(ctx, id, "test")
				}
				if e == nil {
					t.Fatal("expected failure")
				}
				if got := countAudits(); got != beforeAudit {
					t.Fatalf("failed mutation changed audit count: %d != %d", got, beforeAudit)
				}
				jobs, e := f.svc.CronJobs(ctx)
				if e != nil {
					t.Fatal(e)
				}
				if op == "create" {
					if len(jobs) != 0 {
						t.Fatalf("failed create leaked %d jobs", len(jobs))
					}
				} else if len(jobs) != 1 || jobs[0].Enabled != initial {
					t.Fatalf("failed %s persisted mutation: %+v", op, jobs)
				}
			}
			if _, e := f.db.Exec(ctx, `DROP TRIGGER reject_cron_audit`); e != nil {
				t.Fatal(e)
			}
			switch op {
			case "create":
				if _, e := f.svc.CreateCronJob(ctx, in); e != nil {
					t.Fatal(e)
				}
			case "delete":
				if e := f.svc.DeleteCronJob(ctx, id, "test"); e != nil {
					t.Fatal(e)
				}
			default:
				if e := f.svc.SetCronJobEnabled(ctx, id, !initial, "test"); e != nil {
					t.Fatal(e)
				}
			}
			jobs, e := f.svc.CronJobs(ctx)
			if e != nil {
				t.Fatal(e)
			}
			if op == "delete" {
				if len(jobs) != 0 {
					t.Fatal("delete retry left job")
				}
			} else if len(jobs) != 1 || jobs[0].Enabled != (op != "disable") {
				t.Fatalf("retry state: %+v", jobs)
			}
			if got := countAudits(); got != beforeAudit+1 {
				t.Fatalf("retry audit count: %d != %d", got, beforeAudit+1)
			}
			kind := map[string]string{"create": "cron_job_created", "enable": "cron_job_enabled", "disable": "cron_job_disabled", "delete": "cron_job_deleted"}[op]
			rows, e := f.db.QueryDump(ctx, `SELECT COUNT(*) FROM audit_log WHERE kind='`+kind+`'`)
			if e != nil || len(rows) != 1 || rows[0][0] != "1" {
				t.Fatalf("retry corresponding audit: %v %v", rows, e)
			}

		})
	}
}

func TestCronMutationRevocationWriterPrecedence(t *testing.T) {
	for _, op := range []string{"create", "enable", "disable", "delete"} {
		t.Run(op, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			path := filepath.Join(t.TempDir(), "writer.db")
			db, e := sqlite.Open(path)
			if e != nil {
				t.Fatal(e)
			}
			defer db.Close()
			svc := New(db, statemachine.Default())
			in := CronJobInput{Name: "synthetic", Target: "synthetic", CommandType: 503, Payload: `{"type":503}`, CronExpr: "* * * * *"}
			if e = db.InsertAPIToken(ctx, "synthetic-admin", sqlite.ReservedAdminScopeRobotID, "default", time.Now()); e != nil {
				t.Fatal(e)
			}
			id := ""
			if op != "create" {
				j, e := svc.CreateCronJob(ctx, in)
				if e != nil {
					t.Fatal(e)
				}
				id = j.JobID
				if op == "enable" {
					if e = svc.SetCronJobEnabled(ctx, id, false, "test"); e != nil {
						t.Fatal(e)
					}
				}
			}
			snapshot := func() string {
				rows, e := db.QueryDump(ctx, `SELECT job_id,enabled FROM cron_jobs ORDER BY job_id`)
				if e != nil {
					t.Fatal(e)
				}
				audits, e := db.QueryDump(ctx, `SELECT COUNT(*) FROM audit_log`)
				if e != nil {
					t.Fatal(e)
				}
				return fmt.Sprint(rows, audits)
			}
			before := snapshot()
			other, e := sqlite.Open(path)
			if e != nil {
				t.Fatal(e)
			}
			defer other.Close()
			otherSvc := New(other, statemachine.Default())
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
				switch op {
				case "create":
					_, e := otherSvc.CreateAuthorizedAdminCronJob(ctx, in, "synthetic-admin")
					done <- e
				case "delete":
					done <- otherSvc.DeleteAuthorizedAdminCronJob(ctx, id, "test", "synthetic-admin")
				default:
					done <- otherSvc.SetAuthorizedAdminCronJobEnabled(ctx, id, op == "enable", "test", "synthetic-admin")
				}
			}()
			<-ready
			if e = tx.Commit(); e != nil {
				t.Fatal(e)
			}
			select {
			case e = <-done:
				if !errors.Is(e, sqlite.ErrAdminMutationUnauthorized) {
					t.Fatalf("expected current auth rejection: %v", e)
				}
			case <-ctx.Done():
				t.Fatal(ctx.Err())
			}
			if after := snapshot(); after != before {
				t.Fatalf("revoked mutation committed: %s != %s", after, before)
			}
		})
	}
}
func TestCronMutationEmptyAdminHashNeverUsesTrustedPath(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	in := CronJobInput{Name: "synthetic", Target: "synthetic", CommandType: 503, Payload: `{"type":503}`, CronExpr: "* * * * *"}
	j, e := f.svc.CreateCronJob(ctx, in)
	if e != nil {
		t.Fatal(e)
	}
	for _, op := range []string{"create", "enable", "disable", "delete"} {
		t.Run(op, func(t *testing.T) {
			switch op {
			case "create":
				_, e = f.svc.CreateAuthorizedAdminCronJob(ctx, in, "")
			case "delete":
				e = f.svc.DeleteAuthorizedAdminCronJob(ctx, j.JobID, "test", "")
			default:
				e = f.svc.SetAuthorizedAdminCronJobEnabled(ctx, j.JobID, op == "enable", "test", "")
			}
			if !errors.Is(e, sqlite.ErrAdminMutationUnauthorized) {
				t.Fatalf("empty hash accepted or misclassified: %v", e)
			}
			jobs, e := f.svc.CronJobs(ctx)
			if e != nil || len(jobs) != 1 || !jobs[0].Enabled {
				t.Fatalf("unauthorized mutation: %+v %v", jobs, e)
			}
			rows, e := f.db.QueryDump(ctx, `SELECT COUNT(*) FROM audit_log`)
			if e != nil || len(rows) != 1 || rows[0][0] != "1" {
				t.Fatalf("unauthorized audit: %v %v", rows, e)
			}
		})
	}
}
