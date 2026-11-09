package scheduler

import (
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"
)

// This helper exits without closing SQLite, after a known pipeline boundary.
// It does not claim to inject an ambiguous SQLite COMMIT transport error.
func TestCronTickCrashHelper(t *testing.T) {
	path := os.Getenv("CRON_TEST_CRASH_DB")
	if path == "" {
		t.Skip("subprocess only")
	}
	db, e := sqlite.Open(path)
	if e != nil {
		t.Fatal(e)
	}
	svc := New(db, statemachine.Default())
	now := time.Date(2026, 11, 2, 10, 0, 0, 0, time.UTC)
	svc.Now = func() time.Time { return now }
	j, e := svc.CreateCronJob(context.Background(), CronJobInput{Name: "crash synthetic", Target: testTarget, CommandType: 203, Payload: `{"type":203}`, CronExpr: "* * * * *"})
	if e != nil {
		t.Fatal(e)
	}
	now = now.Add(time.Minute)
	if os.Getenv("CRON_TEST_CRASH_PHASE") == "before_commit" {
		tx, e := db.Tx(context.Background())
		if e != nil {
			t.Fatal(e)
		}
		if e = db.InsertCommand(context.Background(), tx, sqlite.Command{CommandID: "synthetic-uncommitted", Target: testTarget, CommandType: 203, Payload: `{"type":203}`, State: "created", RiskClass: RiskL0, CreatedAt: now}); e != nil {
			t.Fatal(e)
		}
		// A real open write transaction, deliberately no COMMIT or ROLLBACK.
		os.Exit(42)
	}
	if os.Getenv("CRON_TEST_CRASH_PHASE") == "after_submit_commit" {
		key := fmt.Sprintf("cron-%s-%d", j.JobID, j.NextFireAt.UnixMilli())
		if _, e = svc.Submit(context.Background(), SubmitRequest{Tenant: j.Tenant, Actor: j.Actor, Operation: "cron.fire", Key: key, Target: j.Target, CommandType: j.CommandType, Payload: j.Payload, RiskClass: j.RiskClass, ParamsFingerprint: key}); e != nil {
			t.Fatal(e)
		}
	}
	os.Exit(42)
}

func TestCronTickCrashReopen(t *testing.T) {
	for _, phase := range []string{"before_submit", "before_commit", "after_submit_commit"} {
		t.Run(phase, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "crash.db")
			exe, e := os.Executable()
			if e != nil {
				t.Fatal(e)
			}
			cmd := exec.Command(exe, "-test.run=^TestCronTickCrashHelper$")
			cmd.Env = append(os.Environ(), "CRON_TEST_CRASH_DB="+path, "CRON_TEST_CRASH_PHASE="+phase)
			output, e := cmd.CombinedOutput()
			exit, ok := e.(*exec.ExitError)
			if !ok || exit.ExitCode() != 42 {
				t.Fatalf("helper exit: %v output=%s", e, output)
			}
			db, e := sqlite.Open(path)
			if e != nil {
				t.Fatal(e)
			}
			t.Cleanup(func() { db.Close() })
			now := time.Date(2026, 11, 2, 10, 1, 0, 0, time.UTC)
			svc := New(db, statemachine.Default())
			svc.Now = func() time.Time { return now }
			f := &fixture{db: db, svc: svc, now: &now}
			ctx := context.Background()
			before, e := db.CommandsByState(ctx, "queued")
			if e != nil {
				t.Fatal(e)
			}
			wantBefore := 0
			if phase == "after_submit_commit" {
				wantBefore = 1
			}
			if len(before) != wantBefore {
				t.Fatalf("pre-recovery commands=%d", len(before))
			}
			ids, e := svc.TickCron(ctx)
			if e != nil || len(ids) != 1 {
				t.Fatalf("recovery %v %v", ids, e)
			}
			if len(before) == 1 && ids[0] != before[0].CommandID {
				t.Fatal("committed command was duplicated")
			}
			for _, q := range []string{`SELECT count(*) FROM commands`, `SELECT count(*) FROM command_events WHERE edge_id='E01'`, `SELECT count(*) FROM idempotency_keys`} {
				if tickCount(t, f, q) != "1" {
					t.Fatalf("unexpected count: %s", q)
				}
			}
			jobs, e := db.CronJobs(ctx)
			if e != nil || len(jobs) != 1 || jobs[0].LastCommandID != ids[0] || !jobs[0].NextFireAt.Equal(now.Add(time.Minute)) {
				t.Fatalf("cursor recovery: %+v %v", jobs, e)
			}
			if again, e := svc.TickCron(ctx); e != nil || len(again) != 0 {
				t.Fatalf("repeat %v %v", again, e)
			}
			t.Logf("real abrupt subprocess exit/reopen at %s recovered command=%s; committed-response loss is modeled, not a driver COMMIT-unknown injection", phase, ids[0])
		})
	}
}

