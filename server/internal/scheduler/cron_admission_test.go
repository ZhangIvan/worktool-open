package scheduler

import (
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"database/sql"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"
)

func slotState(t *testing.T, f *fixture, j sqlite.CronJob) sqlite.CronOccurrence {
	t.Helper()
	o, ok, e := f.db.GetCronOccurrenceTx(context.Background(), nil, j.JobID, j.NextFireAt.UnixMilli())
	if e != nil || !ok {
		t.Fatalf("occurrence %v %v", ok, e)
	}
	return o
}
func waitCronBarrier(t *testing.T, ch <-chan struct{}) {
	t.Helper()
	select {
	case <-ch:
	case <-time.After(20 * time.Second):
		t.Fatal("claim barrier never reached")
	}
}

// Original L1 red oracle, now tests the authorized deferral contract in the ordinary suite.
func TestCronAdmissionL1FailureDefersAndRecoversSameSlot(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	tickSQL(t, f, `UPDATE cron_jobs SET risk_class='L1'`)
	j = tickSnapshot(t, f, j.JobID)
	f.svc.guard.cfg.L1MaxPerTx = 1
	tickSQL(t, f, `CREATE TRIGGER l1_fault BEFORE INSERT ON commands BEGIN SELECT RAISE(ABORT,'synthetic L1 storage failure'); END`)
	_, e := f.svc.TickCron(ctx)
	if e == nil {
		t.Fatal("expected real storage failure")
	}
	if !tickSnapshot(t, f, j.JobID).NextFireAt.Equal(j.NextFireAt) {
		t.Fatal("failed slot advanced")
	}
	tickSQL(t, f, `DROP TRIGGER l1_fault`)
	ids, e := f.svc.TickCron(ctx)
	o := slotState(t, f, j)
	if e != nil || len(ids) != 0 || o.State != "retry_wait" || o.Reason != "rate_limited_retry" || o.Attempts != 2 || !tickSnapshot(t, f, j.JobID).NextFireAt.Equal(j.NextFireAt) {
		t.Fatalf("retry lost identity: %+v %v %v", o, ids, e)
	}
	if len(f.svc.guard.hits[testTarget]) != 1 {
		t.Fatal("rate denial appended or refunded quota")
	}
	if _, e = f.svc.TickCron(ctx); e != nil {
		t.Fatal(e)
	}
	if slotState(t, f, j).Attempts != 2 {
		t.Fatal("future retry repeatedly charged")
	}
	f.advance(time.Minute)
	ids, e = f.svc.TickCron(ctx)
	o = slotState(t, f, j)
	if e != nil || len(ids) != 1 || o.State != "committed" || o.CommandID != ids[0] || o.Attempts != 3 || tickCount(t, f, `SELECT count(*) FROM commands`) != "1" {
		t.Fatalf("same-slot recovery: %+v %v %v", o, ids, e)
	}
	if !tickSnapshot(t, f, j.JobID).NextFireAt.Equal(f.now.Add(time.Minute)) {
		t.Fatal("missed slots were not merged")
	}
	if len(f.svc.guard.hits[testTarget]) != 1 {
		t.Fatal("new successful attempt must be charged")
	}
}

