package api

import (
	"context"
	"encoding/json"
	"net/http"
	"testing"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// Synthetic SQLite records exercise defensive reads of a contradictory stored
// projection. No production record or callback destination is touched.
func TestLocalSendEvidenceStoredProjection(t *testing.T) {
	cases := []struct {
		name   string
		mutate func(map[string]any)
		want   bool
	}{
		{"consistent", func(p map[string]any) {}, true},
		{"wrong_kind", func(p map[string]any) { p["type"] = "other_result" }, false},
		{"failed_terminal", func(p map[string]any) { p["finalState"] = "failed" }, false},
		{"preview", func(p map[string]any) { p["dryRun"] = true }, false},
		{"failed_targets", func(p map[string]any) { p["failList"] = []string{"synthetic-target"} }, false},
		{"malformed_targets", func(p map[string]any) { p["failList"] = "none" }, false},
		{"missing_targets", func(p map[string]any) { delete(p, "failList") }, false},
		{"wrong_command_id", func(p map[string]any) { p["commandId"] = "synthetic-other-command" }, false},
		{"wrong_command_type", func(p map[string]any) { p["commandType"] = 503 }, false},
		{"failure_code", func(p map[string]any) { p["errorCode"] = 201102 }, false},
		{"unsupported_delivery", func(p map[string]any) { p["recipientDelivery"] = "DELIVERED" }, false},
		{"partial_qualification", func(p map[string]any) { delete(p, "recipientDelivery") }, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			f := newOpenAPIFixture(t)
			ctx := context.Background()
			res, err := f.api.Pipeline.Submit(ctx, scheduler.SubmitRequest{Target: "v1:" + f.robot, CommandType: 203, RiskClass: scheduler.RiskL0, Payload: `{"type":203,"targetRoom":"synthetic-room","receivedContent":"synthetic-body"}`})
			if err != nil {
				t.Fatal(err)
			}
			if err := f.api.Pipeline.MarkDispatched(ctx, res.CommandID, 1, 1, wire.NewUUID()); err != nil {
				t.Fatal(err)
			}
			_, err = f.api.Pipeline.HandleResult(ctx, res.CommandID, &wire.ExecResult{Type: 203, ErrorCode: 0, MetaJSON: `{"executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN"}`})
			if err != nil {
				t.Fatal(err)
			}
			items, err := f.db.OutboxByCommand(ctx, res.CommandID)
			if err != nil || len(items) != 1 {
				t.Fatalf("outbox: %v", err)
			}
			var p map[string]any
			if err := json.Unmarshal([]byte(items[0].Payload), &p); err != nil {
				t.Fatal(err)
			}
			tc.mutate(p)
			data, err := json.Marshal(p)
			if err != nil {
				t.Fatal(err)
			}
			tx, err := f.db.Tx(ctx)
			if err != nil {
				t.Fatal(err)
			}
			defer tx.Rollback()
			if _, err := tx.ExecContext(ctx, `UPDATE outbox SET payload=? WHERE id=?`, string(data), items[0].ID); err != nil {
				t.Fatal(err)
			}
			if err := tx.Commit(); err != nil {
				t.Fatal(err)
			}
			status, env := f.get(t, res.CommandID)
			if status != http.StatusOK {
				t.Fatalf("HTTP %d", status)
			}
			assertEvidenceProjection(t, dataMap(t, env), tc.want)
			items[0].Payload = string(data)
			var callback map[string]any
			if err := json.Unmarshal((&OutboxWorker{db: f.db}).compatExecResultBody(ctx, items[0]), &callback); err != nil {
				t.Fatal(err)
			}
			assertEvidenceProjection(t, callback, tc.want)
		})
	}
}

func TestLocalSendEvidenceCallbackLookupFailure(t *testing.T) {
	for _, name := range []string{"missing_command", "closed_database"} {
		t.Run(name, func(t *testing.T) {
			f := newOpenAPIFixture(t)
			if name == "closed_database" {
				if err := f.db.Close(); err != nil {
					t.Fatal(err)
				}
			}
			it := sqlite.OutboxItem{CommandID: "synthetic-command", Payload: `{"type":"exec_result","commandId":"synthetic-command","commandType":203,"errorCode":0,"failList":[],"finalState":"succeeded","dryRun":false,"executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN","rawMsg":"synthetic-legacy-result"}`}
			var got map[string]any
			if err := json.Unmarshal((&OutboxWorker{db: f.db}).compatExecResultBody(context.Background(), it), &got); err != nil {
				t.Fatal(err)
			}
			assertEvidenceProjection(t, got, false)
			if got["errorCode"] != float64(0) || got["rawMsg"] != "synthetic-legacy-result" {
				t.Fatal("legacy result changed")
			}
		})
	}
}
