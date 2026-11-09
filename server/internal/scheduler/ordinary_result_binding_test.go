package scheduler

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"reflect"
	"testing"
	"time"

	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

func TestOrdinaryFriendListObservationReceiptNoSocket(t *testing.T) {
	ctx := context.Background()
	db, err := sqlite.OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = db.Close() })
	svc := New(db, statemachine.Default())
	now := time.Unix(1800000000, 0)
	svc.Now = func() time.Time { return now }
	const id, target = "synthetic-friends", "synthetic-device"
	if err := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: target, CommandType: 502,
		Payload: `{"type":502}`, State: "running", CreatedAt: now}); err != nil {
		t.Fatal(err)
	}
	const raw = `[{"type":502,"nameList":["same","same","later"]}]`
	result, err := wire.DecodeExecResult(json.RawMessage(`{"type":502,"errorCode":0,"rawMsg":` + fmt.Sprintf("%q", raw) + `}`))
	if err != nil {
		t.Fatal(err)
	}
	if state, err := svc.HandleResultFromTarget(ctx, target, id, result); err != nil || state != "succeeded" {
		t.Fatalf("result state=%q err=%v", state, err)
	}
	rows, err := db.OutboxByCommand(ctx, id)
	if err != nil || len(rows) != 1 || rows[0].Kind != "exec_result" {
		t.Fatalf("outbox rows=%v err=%v", rows, err)
	}
	var payload map[string]any
	if err := json.Unmarshal([]byte(rows[0].Payload), &payload); err != nil {
		t.Fatal(err)
	}
	if payload["rawMsg"] != raw || payload["commandId"] != id || payload["commandType"] != float64(502) ||
		payload["dryRun"] != false || payload["errorCode"] != float64(0) || payload["finalState"] != "succeeded" {
		t.Fatalf("unexpected receipt payload: %v", payload)
	}
}