// Both former mixed outcomes are tested with two Services sharing real SQLite.
// The claim owner alone reaches gates; the contender must stop before admission.
func TestCronAdmissionMixedOrdersHaveSingleDecision(t *testing.T) {
	for _, ownerRejects := range []bool{false, true} {
		t.Run(fmt.Sprint(ownerRejects), func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			j := tickJob(t, f)
			expr, _ := ParseCron(j.CronExpr)
			owner := New(f.db, statemachine.Default())
			owner.Now = f.svc.Now
			at := *f.now
			if !ownerRejects {
				at = at.Add(-2 * time.Minute)
			}
			for i := 0; i < 8; i++ {
				owner.breaker.Record(at, false)
			}
			entered, release := make(chan struct{}), make(chan struct{})
			owner.breaker.SetClock(func() time.Time { close(entered); <-release; return *f.now })
			type result struct {
				id string
				e  error
			}
			done := make(chan result, 1)
			go func() { id, e := owner.fireCronJob(ctx, j, expr, *f.now); done <- result{id, e} }()
			waitCronBarrier(t, entered)
			otherID, otherErr := f.svc.fireCronJob(ctx, j, expr, *f.now)
			close(release)
			outcome := <-done
			if otherErr != nil || otherID != "" || outcome.e != nil {
				t.Fatalf("competing outcome %s %v %+v", otherID, otherErr, outcome)
			}
			o := slotState(t, f, j)
			after := tickSnapshot(t, f, j.JobID)
			if ownerRejects {
				if o.State != "rejected" || outcome.id != "" || tickCount(t, f, `SELECT count(*) FROM commands`) != "0" {
					t.Fatalf("reject owner %+v", o)
				}
			} else {
				if o.State != "committed" || outcome.id == "" || after.LastCommandID != outcome.id || o.CommandID != outcome.id {
					t.Fatalf("success owner %+v %+v", o, after)
				}
				f.advance(time.Minute)
				ids, e := f.svc.TickCron(ctx)
				if e != nil || len(ids) != 0 || tickCount(t, f, `SELECT count(*) FROM commands`) != "1" {
					t.Fatalf("inflight protection lost: %v %v", ids, e)
				}
			}
			if o.Attempts != 1 {
				t.Fatal("loser reached gates")
			}
		})
	}
}

func TestCronAdmissionFenceTakeoverStopsLateWorker(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	expr, _ := ParseCron(j.CronExpr)
	old, _, e := f.svc.claimCron(ctx, j, expr, *f.now)
	if e != nil || old == nil {
		t.Fatal(e)
	}
	f.advance(cronClaimLease)
	fresh, _, e := f.svc.claimCron(ctx, j, expr, *f.now)
	if e != nil || fresh == nil || fresh.occurrence.Fence <= old.occurrence.Fence {
		t.Fatalf("takeover %v", e)
	}
	key := cronKey(j)
	req := SubmitRequest{Tenant: j.Tenant, Actor: j.Actor, Operation: "cron.fire", Key: key, Target: j.Target, CommandType: j.CommandType, Payload: j.Payload, RiskClass: j.RiskClass, ParamsFingerprint: key}
	beforeAudits := tickCount(t, f, `SELECT count(*) FROM audit_log`)
	if _, e = f.svc.submit(ctx, req, old); !errors.Is(e, errCronSuperseded) {
		t.Fatalf("stale success admitted: %v", e)
	}
	if tickCount(t, f, `SELECT count(*) FROM audit_log`) != beforeAudits {
		t.Fatal("stale preparation wrote an audit outside its fence")
	}
	if tickCount(t, f, `SELECT count(*) FROM commands`) != "0" {
		t.Fatal("stale writer enqueued")
	}
	res, e := f.svc.submit(ctx, req, fresh)
	if e != nil || res.CommandID == "" {
		t.Fatalf("fresh %v", e)
	}
	id, e := f.svc.recoverCronError(ctx, old, errors.New("synthetic lost response"))
	if e != nil || id != res.CommandID {
		t.Fatalf("durable result reconciliation %s %v", id, e)
	}
	if tickCount(t, f, `SELECT count(*) FROM commands`) != "1" {
		t.Fatal("duplicated command")
	}
}

