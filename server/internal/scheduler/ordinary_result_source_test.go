package scheduler

import (
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"reflect"
	"testing"
	"time"
)

func sourceFixture(t *testing.T, state, target string) (*Service, *sqlite.DB) {
	t.Helper()
	db, e := sqlite.Open(filepath.Join(t.TempDir(), "synthetic.db"))
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { db.Close() })
	now := time.Date(2026, 11, 8, 0, 0, 0, 0, time.UTC)
	s := New(db, statemachine.Default())
	s.Now = func() time.Time { return now }
	e = db.InsertCommand(context.Background(), nil, sqlite.Command{CommandID: "synthetic-command-b", Target: target, CommandType: 203, Payload: `{"type":203}`, State: state, CreatedAt: now})
	if e != nil {
		t.Fatal(e)
	}
	return s, db
}

type sourceSnapshot struct {
	Command sqlite.Command
	Counts  [][]string
	Rows    [][][]string
	Samples []breakerSample
	State   BreakerState
	Opened  time.Time
	Trial   int
}

func sourceSnap(t *testing.T, s *Service, db *sqlite.DB) sourceSnapshot {
	t.Helper()
	c, ok, e := db.GetCommand(context.Background(), "synthetic-command-b")
	if e != nil || !ok {
		t.Fatal(e)
	}
	n, e := db.QueryDump(context.Background(), `SELECT (SELECT count(*) FROM command_events),(SELECT count(*) FROM outbox),(SELECT count(*) FROM audit_log)`)
	if e != nil {
		t.Fatal(e)
	}
	var rows [][][]string
	for _, table := range []string{"command_events", "outbox", "audit_log"} {
		data, err := db.QueryDump(context.Background(), "SELECT * FROM "+table+" ORDER BY id")
		if err != nil {
			t.Fatal(err)
		}
		rows = append(rows, data)
	}
	b := s.breaker
	b.mu.Lock()
	defer b.mu.Unlock()
	return sourceSnapshot{c, n, rows, append([]breakerSample(nil), b.samples...), b.state, b.openedAt, b.trialOK}
}