func TestCronTickSameSlotConcurrentSnapshots(t *testing.T) {
	for _, prior := range []bool{false, true} {
		t.Run(fmt.Sprintf("prior_terminal_%v", prior), func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			j := tickJob(t, f)
			baseline := 0
			if prior {
				ids, e := f.svc.TickCron(ctx)
				if e != nil || len(ids) != 1 {
					t.Fatalf("seed %v %v", ids, e)
				}
				f.finish(t, ids[0])
				f.advance(time.Minute)
				baseline = 1
			}
			due, e := f.db.DueCronJobs(ctx, *f.now, 64)
			if e != nil || len(due) != 1 {
				t.Fatalf("snapshot %+v %v", due, e)
			}
			j = due[0]
			expr, e := ParseCron(j.CronExpr)
			if e != nil {
				t.Fatal(e)
			}
			type result struct {
				id  string
				err error
			}
			out := make(chan result, 2)
			start := make(chan struct{})
			for i := 0; i < 2; i++ {
				go func() { <-start; id, e := f.svc.fireCronJob(ctx, j, expr, *f.now); out <- result{id, e} }()
			}
			close(start)
			a, b := <-out, <-out
			if a.err != nil || b.err != nil || (a.id == "" && b.id == "") || (a.id != "" && b.id != "" && a.id != b.id) {
				t.Fatalf("same-slot outcomes %+v %+v", a, b)
			}
			if a.id == "" {
				a.id = b.id
			}
			want := fmt.Sprint(baseline + 1)
			for _, q := range []string{`SELECT count(*) FROM commands`, `SELECT count(*) FROM command_events WHERE edge_id='E01'`, `SELECT count(*) FROM idempotency_keys`} {
				if tickCount(t, f, q) != want {
					t.Fatalf("duplicate effect: %s", q)
				}
			}
			after := tickSnapshot(t, f, j.JobID)
			if after.LastCommandID != a.id || !after.NextFireAt.Equal(f.now.Add(time.Minute)) {
				t.Fatalf("cursor %+v", after)
			}
			t.Logf("two workers on identical due snapshot returned same command=%s; one E01/idempotency row for slot", a.id)
		})
	}
}

func TestCronTickOldSnapshotDoesNotRegressCursor(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	oldNow := *f.now
	expr, e := ParseCron(j.CronExpr)
	if e != nil {
		t.Fatal(e)
	}
	first, e := f.svc.fireCronJob(ctx, j, expr, oldNow)
	if e != nil {
		t.Fatal(e)
	}
	f.finish(t, first)
	f.advance(time.Minute)
	ids, e := f.svc.TickCron(ctx)
	if e != nil || len(ids) != 1 {
		t.Fatalf("new slot %v %v", ids, e)
	}
	before := tickSnapshot(t, f, j.JobID)
	replay, e := f.svc.fireCronJob(ctx, j, expr, oldNow)
	after := tickSnapshot(t, f, j.JobID)
	if e != nil || replay != first {
		t.Fatalf("committed stale replay must report command fact: %s %v", replay, e)
	}
	if after.LastCommandID != before.LastCommandID || !after.NextFireAt.Equal(before.NextFireAt) || !after.LastFireAt.Time.Equal(before.LastFireAt.Time) {
		t.Fatalf("stale cursor write: before=%+v after=%+v", before, after)
	}
	if tickCount(t, f, `SELECT count(*) FROM commands`) != "2" {
		t.Fatal("replay inserted command")
	}
}

func TestCronTickStaleSkipDoesNotAuditOrAdvance(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	if _, e := f.svc.TickCron(ctx); e != nil {
		t.Fatal(e)
	}
	f.advance(time.Minute)
	snapshot := tickSnapshot(t, f, j.JobID)
	oldNow := *f.now
	expr, _ := ParseCron(j.CronExpr)
	if _, e := f.svc.TickCron(ctx); e != nil {
		t.Fatal(e)
	}
	before := tickSnapshot(t, f, j.JobID)
	audits := tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='cron_skip_inflight'`)
	if _, e := f.svc.fireCronJob(ctx, snapshot, expr, oldNow); e != nil {
		t.Fatal(e)
	}
	after := tickSnapshot(t, f, j.JobID)
	if after.LastCommandID != before.LastCommandID || !after.NextFireAt.Equal(before.NextFireAt) || tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='cron_skip_inflight'`) != audits {
		t.Fatal("stale skip changed state/audit")
	}
}