func TestCronAdmissionFailureAndManualBoundaries(t *testing.T) {
	for _, kind := range []string{"disable_enable", "delete", "age_exact", "age_before", "digest"} {
		t.Run(kind, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			j := tickJob(t, f)
			expr, _ := ParseCron(j.CronExpr)
			a, _, e := f.svc.claimCron(ctx, j, expr, *f.now)
			if e != nil || a == nil {
				t.Fatal(e)
			}
			switch kind {
			case "disable_enable":
				if e = f.svc.SetCronJobEnabled(ctx, j.JobID, false, "test"); e != nil {
					t.Fatal(e)
				}
				if e = f.svc.SetCronJobEnabled(ctx, j.JobID, true, "test"); e != nil {
					t.Fatal(e)
				}
			case "delete":
				if e = f.svc.DeleteCronJob(ctx, j.JobID, "test"); e != nil {
					t.Fatal(e)
				}
			case "age_exact":
				f.advance(24 * time.Hour)
			case "age_before":
				f.advance(24*time.Hour - time.Millisecond)
			case "digest":
				tickSQL(t, f, `UPDATE cron_jobs SET payload='{"type":203,"changed":true}'`)
			}
			key := cronKey(j)
			res, e := f.svc.submit(ctx, SubmitRequest{Tenant: j.Tenant, Actor: j.Actor, Operation: "cron.fire", Key: key, Target: j.Target, CommandType: j.CommandType, Payload: j.Payload, RiskClass: j.RiskClass, ParamsFingerprint: key}, a)
			o := slotState(t, f, j)
			if kind == "age_before" {
				if e != nil || res.CommandID == "" || o.State != "committed" {
					t.Fatalf("before boundary %v %+v", e, o)
				}
				return
			}
			if !errors.Is(e, errCronSuperseded) || o.State != "manual_review" || tickCount(t, f, `SELECT count(*) FROM commands`) != "0" {
				t.Fatalf("manual fence %v %+v", e, o)
			}
			views, e := f.db.OpenCronOccurrences(ctx)
			if e != nil || len(views) != 1 || views[0].Reason == "" {
				t.Fatalf("not visible %v %+v", e, views)
			}
		})
	}
}

func TestCronAdmissionWaitingJobsDoNotStarveReadyJob(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	var blocked []sqlite.CronJob
	for i := 0; i < 65; i++ {
		j, e := f.svc.CreateCronJob(ctx, CronJobInput{Name: fmt.Sprint(i), Target: testTarget, CommandType: 203, Payload: `{"type":203}`, CronExpr: "* * * * *"})
		if e != nil {
			t.Fatal(e)
		}
		blocked = append(blocked, j)
	}
	f.advance(time.Minute)
	for _, j := range blocked {
		expr, _ := ParseCron(j.CronExpr)
		a, _, e := f.svc.claimCron(ctx, j, expr, *f.now)
		if e != nil || a == nil {
			t.Fatal(e)
		}
	}
	ready, e := f.svc.CreateCronJob(ctx, CronJobInput{Name: "ready", Target: testTarget, CommandType: 203, Payload: `{"type":203}`, CronExpr: "* * * * *"})
	if e != nil {
		t.Fatal(e)
	}
	// Future waits precede the new runnable job; filtering must occur before LIMIT.
	if _, e = f.db.Exec(ctx, `UPDATE cron_occurrences SET state='retry_wait',next_attempt_ms=?`, f.now.Add(time.Hour).UnixMilli()); e != nil {
		t.Fatal(e)
	}
	f.advance(time.Minute)
	ids, e := f.svc.TickCron(ctx)
	if e != nil || len(ids) != 1 || tickSnapshot(t, f, ready.JobID).LastCommandID != ids[0] {
		t.Fatalf("starved %v %v", ids, e)
	}
}

func TestCronAdmissionLegacyExpiredEvidenceReconciles(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	key := cronKey(j)
	res, e := f.svc.Submit(ctx, SubmitRequest{Tenant: j.Tenant, Actor: j.Actor, Operation: "cron.fire", Key: key, Target: j.Target, CommandType: j.CommandType, Payload: j.Payload, RiskClass: j.RiskClass, ParamsFingerprint: key})
	if e != nil {
		t.Fatal(e)
	}
	f.advance(25 * time.Hour)
	ids, e := f.svc.TickCron(ctx)
	if e != nil || len(ids) != 1 || ids[0] != res.CommandID || tickCount(t, f, `SELECT count(*) FROM commands`) != "1" {
		t.Fatalf("expired legacy replay %v %v", ids, e)
	}
}