// QueryRetention is nil: no-result-side-effect assertions exclude independent Sweep.
func TestOrdinarySourceRejectMatrix(t *testing.T) {
	for _, state := range []string{"queued", "dispatched", "acked", "running", "execution_unknown", "succeeded", "failed", "cancelled"} {
		for _, code := range []int{0, 201011} {
			t.Run(fmt.Sprintf("%s/%d", state, code), func(t *testing.T) {
				s, db := sourceFixture(t, state, "synthetic-target-b")
				for _, tc := range []struct {
					name, source, id string
					nilResult        bool
					want             error
				}{
					{"other", "synthetic-target-a", "synthetic-command-b", false, ErrResultSourceTarget},
					{"empty", "", "synthetic-command-b", false, ErrResultSourceTarget},
					{"case", "SYNTHETIC-target-b", "synthetic-command-b", false, ErrResultSourceTarget},
					{"leading", " synthetic-target-b", "synthetic-command-b", false, ErrResultSourceTarget},
					{"trailing", "synthetic-target-b ", "synthetic-command-b", false, ErrResultSourceTarget},
					{"missing", "synthetic-target-b", "missing-command", false, ErrResultSourceTarget},
					{"empty_id", "synthetic-target-b", "", false, ErrResultSourceTarget},
					{"nil", "synthetic-target-b", "synthetic-command-b", true, ErrNilSourceResult},
				} {
					t.Run(tc.name, func(t *testing.T) {
						before := sourceSnap(t, s, db)
						// Claimed identity inside both fields cannot override explicit source.
						r := &wire.ExecResult{Type: 203, ErrorCode: code, RawMsg: `{"sourceTarget":"synthetic-target-b","deviceId":"synthetic-target-b"}`, MetaJSON: `{"sourceTarget":"synthetic-target-b","deviceId":"synthetic-target-b","dispatchId":"synthetic-command-b"}`}
						if tc.nilResult {
							r = nil
						}
						got, e := s.HandleResultFromTarget(context.Background(), tc.source, tc.id, r)
						if got != "" || !errors.Is(e, tc.want) {
							t.Fatalf("got state=%q error=%v", got, e)
						}
						if after := sourceSnap(t, s, db); !reflect.DeepEqual(before, after) {
							t.Fatalf("rejection changed snapshots: before=%+v after=%+v", before, after)
						}
					})
				}
			})
		}
	}
}
func TestOrdinarySourceAcceptReplay(t *testing.T) {
	for _, target := range []string{"synthetic-target-b", "v1:synthetic-robot-b"} {
		for _, initial := range []string{"queued", "dispatched", "acked", "running", "execution_unknown", "succeeded", "failed", "cancelled"} {
			for _, typ := range []int{0, 203} {
				for _, code := range []int{0, 201011} {
					t.Run(fmt.Sprintf("%s/%s/%d/%d", target, initial, typ, code), func(t *testing.T) {
						s, db := sourceFixture(t, initial, target)
						before := sourceSnap(t, s, db)
						want := "succeeded"
						if code != 0 {
							want = "failed"
						}
						if initial == "queued" || initial == "succeeded" || initial == "failed" || initial == "cancelled" {
							want = initial
						}
						r := &wire.ExecResult{Type: typ, ErrorCode: code, MetaJSON: `{"sourceTarget":"untrusted-different-identity"}`}
						state, e := s.HandleResultFromTarget(context.Background(), target, "synthetic-command-b", r)
						if state != want || (initial == "queued" && !errors.Is(e, ErrOrphanResult)) || (initial != "queued" && e != nil) {
							t.Fatalf("state=%s err=%v", state, e)
						}
						assertSourceFirstPersistence(t, s, db, before, initial, want, code)
						first := sourceSnap(t, s, db)
						state, e = s.HandleResultFromTarget(context.Background(), target, "synthetic-command-b", r)
						if state != want || (initial == "queued" && !errors.Is(e, ErrOrphanResult)) || (initial != "queued" && e != nil) {
							t.Fatalf("replay state=%s err=%v", state, e)
						}
						if second := sourceSnap(t, s, db); !reflect.DeepEqual(first, second) {
							t.Fatal("replay changed stored rows or breaker")
						}
					})
				}
			}
		}
	}
}
func TestOrdinarySourceBoundaries(t *testing.T) {
	t.Run("legacy_still_has_no_source", func(t *testing.T) {
		s, _ := sourceFixture(t, "running", "synthetic-target-b")
		state, e := s.HandleResult(context.Background(), "synthetic-command-b", &wire.ExecResult{Type: 0})
		if e != nil || state != "succeeded" {
			t.Fatalf("legacy state=%s err=%v", state, e)
		}
	})
	t.Run("same_target_other_command_not_protected", func(t *testing.T) {
		s, db := sourceFixture(t, "running", "synthetic-target-b")
		e := db.InsertCommand(context.Background(), nil, sqlite.Command{CommandID: "synthetic-command-a", Target: "synthetic-target-b", CommandType: 203, Payload: `{"type":203}`, State: "running", CreatedAt: s.Now()})
		if e != nil {
			t.Fatal(e)
		}
		// A result referring to B remains admissible despite payload claiming A. The
		// route guard cannot prove per-dispatch intent, tenant or pairing generation.
		state, e := s.HandleResultFromTarget(context.Background(), "synthetic-target-b", "synthetic-command-b", &wire.ExecResult{Type: 203, MetaJSON: `{"dispatchId":"synthetic-command-a","pairingGeneration":"old"}`})
		if e != nil || state != "succeeded" {
			t.Fatalf("state=%s err=%v", state, e)
		}
	})
	t.Run("explicit_type_still_bound", func(t *testing.T) {
		s, db := sourceFixture(t, "running", "synthetic-target-b")
		before := sourceSnap(t, s, db)
		state, e := s.HandleResultFromTarget(context.Background(), "synthetic-target-b", "synthetic-command-b", &wire.ExecResult{Type: 204})
		if state != "" || e == nil || e.Error() != "scheduler: result command type mismatch" {
			t.Fatalf("state=%s err=%v", state, e)
		}
		if !reflect.DeepEqual(before, sourceSnap(t, s, db)) {
			t.Fatal("wrong type changed state")
		}
	})
	t.Run("no_v1_alias_guessing", func(t *testing.T) {
		s, db := sourceFixture(t, "running", "synthetic-target-b")
		before := sourceSnap(t, s, db)
		_, e := s.HandleResultFromTarget(context.Background(), "v1:synthetic-target-b", "synthetic-command-b", &wire.ExecResult{Type: 203})
		if !errors.Is(e, ErrResultSourceTarget) {
			t.Fatal(e)
		}
		if !reflect.DeepEqual(before, sourceSnap(t, s, db)) {
			t.Fatal("alias changed state")
		}
	})
}

