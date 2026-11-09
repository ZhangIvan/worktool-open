package scheduler

import (
	"context"
	"encoding/json"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// Direct production projection only: JSON decode -> outboxEffect -> temporary
// SQLite. No service, gateway, session, allocator, credentials, socket or worker.
func TestDeviceDryRun203OutboxProjectionNoSocket(t *testing.T) {
	cases := []struct {
		name, meta                      string
		cmdType, resultType             int
		serverDry, wantClaim, wantLocal bool
	}{
		{"device_preview", `{"dispatchId":"private-marker","deviceDryRun":true}`, 203, 203, false, true, false},
		{"local_conflict", `{"deviceDryRun":true,"executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN"}`, 203, 203, false, true, false},
		{"server_preview_independent", `{"deviceDryRun":true}`, 203, 203, true, true, false},
		{"legacy_absent", ``, 203, 203, false, false, false},
		{"legacy_local", `{"executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN"}`, 203, 203, false, false, true},
		{"false_conflict", `{"deviceDryRun":false,"executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN"}`, 203, 203, false, false, false},
		{"null_conflict", `{"deviceDryRun":null,"executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN"}`, 203, 203, false, false, false},
		{"string_conflict", `{"deviceDryRun":"true","executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN"}`, 203, 203, false, false, false},
		{"number", `{"deviceDryRun":1}`, 203, 203, false, false, false},
		{"nested_only", `{"nested":{"deviceDryRun":true}}`, 203, 203, false, false, false},
		{"duplicate", `{"deviceDryRun":false,"deviceDryRun":true}`, 203, 203, false, false, false},
		{"escaped_duplicate", `{"deviceDryRun":true,"device\u0044ryRun":true}`, 203, 203, false, false, false},
		{"unknown_duplicate", `{"deviceDryRun":true,"x":1,"x":2}`, 203, 203, false, false, false},
		{"trailing", `{"deviceDryRun":true} {}`, 203, 203, false, false, false},
		{"malformed", `{"deviceDryRun":true`, 203, 203, false, false, false},
		{"array", `[{"deviceDryRun":true}]`, 203, 203, false, false, false},
		{"oversize", `{"deviceDryRun":true,"private":"` + strings.Repeat("x", 64*1024) + `"}`, 203, 203, false, false, false},
		{"other_command", `{"deviceDryRun":true}`, 503, 503, false, false, false},
		{"mismatched_type", `{"deviceDryRun":true}`, 203, 503, false, false, false},
		{"zero_type", `{"deviceDryRun":true}`, 203, 0, false, false, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			ctx := context.Background()
			now := time.Unix(1800000000, 0).UTC()
			db, err := sqlite.Open(filepath.Join(t.TempDir(), "synthetic.db"))
			if err != nil {
				t.Fatal(err)
			}
			defer db.Close()
			cmd := sqlite.Command{CommandID: "synthetic-preview", Target: "synthetic-only", CommandType: tc.cmdType, Payload: `{"private":"original-body-marker"}`, State: "succeeded", RiskClass: "L0", DryRun: tc.serverDry, CreatedAt: now}
			if err := db.InsertCommand(ctx, nil, cmd); err != nil {
				t.Fatal(err)
			}
			data, _ := json.Marshal(map[string]any{"type": tc.resultType, "errorCode": 0, "metaJson": tc.meta})
			result, err := wire.DecodeExecResult(data)
			if err != nil {
				t.Fatal(err)
			}
			tx, err := db.Tx(ctx)
			if err != nil {
				t.Fatal(err)
			}
			defer tx.Rollback()
			if err := outboxEffect(db, &cmd, result, statemachine.Edge{To: "succeeded"}, now)(tx); err != nil {
				t.Fatal(err)
			}
			if err := tx.Commit(); err != nil {
				t.Fatal(err)
			}
			rows, err := db.OutboxByCommand(ctx, cmd.CommandID)
			if err != nil || len(rows) != 1 {
				t.Fatalf("outbox %d %v", len(rows), err)
			}
			var p map[string]any
			if err := json.Unmarshal([]byte(rows[0].Payload), &p); err != nil {
				t.Fatal(err)
			}
			value, present := p["deviceDryRun"]
			if present != tc.wantClaim || (present && value != true) {
				t.Errorf("deviceDryRun=%v present=%v want=%v", value, present, tc.wantClaim)
			}
			if (p["executionEvidence"] == "LOCAL_SENT") != tc.wantLocal {
				t.Errorf("local evidence=%v want=%v", p["executionEvidence"], tc.wantLocal)
			}
			if !tc.wantLocal {
				if _, ok := p["recipientDelivery"]; ok {
					t.Error("recipient qualification escaped")
				}
			}
			if p["dryRun"] != tc.serverDry || p["finalState"] != "succeeded" || p["errorCode"] != float64(0) {
				t.Errorf("legacy result changed: %v", p)
			}
			for _, key := range []string{"metaJson", "dispatchId", "private", "receivedContent", "payload"} {
				if _, ok := p[key]; ok {
					t.Errorf("unallowlisted key %s", key)
				}
			}
			if strings.Contains(rows[0].Payload, "private-marker") || strings.Contains(rows[0].Payload, "original-body-marker") {
				t.Error("private metadata/body copied")
			}
			stored, ok, err := db.GetCommand(ctx, cmd.CommandID)
			if err != nil || !ok || stored.DryRun != tc.serverDry || stored.State != "succeeded" {
				t.Error("command state or server dry-run changed")
			}
		})
	}
}