func TestCronAdmissionCrashHelper(t *testing.T) {
	path := os.Getenv("CRON_ADMISSION_CRASH_DB")
	if path == "" {
		t.Skip("subprocess helper")
	}
	db, e := sqlite.Open(path)
	if e != nil {
		t.Fatal(e)
	}
	now := time.Date(2026, 11, 2, 10, 0, 0, 0, time.UTC)
	svc := New(db, statemachine.Default())
	svc.Now = func() time.Time { return now }
	j, e := svc.CreateCronJob(context.Background(), CronJobInput{Target: testTarget, CommandType: 203, Payload: `{"type":203}`, CronExpr: "* * * * *"})
	if e != nil {
		t.Fatal(e)
	}
	now = now.Add(time.Minute)
	expr, _ := ParseCron(j.CronExpr)
	switch os.Getenv("CRON_ADMISSION_CRASH_PHASE") {
	case "claimed":
		a, _, e := svc.claimCron(context.Background(), j, expr, now)
		if e != nil || a == nil {
			t.Fatal(e)
		}
	case "uncommitted":
		a, _, e := svc.claimCron(context.Background(), j, expr, now)
		if e != nil {
			t.Fatal(e)
		}
		e = svc.withTx(context.Background(), func(tx *sql.Tx) error {
			valid, e := svc.fenceCronTx(context.Background(), tx, a, now)
			if e != nil || !valid {
				return errors.New("fence failed")
			}
			if e = db.InsertCommand(context.Background(), tx, sqlite.Command{CommandID: "uncommitted", Target: testTarget, CommandType: 203, Payload: j.Payload, State: "created", RiskClass: RiskL0, CreatedAt: now}); e != nil {
				return e
			}
			os.Exit(42)
			return nil
		})
		if e != nil {
			t.Fatal(e)
		}
	case "committed":
		if ids, e := svc.TickCron(context.Background()); e != nil || len(ids) != 1 {
			t.Fatalf("commit %v %v", ids, e)
		}
	}
	os.Exit(42)
}
func TestCronAdmissionCrashReopen(t *testing.T) {
	for _, phase := range []string{"claimed", "uncommitted", "committed"} {
		t.Run(phase, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "crash.db")
			exe, e := os.Executable()
			if e != nil {
				t.Fatal(e)
			}
			cmd := exec.Command(exe, "-test.run=^TestCronAdmissionCrashHelper$")
			cmd.Env = append(os.Environ(), "CRON_ADMISSION_CRASH_DB="+path, "CRON_ADMISSION_CRASH_PHASE="+phase)
			output, e := cmd.CombinedOutput()
			exit, ok := e.(*exec.ExitError)
			if !ok || exit.ExitCode() != 42 {
				t.Fatalf("crash helper %v %s", e, output)
			}
			db, e := sqlite.Open(path)
			if e != nil {
				t.Fatal(e)
			}
			t.Cleanup(func() { db.Close() })
			now := time.Date(2026, 11, 2, 10, 2, 0, 0, time.UTC)
			svc := New(db, statemachine.Default())
			svc.Now = func() time.Time { return now }
			f := &fixture{svc: svc, db: db, now: &now}
			ids, e := svc.TickCron(context.Background())
			if e != nil {
				t.Fatal(e)
			}
			if phase != "committed" && len(ids) != 1 {
				t.Fatalf("recovery %v", ids)
			}
			if tickCount(t, f, `SELECT count(*) FROM commands`) != "1" || tickCount(t, f, `SELECT count(*) FROM command_events WHERE edge_id='E01'`) != "1" {
				t.Fatal("crash duplicated/lost admission")
			}
		})
	}
}

