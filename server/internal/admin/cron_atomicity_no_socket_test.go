package admin

import (
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"fmt"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

const cronAtomicBody = `{"name":"synthetic","target":"synthetic","type":503,"cronExpr":"* * * * *"}`

func cronAtomicCase(t *testing.T, f *mutationNoSocketFixture, op string) (string, string, string) {
	t.Helper()
	if op == "create" {
		return "POST", "/api/v1/admin/cron-jobs", cronAtomicBody
	}
	j, e := f.s.pipeline.CreateCronJob(context.Background(), scheduler.CronJobInput{Name: "synthetic", Target: "synthetic", CommandType: 503, Payload: `{"type":503}`, CronExpr: "* * * * *"})
	if e != nil {
		t.Fatal(e)
	}
	if op == "enable" {
		if e = f.s.pipeline.SetCronJobEnabled(context.Background(), j.JobID, false, "test"); e != nil {
			t.Fatal(e)
		}
	}
	if op == "delete" {
		return "DELETE", "/api/v1/admin/cron-jobs/" + j.JobID, ""
	}
	return "POST", "/api/v1/admin/cron-jobs/" + j.JobID + "/enabled", fmt.Sprintf(`{"enabled":%t}`, op == "enable")
}
func cronAtomicSnapshot(t *testing.T, f *mutationNoSocketFixture) string {
	t.Helper()
	rows, e := f.db.QueryDump(context.Background(), `SELECT job_id,enabled FROM cron_jobs ORDER BY job_id`)
	if e != nil {
		t.Fatal(e)
	}
	return fmt.Sprint(rows) + "/" + mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM audit_log`)
}

// cronAtomicAssertRetry verifies durable effects, not just a successful response.
func cronAtomicAssertRetry(t *testing.T, f *mutationNoSocketFixture, op, path, beforeAudit string) {
	t.Helper()
	previous, err := strconv.Atoi(beforeAudit)
	if err != nil {
		t.Fatal(err)
	}
	delta := 1
	if op == "create" {
		delta = 2
	}
	if got := mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM audit_log`); got != strconv.Itoa(previous+delta) {
		t.Fatalf("retry audit total: got %s want %d", got, previous+delta)
	}
	if op == "create" {
		if mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM cron_jobs WHERE enabled=1`) != "1" {
			t.Fatal("create retry missing enabled job")
		}
		for _, kind := range []string{"cron_job_created", "admin_cron_job_created"} {
			if mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM audit_log WHERE kind='`+kind+`'`) != "1" {
				t.Fatalf("retry must commit exactly one %s audit", kind)
			}
		}
		return
	}
	id := strings.TrimSuffix(strings.TrimPrefix(path, "/api/v1/admin/cron-jobs/"), "/enabled")
	job, ok, err := f.s.pipeline.GetCronJob(context.Background(), id)
	if err != nil {
		t.Fatal(err)
	}
	if op == "delete" {
		if ok {
			t.Fatal("delete retry left job")
		}
	} else if !ok || job.Enabled != (op == "enable") {
		t.Fatalf("%s retry state: exists=%v enabled=%v", op, ok, job.Enabled)
	}
	kind := map[string]string{"enable": "cron_job_enabled", "disable": "cron_job_disabled", "delete": "cron_job_deleted"}[op]
	if mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM audit_log WHERE kind='`+kind+`' AND subject='`+id+`'`) != "1" {
		t.Fatalf("retry must commit exactly one corresponding %s audit", kind)
	}
}

func TestCronAdminNoSocketAuditRollbackAndRetry(t *testing.T) {
	for _, kind := range []string{"cron_job_created", "admin_cron_job_created", "cron_job_enabled", "cron_job_disabled", "cron_job_deleted"} {
		t.Run(kind, func(t *testing.T) {
			f := newMutationNoSocketFixture(t)
			op := map[string]string{"cron_job_created": "create", "admin_cron_job_created": "create", "cron_job_enabled": "enable", "cron_job_disabled": "disable", "cron_job_deleted": "delete"}[kind]
			method, path, body := cronAtomicCase(t, f, op)
			before := cronAtomicSnapshot(t, f)
			beforeAudit := mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM audit_log`)
			if _, e := f.db.Exec(context.Background(), `CREATE TRIGGER cron_audit_fault BEFORE INSERT ON audit_log WHEN NEW.kind='`+kind+`' BEGIN SELECT RAISE(ABORT,'PRIVATE_SQL_FAILURE'); END`); e != nil {
				t.Fatal(e)
			}
			for i := 0; i < 2; i++ {
				w := f.record(method, path, body)
				if w.Code != 500 || !strings.Contains(w.Body.String(), `"error":"STORE"`) || strings.Contains(w.Body.String(), "PRIVATE_SQL_FAILURE") {
					t.Fatalf("%d %s", w.Code, w.Body)
				}
				if got := cronAtomicSnapshot(t, f); got != before {
					t.Fatalf("mutation survived failure: %s != %s", got, before)
				}
			}
			if _, e := f.db.Exec(context.Background(), `DROP TRIGGER cron_audit_fault`); e != nil {
				t.Fatal(e)
			}
			w := f.record(method, path, body)
			want := 200
			if op == "create" {
				want = 201
			}
			if w.Code != want {
				t.Fatalf("retry: %d %s", w.Code, w.Body)
			}
			if op == "create" {
				if mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM cron_jobs`) != "1" || mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM audit_log WHERE kind IN ('cron_job_created','admin_cron_job_created')`) != "2" {
					t.Fatal("retry did not create exactly one job and two audits")
				}
			}
			cronAtomicAssertRetry(t, f, op, path, beforeAudit)
		})
	}
}
func TestCronAdminNoSocketCurrentCredentialRecheck(t *testing.T) {
	for _, op := range []string{"create", "enable", "disable", "delete"} {
		for _, change := range []string{"status='revoked'", "robot_id='" + sqlite.ReservedApproverScopeRobotID + "'", "robot_id='synthetic-robot'"} {
			t.Run(op+change, func(t *testing.T) {
				f := newMutationNoSocketFixture(t)
				method, path, body := cronAtomicCase(t, f, op)
				before := cronAtomicSnapshot(t, f)
				var once sync.Once
				f.s.now = func() time.Time {
					once.Do(func() {
						if _, e := f.db.Exec(context.Background(), `UPDATE api_tokens SET `+change+` WHERE token_hash=?`, sha256Hex(f.token)); e != nil {
							t.Fatal(e)
						}
					})
					return time.Now()
				}
				w := f.record(method, path, body)
				if w.Code != 401 || !strings.Contains(w.Body.String(), `"error":"INVALID_TOKEN"`) {
					t.Fatalf("%d %s", w.Code, w.Body)
				}
				if got := cronAtomicSnapshot(t, f); got != before {
					t.Fatalf("unauthorized write: %s != %s", got, before)
				}
			})
		}
	}
}
func TestCronAdminNoSocketInputGuardsAndNotFound(t *testing.T) {
	f := newMutationNoSocketFixture(t)
	before := cronAtomicSnapshot(t, f)
	for _, tc := range []struct {
		body   string
		status int
	}{
		{`{"name":"x","target":"x","type":503,"cronExpr":"invalid"}`, 400},
		{`{"name":"x","target":"x","type":503,"payload":null,"cronExpr":"* * * * *"}`, 400},
		{`{"name":"x","target":"x","type":219,"cronExpr":"* * * * *"}`, 403},
		{`{"name":"x","target":"x","type":219,"approvalId":"missing","cronExpr":"* * * * *"}`, 409},
		{`{"name":"x","target":"x","type":219,"riskClass":"L0","cronExpr":"* * * * *"}`, 400},
	} {
		w := f.record("POST", "/api/v1/admin/cron-jobs", tc.body)
		if w.Code != tc.status {
			t.Fatalf("%s: %d %s", tc.body, w.Code, w.Body)
		}
		if got := cronAtomicSnapshot(t, f); got != before {
			t.Fatalf("rejected input %s persisted changes: %s != %s", tc.body, got, before)
		}
	}
	for _, method := range []string{"POST", "DELETE"} {
		path := "/api/v1/admin/cron-jobs/missing"
		body := ""
		if method == "POST" {
			path += "/enabled"
			body = `{"enabled":true}`
		}
		w := f.record(method, path, body)
		if w.Code != 404 {
			t.Fatalf("%d %s", w.Code, w.Body)
		}
	}
	if got := cronAtomicSnapshot(t, f); got != before {
		t.Fatal("not found committed audit")
	}
}
func TestCronAdminNoSocketCommitFailureAndRetry(t *testing.T) {
	for _, op := range []string{"create", "enable", "disable", "delete"} {
		t.Run(op, func(t *testing.T) {
			f := newMutationNoSocketFixture(t)
			method, path, body := cronAtomicCase(t, f, op)
			before := cronAtomicSnapshot(t, f)
			beforeAudit := mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM audit_log`)
			for _, q := range []string{`CREATE TABLE synthetic_cron_parent(id INTEGER PRIMARY KEY)`, `CREATE TABLE synthetic_cron_child(parent_id INTEGER REFERENCES synthetic_cron_parent(id) DEFERRABLE INITIALLY DEFERRED)`, `CREATE TRIGGER cron_commit_fault AFTER INSERT ON audit_log WHEN NEW.kind LIKE 'cron_job_%' BEGIN INSERT INTO synthetic_cron_child VALUES(42); END`} {
				if _, e := f.db.Exec(context.Background(), q); e != nil {
					t.Fatal(e)
				}
			}
			w := f.record(method, path, body)
			if w.Code != 500 || !strings.Contains(w.Body.String(), `"error":"STORE"`) || strings.Contains(w.Body.String(), "FOREIGN") {
				t.Fatalf("%d %s", w.Code, w.Body)
			}
			if got := cronAtomicSnapshot(t, f); got != before {
				t.Fatalf("commit failure persisted changes: %s != %s", got, before)
			}
			if mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM synthetic_cron_child`) != "0" {
				t.Fatal("deferred transaction leaked")
			}
			if _, e := f.db.Exec(context.Background(), `INSERT INTO synthetic_cron_parent VALUES(42)`); e != nil {
				t.Fatal(e)
			}
			w = f.record(method, path, body)
			want := 200
			if op == "create" {
				want = 201
			}
			if w.Code != want {
				t.Fatalf("pool retry: %d %s", w.Code, w.Body)
			}
			if op == "create" {
				if mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM cron_jobs`) != "1" || mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM audit_log WHERE kind IN ('cron_job_created','admin_cron_job_created')`) != "2" {
					t.Fatal("retry did not commit exactly one job and two audits")
				}
			}
			cronAtomicAssertRetry(t, f, op, path, beforeAudit)
		})
	}
}