func TestOrdinarySourcePostSuccessReject(t *testing.T) {
	s, db := sourceFixture(t, "running", "synthetic-target-b")
	r := &wire.ExecResult{Type: 203}
	if state, e := s.HandleResultFromTarget(context.Background(), "synthetic-target-b", "synthetic-command-b", r); e != nil || state != "succeeded" {
		t.Fatalf("state=%s err=%v", state, e)
	}
	before := sourceSnap(t, s, db)
	if state, e := s.HandleResultFromTarget(context.Background(), "synthetic-target-a", "synthetic-command-b", r); state != "" || !errors.Is(e, ErrResultSourceTarget) {
		t.Fatalf("terminal leaked: state=%s err=%v", state, e)
	}
	if !reflect.DeepEqual(before, sourceSnap(t, s, db)) {
		t.Fatal("foreign replay changed state")
	}
}
func TestOrdinarySourceOutboxRollback(t *testing.T) {
	s, db := sourceFixture(t, "dispatched", "synthetic-target-b")
	_, e := db.Exec(context.Background(), `CREATE TRIGGER synthetic_outbox_abort BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT,'synthetic outbox failure'); END`)
	if e != nil {
		t.Fatal(e)
	}
	before := sourceSnap(t, s, db)
	state, e := s.HandleResultFromTarget(context.Background(), "synthetic-target-b", "synthetic-command-b", &wire.ExecResult{Type: 203})
	if e == nil {
		t.Fatal("expected synthetic outbox failure")
	}
	t.Logf("injected write failure returned state=%q, error present; callers must only use state when err=nil", state)
	if !reflect.DeepEqual(before, sourceSnap(t, s, db)) {
		t.Fatal("failed write committed result effects")
	}
}

func TestOrdinarySourceStoredEmptyID(t *testing.T) {
	s, db := sourceFixture(t, "running", "synthetic-target-b")
	ctx := context.Background()
	if e := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "", Target: "synthetic-target-b", CommandType: 203, Payload: `{"type":203}`, State: "running", CreatedAt: s.Now()}); e != nil {
		t.Fatal(e)
	}
	before := sourceSnap(t, s, db)
	emptyBefore, ok, e := db.GetCommand(ctx, "")
	if e != nil || !ok {
		t.Fatal("empty-ID fixture missing")
	}
	state, e := s.HandleResultFromTarget(ctx, "synthetic-target-b", "", &wire.ExecResult{Type: 203})
	if state != "" || !errors.Is(e, ErrResultSourceTarget) {
		t.Fatalf("state=%s err=%v", state, e)
	}
	emptyAfter, ok, e := db.GetCommand(ctx, "")
	if e != nil || !ok || !reflect.DeepEqual(emptyBefore, emptyAfter) {
		t.Fatal("empty-ID row changed")
	}
	if !reflect.DeepEqual(before, sourceSnap(t, s, db)) {
		t.Fatal("empty-ID rejection changed effects")
	}
}