func TestCronAdmissionLateApprovalAndRejectHaveNoEffects(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	tickSQL(t, f, `UPDATE cron_jobs SET risk_class='L2',approval_id=''`)
	j = tickSnapshot(t, f, j.JobID)
	expr, _ := ParseCron(j.CronExpr)
	old, _, e := f.svc.claimCron(ctx, j, expr, *f.now)
	if e != nil {
		t.Fatal(e)
	}
	f.advance(cronClaimLease)
	fresh, _, e := f.svc.claimCron(ctx, j, expr, *f.now)
	if e != nil || fresh == nil {
		t.Fatal(e)
	}
	before := tickCount(t, f, `SELECT count(*) FROM audit_log`)
	key := cronKey(j)
	_, e = f.svc.submit(ctx, SubmitRequest{Tenant: j.Tenant, Actor: j.Actor, Operation: "cron.fire", Key: key, Target: j.Target, CommandType: j.CommandType, Payload: j.Payload, RiskClass: RiskL2, ParamsFingerprint: key}, old)
	var ge *GuardError
	if !errors.As(e, &ge) || ge.Code != ErrCodeApprovalNeeded {
		t.Fatal(e)
	}
	if _, e = f.svc.rejectCronAdmission(ctx, old, e); e != nil {
		t.Fatal(e)
	}
	if tickCount(t, f, `SELECT count(*) FROM approvals`) != "0" || tickCount(t, f, `SELECT count(*) FROM audit_log`) != before || tickCount(t, f, `SELECT count(*) FROM commands`) != "0" {
		t.Fatal("stale rejection/approval had persistent side effects")
	}
}

func TestCronAdmissionFinalApprovalRecheckAuditsRejection(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	payload := `{"type":219}`
	ap, e := f.svc.RequestApproval(ctx, ApprovalRequestInput{Actor: "op", Target: testTarget, CommandType: 219, Payload: payload, Recurring: true})
	if e != nil {
		t.Fatal(e)
	}
	if e = f.svc.DecideApproval(ctx, ap.ApprovalID, "independent", true, "synthetic"); e != nil {
		t.Fatal(e)
	}
	j, e := f.svc.CreateCronJob(ctx, CronJobInput{Target: testTarget, CommandType: 219, Payload: payload, CronExpr: "* * * * *", ApprovalID: ap.ApprovalID})
	if e != nil {
		t.Fatal(e)
	}
	f.advance(time.Minute)
	expr, _ := ParseCron(j.CronExpr)
	dbs, e := f.db.QueryDump(ctx, `PRAGMA database_list`)
	if e != nil {
		t.Fatal(e)
	}
	other, e := sqlite.Open(dbs[0][2])
	if e != nil {
		t.Fatal(e)
	}
	defer other.Close()
	calls := 0
	f.svc.Now = func() time.Time {
		calls++
		if calls == 3 {
			if _, e := other.Exec(ctx, `UPDATE approvals SET status='rejected' WHERE approval_id=?`, ap.ApprovalID); e != nil {
				t.Fatal(e)
			}
		}
		return *f.now
	}
	ids, e := f.svc.runCronAdmission(ctx, j, expr, *f.now)
	if e != nil || ids != "" {
		t.Fatalf("approval race %s %v", ids, e)
	}
	if tickCount(t, f, `SELECT count(*) FROM commands`) != "0" || tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='command_reject'`) != "1" || tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='cron_fire_rejected'`) != "1" {
		t.Fatal("final approval rejection audit incomplete")
	}
}