func tickJob(t *testing.T, f *fixture) sqlite.CronJob {
	t.Helper()
	j, err := f.svc.CreateCronJob(context.Background(), CronJobInput{Name: "synthetic", Target: testTarget, CommandType: 203, Payload: `{"type":203}`, CronExpr: "* * * * *"})
	if err != nil {
		t.Fatal(err)
	}
	f.advance(time.Minute)
	return j
}
func tickSQL(t *testing.T, f *fixture, q string) {
	t.Helper()
	if _, err := f.db.Exec(context.Background(), q); err != nil {
		t.Fatal(err)
	}
}
func tickSnapshot(t *testing.T, f *fixture, id string) sqlite.CronJob {
	t.Helper()
	j, ok, e := f.db.GetCronJob(context.Background(), id)
	if e != nil || !ok {
		t.Fatalf("job: %v %v", ok, e)
	}
	return j
}
func tickCount(t *testing.T, f *fixture, q string) string {
	t.Helper()
	rows, e := f.db.QueryDump(context.Background(), q)
	if e != nil {
		t.Fatal(e)
	}
	return rows[0][0]
}

func TestCronTickStorageFailureRetainsDueSlot(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	tickSQL(t, f, `CREATE TRIGGER fail_command BEFORE INSERT ON commands BEGIN SELECT RAISE(ABORT,'synthetic command failure'); END`)
	ids, err := f.svc.TickCron(ctx)
	after := tickSnapshot(t, f, j.JobID)
	t.Logf("first ids=%v err=%v before=%s after=%s commands=%s rejected=%s", ids, err, j.NextFireAt, after.NextFireAt, tickCount(t, f, `SELECT count(*) FROM commands`), tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='cron_fire_rejected'`))
	tickSQL(t, f, `DROP TRIGGER fail_command`)
	again, retryErr := f.svc.TickCron(ctx)
	t.Logf("retry ids=%v err=%v commands=%s", again, retryErr, tickCount(t, f, `SELECT count(*) FROM commands`))
	if err == nil || !after.NextFireAt.Equal(j.NextFireAt) || len(again) != 1 || retryErr != nil {
		t.Error("storage failure must remain due and be retryable, not be a successful business rejection")
	}
}

func TestCronTickInflightAuditFailureRetainsDueSlot(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	ids, e := f.svc.TickCron(ctx)
	if e != nil || len(ids) != 1 {
		t.Fatalf("initial %v %v", ids, e)
	}
	f.advance(time.Minute)
	before := tickSnapshot(t, f, j.JobID)
	tickSQL(t, f, `CREATE TRIGGER fail_skip BEFORE INSERT ON audit_log WHEN NEW.kind='cron_skip_inflight' BEGIN SELECT RAISE(ABORT,'synthetic skip audit failure'); END`)
	_, err := f.svc.TickCron(ctx)
	after := tickSnapshot(t, f, j.JobID)
	tickSQL(t, f, `DROP TRIGGER fail_skip`)
	_, retryErr := f.svc.TickCron(ctx)
	audits := tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='cron_skip_inflight'`)
	t.Logf("first err=%v before=%s after=%s retryErr=%v skipAudits=%s", err, before.NextFireAt, after.NextFireAt, retryErr, audits)
	if err == nil || !after.NextFireAt.Equal(before.NextFireAt) || retryErr != nil || audits != "1" {
		t.Error("skip cursor and required audit must commit together")
	}
}

func TestCronTickCursorFailureRollsBackAdmission(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	tickSQL(t, f, `CREATE TRIGGER fail_cursor BEFORE UPDATE ON cron_jobs BEGIN SELECT RAISE(ABORT,'synthetic cursor failure'); END`)
	_, err := f.svc.TickCron(ctx)
	after := tickSnapshot(t, f, j.JobID)
	commands, e := f.db.CommandsByState(ctx, "queued")
	if e != nil {
		t.Fatal(e)
	}
	tickSQL(t, f, `DROP TRIGGER fail_cursor`)
	ids, retryErr := f.svc.TickCron(ctx)
	t.Logf("first err=%v cursor=%s retry=%v err=%v commands=%s", err, after.NextFireAt, ids, retryErr, tickCount(t, f, `SELECT count(*) FROM commands`))
	if err == nil || !after.NextFireAt.Equal(j.NextFireAt) || len(commands) != 0 || len(ids) != 1 || retryErr != nil || tickCount(t, f, `SELECT count(*) FROM commands`) != "1" {
		t.Error("cursor failure must roll back command; retry must enqueue once")
	}
}