func assertSourceFirstPersistence(t *testing.T, s *Service, db *sqlite.DB, before sourceSnapshot, initial, want string, code int) {
	t.Helper()
	after := sourceSnap(t, s, db)
	if after.Command.State != want {
		t.Fatalf("persisted state=%s want=%s", after.Command.State, want)
	}
	unchanged := initial == "queued" || initial == "succeeded" || initial == "failed" || initial == "cancelled"
	if unchanged {
		if !reflect.DeepEqual(before, after) {
			t.Fatalf("first queued/terminal receipt changed persisted data: before=%+v after=%+v", before, after)
		}
		if !reflect.DeepEqual(after.Counts, [][]string{{"0", "0", "0"}}) {
			t.Fatalf("queued/terminal inserted rows: %v", after.Counts)
		}
		return
	}
	if !after.Command.TerminalState.Valid || after.Command.TerminalState.String != want || !after.Command.TerminalAt.Valid || !after.Command.TerminalAt.Time.Equal(s.Now()) {
		t.Fatalf("incorrect persisted terminal fields: %+v", after.Command)
	}
	edge, event := "E10", "exec_result"
	if code != 0 {
		edge = "E11"
	}
	if initial == "execution_unknown" {
		edge, event = "E12", "reconcile_evidence"
		if code != 0 {
			edge = "E14"
		}
	}
	expectedEdges := []string{edge}
	if initial == "acked" {
		expectedEdges = []string{"E09", edge}
	}
	if initial == "dispatched" {
		expectedEdges = []string{"E05", "E09", edge}
	}
	events, e := db.Events(context.Background(), "synthetic-command-b")
	if e != nil {
		t.Fatal(e)
	}
	if len(events) != len(expectedEdges) {
		t.Fatalf("events=%+v expected edges=%v", events, expectedEdges)
	}
	for i, ev := range events {
		if ev.EdgeID != expectedEdges[i] || ev.CommandID != "synthetic-command-b" || !ev.At.Equal(s.Now()) {
			t.Fatalf("unexpected event %d: %+v", i, ev)
		}
	}
	last := events[len(events)-1]
	if last.Event != event || last.ToState != want {
		t.Fatalf("wrong terminal event: %+v", last)
	}
	wantCounts := [][]string{{fmt.Sprint(len(expectedEdges)), "1", fmt.Sprint(len(expectedEdges))}}
	if !reflect.DeepEqual(after.Counts, wantCounts) {
		t.Fatalf("persisted counts=%v want=%v", after.Counts, wantCounts)
	}
	out, e := db.OutboxByCommand(context.Background(), "synthetic-command-b")
	if e != nil {
		t.Fatal(e)
	}
	if len(out) != 1 || out[0].CommandID != "synthetic-command-b" || out[0].Kind != "exec_result" {
		t.Fatalf("incorrect outbox rows: %+v", out)
	}
	var payload map[string]any
	if e = json.Unmarshal([]byte(out[0].Payload), &payload); e != nil {
		t.Fatal(e)
	}
	for key, wantValue := range map[string]any{"type": "exec_result", "commandId": "synthetic-command-b", "commandType": float64(203), "errorCode": float64(code), "finalState": want, "dryRun": false, "at": float64(s.Now().UnixMilli()), "timeCost": float64(0), "errorReason": ""} {
		if got, ok := payload[key]; !ok || !reflect.DeepEqual(got, wantValue) {
			t.Fatalf("outbox payload[%s]=%v want=%v", key, got, wantValue)
		}
	}
}

// TestManualResolveLateEvidenceAudited（2026-11-25 审计补缺）：E15 人工裁决后到达的
// 持久结果帧只留审计、不改判——「设备离线→E17→E15→重连补报成功」须有痕迹；普通重复回执零副作用。
func TestManualResolveLateEvidenceAudited(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	id := "late-after-terminal"
	if e := f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: testTarget, CommandType: 506, Payload: `{}`, State: "execution_unknown", CreatedAt: *f.now}); e != nil {
		t.Fatal(e)
	}
	if e := f.svc.ManualResolve(ctx, id, "failed", "op-admin", "证据穷尽"); e != nil {
		t.Fatal(e)
	}
	state, e := f.svc.HandleResult(ctx, id, &wire.ExecResult{Type: 506, ErrorCode: 0})
	if e != nil || state != "failed" {
		t.Fatalf("终态后结果帧须幂等不改判: state=%s err=%v", state, e)
	}
	rows, e := f.db.QueryDump(ctx, `SELECT detail FROM audit_log WHERE kind='manual_resolve_late_evidence' AND subject=?`, id)
	if e != nil || len(rows) != 1 {
		t.Fatalf("终态后到达的结果帧须留审计 manual_resolve_late_evidence: %v %v", rows, e)
	}
}

// 普通终态的重复回执维持零副作用（audit 计数不变）——与 TestOrdinaryResultTypeBinding 口径一致。
func TestOrdinaryTerminalReplayStaysAuditNeutral(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	id := "ordinary-terminal-replay"
	if e := f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: testTarget, CommandType: 506, Payload: `{}`, State: "running", CreatedAt: *f.now}); e != nil {
		t.Fatal(e)
	}
	if _, e := f.svc.HandleResult(ctx, id, &wire.ExecResult{Type: 506, ErrorCode: 0}); e != nil {
		t.Fatal(e)
	}
	before, _ := f.db.QueryDump(ctx, `SELECT COUNT(*) FROM audit_log`)
	if _, e := f.svc.HandleResult(ctx, id, &wire.ExecResult{Type: 506, ErrorCode: 0}); e != nil {
		t.Fatal(e)
	}
	after, _ := f.db.QueryDump(ctx, `SELECT COUNT(*) FROM audit_log`)
	if len(before) == 1 && len(after) == 1 && before[0][0] != after[0][0] {
		t.Fatalf("普通终态重复回执须审计零副作用: before=%s after=%s", before[0][0], after[0][0])
	}
}