func TestCronAdmissionAtomicFinalizationFaults(t *testing.T) {
	for _, kind := range []string{"claim_statement", "claim_commit", "occurrence", "cursor", "command_commit", "whitelist_audit"} {
		t.Run(kind, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			j := tickJob(t, f)
			var trigger string
			switch kind {
			case "claim_statement":
				trigger = `BEFORE INSERT ON cron_occurrences BEGIN SELECT RAISE(ABORT,'claim failed'); END`
			case "occurrence":
				trigger = `BEFORE UPDATE ON cron_occurrences WHEN NEW.state='committed' BEGIN SELECT RAISE(ABORT,'occurrence failed'); END`
			case "cursor":
				trigger = `BEFORE UPDATE ON cron_jobs BEGIN SELECT RAISE(ABORT,'cursor failed'); END`
			case "whitelist_audit":
				trigger = `BEFORE INSERT ON audit_log WHEN NEW.kind='whitelist_skip_no_recipient' BEGIN SELECT RAISE(ABORT,'whitelist audit failed'); END`
			default:
				tickSQL(t, f, `CREATE TABLE synthetic_parent(id INTEGER PRIMARY KEY)`)
				tickSQL(t, f, `CREATE TABLE synthetic_child(parent_id INTEGER REFERENCES synthetic_parent(id) DEFERRABLE INITIALLY DEFERRED)`)
				table := "commands"
				if kind == "claim_commit" {
					table = "cron_occurrences"
				}
				trigger = `AFTER INSERT ON ` + table + ` BEGIN INSERT INTO synthetic_child VALUES(42); END`
			}
			tickSQL(t, f, `CREATE TRIGGER admission_fault `+trigger)
			_, e := f.svc.TickCron(ctx)
			if e == nil {
				t.Fatal("fault not observed")
			}
			for _, q := range []string{`SELECT count(*) FROM commands`, `SELECT count(*) FROM command_events`, `SELECT count(*) FROM idempotency_keys`, `SELECT count(*) FROM cron_occurrences WHERE state='committed'`} {
				if tickCount(t, f, q) != "0" {
					t.Fatalf("partial commit %s", q)
				}
			}
			if !tickSnapshot(t, f, j.JobID).NextFireAt.Equal(j.NextFireAt) {
				t.Fatal("partial cursor")
			}
			tickSQL(t, f, `DROP TRIGGER admission_fault`)
			ids, e := f.svc.TickCron(ctx)
			if e != nil || len(ids) != 1 || slotState(t, f, j).State != "committed" {
				t.Fatalf("retry %v %v", ids, e)
			}
		})
	}
}
func TestCronAdmissionDivergentPendingCursorBecomesManual(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	expr, _ := ParseCron(j.CronExpr)
	if a, _, e := f.svc.claimCron(ctx, j, expr, *f.now); e != nil || a == nil {
		t.Fatal(e)
	}
	f.advance(cronClaimLease)
	if _, e := f.db.Exec(ctx, `UPDATE cron_jobs SET next_fire_ms=? WHERE job_id=?`, f.now.UnixMilli(), j.JobID); e != nil {
		t.Fatal(e)
	}
	if _, e := f.svc.TickCron(ctx); e != nil {
		t.Fatal(e)
	}
	o := slotState(t, f, j)
	if o.State != "manual_review" || o.Reason != "pending_slot_cursor_mismatch" {
		t.Fatalf("divergence not blocked %+v", o)
	}
	due, e := f.db.DueCronJobs(ctx, *f.now, 64)
	if e != nil || len(due) != 0 {
		t.Fatalf("manual still occupies due capacity %v %v", due, e)
	}
}
func TestCronAdmissionManualAuditFailureRollsBack(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	expr, _ := ParseCron(j.CronExpr)
	a, _, e := f.svc.claimCron(ctx, j, expr, *f.now)
	if e != nil || a == nil {
		t.Fatal(e)
	}
	f.advance(24 * time.Hour)
	tickSQL(t, f, `CREATE TRIGGER manual_fault BEFORE INSERT ON audit_log WHEN NEW.kind='cron_manual_review' BEGIN SELECT RAISE(ABORT,'manual audit failed'); END`)
	if _, e = f.svc.TickCron(ctx); e == nil {
		t.Fatal("missing manual audit failure")
	}
	if slotState(t, f, j).State != "claimed" {
		t.Fatal("manual state committed without audit")
	}
	tickSQL(t, f, `DROP TRIGGER manual_fault`)
	if _, e = f.svc.TickCron(ctx); e != nil {
		t.Fatal(e)
	}
	if slotState(t, f, j).State != "manual_review" || tickCount(t, f, `SELECT count(*) FROM audit_log WHERE kind='cron_manual_review'`) != "1" {
		t.Fatal("manual retry did not commit once")
	}
}