// Direct ordinary business-module test. No transport, authentication, signing,
// canonicalization, Submit, credentials, or existing session fixtures execute.
func TestOrdinaryResultTypeBinding(t *testing.T) {
	t.Run("legacy_shapes", func(t *testing.T) {
		for _, tc := range []struct {
			name, raw      string
			acceptedByWire bool
		}{
			{"minimal", `{"type":203,"errorCode":0}`, true},
			{"legacy_fields", `{"type":203,"errorCode":0,"runTime":"2026-11-08 00:00:00","timeCost":1,"metaJson":"","successList":[],"failList":[],"rawMsg":"{\"messageId\":\"synthetic-inner\"}","messageId":"synthetic-outer"}`, true},
			{"missing_type_internal_only", `{"errorCode":0}`, false},
			{"zero_type_internal_only", `{"type":0,"errorCode":0}`, false},
			{"null_type_internal_only", `{"type":null,"errorCode":0}`, false},
		} {
			t.Run(tc.name, func(t *testing.T) {
				ctx := context.Background()
				db, err := sqlite.Open(filepath.Join(t.TempDir(), "synthetic.db"))
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = db.Close() })
				now := time.Date(2026, 11, 8, 0, 0, 0, 0, time.UTC)
				svc := New(db, statemachine.Default())
				svc.Now = func() time.Time { return now }
				if err := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "synthetic", Target: "public-synthetic-device", CommandType: 203, Payload: `{"type":203}`, State: "running", CreatedAt: now}); err != nil {
					t.Fatal(err)
				}
				if got := wire.IsExecResult(json.RawMessage(tc.raw)); got != tc.acceptedByWire {
					t.Fatalf("wire accepted=%v", got)
				}
				r, err := wire.DecodeExecResult(json.RawMessage(tc.raw))
				if err != nil {
					t.Fatal(err)
				}
				if state, err := svc.HandleResult(ctx, "synthetic", r); err != nil || state != "succeeded" {
					t.Fatalf("legacy/internal behavior changed: state=%s err=%v", state, err)
				}
			})
		}
	})
	for _, initial := range []string{"queued", "dispatched", "acked", "running", "execution_unknown", "succeeded", "failed", "cancelled"} {
		for _, code := range []int{0, 201011} {
			t.Run(fmt.Sprintf("%s/code_%d", initial, code), func(t *testing.T) {
				ctx := context.Background()
				db, err := sqlite.Open(filepath.Join(t.TempDir(), "synthetic.db"))
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = db.Close() })
				now := time.Date(2026, 11, 8, 0, 0, 0, 0, time.UTC)
				svc := New(db, statemachine.Default())
				svc.Now = func() time.Time { return now }
				id := "public-synthetic-command"
				err = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: "public-synthetic-device", CommandType: 203, Payload: `{"type":203,"messageId":"public-parent"}`, State: initial, CreatedAt: now})
				if err != nil {
					t.Fatal(err)
				}
				wrong, err := wire.DecodeExecResult(json.RawMessage(fmt.Sprintf(`{"type":204,"errorCode":%d,"rawMsg":"public-synthetic-result","errorReason":"public-synthetic-reason","metaJson":"public-synthetic-meta"}`, code)))
				if err != nil {
					t.Fatal(err)
				}
				if state, err := svc.HandleResult(ctx, id, wrong); err == nil || err.Error() != "scheduler: result command type mismatch" || state != "" {
					t.Errorf("mismatch must return constant payload-free error and empty state: state=%s err=%v", state, err)
				}
				cmd, ok, err := db.GetCommand(ctx, id)
				if err != nil || !ok || cmd.State != initial {
					t.Errorf("command changed: %+v found=%v err=%v", cmd, ok, err)
				}
				rows, err := db.QueryDump(ctx, `SELECT count(*) FROM command_events WHERE command_id=?`, id)
				if err != nil || len(rows) != 1 || rows[0][0] != "0" {
					t.Errorf("unexpected events: %v err=%v", rows, err)
				}
				// QueryRetention is nil in this fixture. These assertions cover the
				// rejected receipt transaction, not pre-transaction expiry maintenance.
				audit, err := db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE subject=?`, id)
				if err != nil || len(audit) != 1 || audit[0][0] != "0" {
					t.Errorf("unexpected receipt audit: %v err=%v", audit, err)
				}
				out, err := db.OutboxByCommand(ctx, id)
				if err != nil || len(out) != 0 {
					t.Errorf("unexpected outbox rows=%d err=%v", len(out), err)
				}
				good, err := wire.DecodeExecResult(json.RawMessage(fmt.Sprintf(`{"type":203,"errorCode":%d,"rawMsg":"public-synthetic-result"}`, code)))
				if err != nil {
					t.Fatal(err)
				}
				want := "succeeded"
				wantOutbox := 1
				if code != 0 {
					want = "failed"
				}
				if initial == "queued" || initial == "succeeded" || initial == "failed" || initial == "cancelled" {
					want, wantOutbox = initial, 0
				}
				var firstCounts [][]string
				for i := 0; i < 2; i++ {
					state, err := svc.HandleResult(ctx, id, good)
					validErr := err == nil
					if initial == "queued" {
						validErr = errors.Is(err, ErrOrphanResult)
					}
					if !validErr || state != want {
						t.Fatalf("matching result/replay state=%s err=%v", state, err)
					}
					counts, err := db.QueryDump(ctx, `SELECT (SELECT count(*) FROM command_events WHERE command_id=?), (SELECT count(*) FROM audit_log WHERE subject=?), (SELECT count(*) FROM outbox WHERE command_id=?)`, id, id, id)
					if err != nil {
						t.Fatal(err)
					}
					if i == 0 {
						firstCounts = counts
					} else if !reflect.DeepEqual(firstCounts, counts) {
						t.Fatalf("replay changed receipt/event/audit counts: before=%v after=%v", firstCounts, counts)
					}
					if wantOutbox == 0 && !reflect.DeepEqual(counts, [][]string{{"0", "0", "0"}}) {
						t.Fatalf("queued/terminal replay wrote receipt records: %v", counts)
					}
				}
				out, err = db.OutboxByCommand(ctx, id)
				if err != nil || len(out) != wantOutbox {
					t.Fatalf("matching result/replay outbox rows=%d err=%v", len(out), err)
				}
				cmd, ok, err = db.GetCommand(ctx, id)
				if err != nil || !ok || cmd.State != want {
					t.Fatalf("stored matching/replay state=%s want=%s err=%v", cmd.State, want, err)
				}
			})
		}
	}
}