func TestCronTickRejectedCursorFailureDoesNotCommitCronAudit(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	// Synthetic legacy-invalid target exercises Submit's static rejection path.
	tickSQL(t, f, `UPDATE cron_jobs SET target=''`)
	tickSQL(t, f, `CREATE TRIGGER fail_cursor BEFORE UPDATE ON cron_jobs BEGIN SELECT RAISE(ABORT,'synthetic cursor failure'); END`)
	_, err := f.svc.TickCron(ctx)
	after := tickSnapshot(t, f, j.JobID)
	audits := tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='cron_fire_rejected'`)
	tickSQL(t, f, `DROP TRIGGER fail_cursor`)
	_, retryErr := f.svc.TickCron(ctx)
	finalAudits := tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='cron_fire_rejected'`)
	t.Logf("first err=%v cursor=%s audits=%s retryErr=%v finalAudits=%s", err, after.NextFireAt, audits, retryErr, finalAudits)
	if err == nil || !after.NextFireAt.Equal(j.NextFireAt) || audits != "0" || retryErr != nil || finalAudits != "1" {
		t.Error("cron rejection audit must commit with cursor; business rejection must advance on successful retry")
	}
}

func TestCronTickSubmitFailuresRemainRetryable(t *testing.T) {
	for _, kind := range []string{"event", "idempotency", "transition_audit", "commit", "rejection_audit", "guard_rejection_audit"} {
		t.Run(kind, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			j := tickJob(t, f)
			var trigger string
			switch kind {
			case "event":
				trigger = `BEFORE INSERT ON command_events`
			case "idempotency":
				trigger = `BEFORE INSERT ON idempotency_keys`
			case "transition_audit":
				trigger = `BEFORE INSERT ON audit_log WHEN NEW.kind='command_transition'`
			case "rejection_audit":
				tickSQL(t, f, `UPDATE cron_jobs SET target=''`)
				trigger = `BEFORE INSERT ON audit_log WHEN NEW.kind='command_reject'`
			case "guard_rejection_audit":
				for i := 0; i < 8; i++ {
					f.svc.breaker.Record(*f.now, false)
				}
				trigger = `BEFORE INSERT ON audit_log WHEN NEW.kind='command_reject'`
			case "commit":
				tickSQL(t, f, `CREATE TABLE synthetic_parent(id INTEGER PRIMARY KEY)`)
				tickSQL(t, f, `CREATE TABLE synthetic_child(parent_id INTEGER REFERENCES synthetic_parent(id) DEFERRABLE INITIALLY DEFERRED)`)
			}
			if kind == "commit" {
				tickSQL(t, f, `CREATE TRIGGER submit_fault AFTER INSERT ON commands BEGIN INSERT INTO synthetic_child VALUES(42); END`)
			} else {
				tickSQL(t, f, `CREATE TRIGGER submit_fault `+trigger+` BEGIN SELECT RAISE(ABORT,'synthetic submit fault'); END`)
			}
			_, err := f.svc.TickCron(ctx)
			after := tickSnapshot(t, f, j.JobID)
			if err == nil || !after.NextFireAt.Equal(j.NextFireAt) || tickCount(t, f, `SELECT count(*) FROM commands`) != "0" || tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='cron_fire_rejected'`) != "0" {
				t.Errorf("failure incorrectly finalized slot: err=%v before=%s after=%s", err, j.NextFireAt, after.NextFireAt)
			}
			tickSQL(t, f, `DROP TRIGGER submit_fault`)
			ids, retryErr := f.svc.TickCron(ctx)
			want := 1
			if kind == "rejection_audit" || kind == "guard_rejection_audit" {
				want = 0
			}
			if retryErr != nil || len(ids) != want || !tickSnapshot(t, f, j.JobID).NextFireAt.After(j.NextFireAt) {
				t.Fatalf("retry ids=%v err=%v", ids, retryErr)
			}
		})
	}
}

func TestCronTickBusinessRejectionsStillAdvance(t *testing.T) {
	for _, kind := range []string{"static", "breaker", "frozen", "conflict", "approval", "rate"} {
		t.Run(kind, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			j := tickJob(t, f)
			switch kind {
			case "static":
				tickSQL(t, f, `UPDATE cron_jobs SET target=''`)
			case "breaker":
				for i := 0; i < 8; i++ {
					f.svc.breaker.Record(*f.now, false)
				}
			case "frozen":
				f.seed(t, "queued")
				tickSQL(t, f, `UPDATE commands SET state='execution_unknown',risk_class='L1'`)
				tickSQL(t, f, `UPDATE cron_jobs SET risk_class='L1'`)
			case "conflict":
				key := fmt.Sprintf("cron-%s-%d", j.JobID, j.NextFireAt.UnixMilli())
				if _, e := f.svc.Submit(ctx, SubmitRequest{Tenant: j.Tenant, Actor: j.Actor, Operation: "cron.fire", Key: key, Target: j.Target, CommandType: j.CommandType, Payload: j.Payload, RiskClass: j.RiskClass, ParamsFingerprint: "different"}); e != nil {
					t.Fatal(e)
				}
			case "approval":
				tickSQL(t, f, `UPDATE cron_jobs SET risk_class='L2',approval_id='nonexistent-synthetic'`)
			case "rate":
				tickSQL(t, f, `UPDATE cron_jobs SET risk_class='L1'`)
				f.svc.guard.cfg.L1MaxPerTx = 1
				f.svc.guard.allowL1Rate(testTarget, *f.now)
			}
			commandsBefore := tickCount(t, f, `SELECT count(*) FROM commands`)
			ids, e := f.svc.TickCron(ctx)
			after := tickSnapshot(t, f, j.JobID)
			if kind == "conflict" {
				o, ok, err := f.db.GetCronOccurrenceTx(ctx, nil, j.JobID, j.NextFireAt.UnixMilli())
				if e != nil || err != nil || !ok || o.State != "manual_review" || !after.NextFireAt.Equal(j.NextFireAt) {
					t.Fatalf("unverifiable legacy key must be held: %+v %v %v", o, e, err)
				}
				return
			}
			if e != nil || len(ids) != 0 || !after.NextFireAt.Equal(f.now.Add(time.Minute)) || tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='cron_fire_rejected'`) != "1" || tickCount(t, f, `SELECT count(*) FROM commands`) != commandsBefore {
				t.Fatalf("business rejection changed: %v %v next=%s", ids, e, after.NextFireAt)
			}
		})
	}
}