func TestCronAdmissionLegacyEvidenceMismatchIsManual(t *testing.T) {
	for _, kind := range []string{"missing_command", "missing_e01", "hash", "target", "type", "payload", "risk", "dryrun", "tenant", "actor"} {
		t.Run(kind, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			j := tickJob(t, f)
			tickSQL(t, f, `UPDATE cron_job_versions SET legacy_origin=1`)
			key := cronKey(j)
			req := SubmitRequest{Tenant: j.Tenant, Actor: j.Actor, Operation: "cron.fire", Key: key, Target: j.Target, CommandType: j.CommandType, Payload: j.Payload, RiskClass: j.RiskClass, ParamsFingerprint: key}
			if kind == "tenant" {
				req.Tenant = "other"
			}
			if kind == "actor" {
				req.Actor = "other"
			}
			if _, e := f.svc.Submit(ctx, req); e != nil {
				t.Fatal(e)
			}
			switch kind {
			case "missing_command":
				tickSQL(t, f, `UPDATE idempotency_keys SET command_id='missing'`)
			case "missing_e01":
				tickSQL(t, f, `DELETE FROM command_events WHERE edge_id='E01'`)
			case "hash":
				tickSQL(t, f, `UPDATE idempotency_keys SET params_hash='wrong'`)
			case "target":
				tickSQL(t, f, `UPDATE commands SET target='other'`)
			case "type":
				tickSQL(t, f, `UPDATE commands SET command_type=204`)
			case "payload":
				tickSQL(t, f, `UPDATE commands SET payload='{"type":203,"other":true}'`)
			case "risk":
				tickSQL(t, f, `UPDATE commands SET risk_class='L1'`)
			case "dryrun":
				tickSQL(t, f, `UPDATE commands SET dry_run=1`)
			}
			f.advance(25 * time.Hour)
			before := tickCount(t, f, `SELECT count(*) FROM commands`)
			ids, e := f.svc.TickCron(ctx)
			o := slotState(t, f, j)
			if e != nil || len(ids) != 0 || o.State != "manual_review" || !tickSnapshot(t, f, j.JobID).NextFireAt.Equal(j.NextFireAt) || tickCount(t, f, `SELECT count(*) FROM commands`) != before {
				t.Fatalf("unsafe legacy inference %+v %v %v", o, ids, e)
			}
		})
	}
}

func TestCronAdmissionNoCancellationOfCommittedCommand(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	ids, e := f.svc.TickCron(ctx)
	if e != nil || len(ids) != 1 {
		t.Fatal(e)
	}
	if e = f.svc.SetCronJobEnabled(ctx, j.JobID, false, "test"); e != nil {
		t.Fatal(e)
	}
	if e = f.svc.DeleteCronJob(ctx, j.JobID, "test"); e != nil {
		t.Fatal(e)
	}
	cmd, ok, e := f.db.GetCommand(ctx, ids[0])
	if e != nil || !ok || cmd.State != "queued" || slotState(t, f, j).State != "committed" {
		t.Fatalf("admin mutation reversed admission %+v %v", cmd, e)
	}
}

func TestCronAdmissionNewJobRecoveryClockStartsAtFirstAttempt(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	f.advance(25 * time.Hour)
	ids, e := f.svc.TickCron(ctx)
	o := slotState(t, f, j)
	if e != nil || len(ids) != 1 || o.State != "committed" || o.CreatedMS != f.now.UnixMilli() {
		t.Fatalf("new first attempt incorrectly expired %+v %v %v", o, ids, e)
	}
}

func TestCronAdmissionTerminalEvidenceSurvivesSameIDRecreation(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	j := tickJob(t, f)
	ids, e := f.svc.TickCron(ctx)
	if e != nil || len(ids) != 1 {
		t.Fatal(e)
	}
	if e = f.svc.DeleteCronJob(ctx, j.JobID, "test"); e != nil {
		t.Fatal(e)
	}
	if e = f.db.InsertCronJobTx(ctx, nil, j); e != nil {
		t.Fatal(e)
	}
	replay, e := f.svc.TickCron(ctx)
	if e != nil || len(replay) != 1 || replay[0] != ids[0] || tickCount(t, f, `SELECT count(*) FROM commands`) != "1" {
		t.Fatalf("terminal identity reopened %v %v", replay, e)
	}
}