func TestCronTickSkipAndRejectCommitFailuresRollback(t *testing.T) {
	for _, kind := range []string{"cron_skip_inflight", "cron_fire_rejected"} {
		t.Run(kind, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			j := tickJob(t, f)
			if kind == "cron_skip_inflight" {
				if ids, e := f.svc.TickCron(ctx); e != nil || len(ids) != 1 {
					t.Fatalf("seed %v %v", ids, e)
				}
				f.advance(time.Minute)
			} else {
				tickSQL(t, f, `UPDATE cron_jobs SET target=''`)
			}
			before := tickSnapshot(t, f, j.JobID)
			tickSQL(t, f, `CREATE TABLE synthetic_parent(id INTEGER PRIMARY KEY)`)
			tickSQL(t, f, `CREATE TABLE synthetic_child(parent_id INTEGER REFERENCES synthetic_parent(id) DEFERRABLE INITIALLY DEFERRED)`)
			tickSQL(t, f, `CREATE TRIGGER finish_fault AFTER INSERT ON audit_log WHEN NEW.kind='`+kind+`' BEGIN INSERT INTO synthetic_child VALUES(42); END`)
			_, err := f.svc.TickCron(ctx)
			after := tickSnapshot(t, f, j.JobID)
			if err == nil || !after.NextFireAt.Equal(before.NextFireAt) || tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='`+kind+`'`) != "0" || tickCount(t, f, `SELECT count(*) FROM synthetic_child`) != "0" {
				t.Errorf("commit failure retained partial mutation err=%v before=%s after=%s", err, before.NextFireAt, after.NextFireAt)
			}
			tickSQL(t, f, `DROP TRIGGER finish_fault`)
			_, retryErr := f.svc.TickCron(ctx)
			if retryErr != nil || tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='`+kind+`'`) != "1" {
				t.Fatalf("retry failed %v", retryErr)
			}
		})
	}
}
