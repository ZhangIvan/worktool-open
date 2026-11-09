package api

import (
	"context"
	"encoding/json"
	"path/filepath"
	"reflect"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

// Exercises the actual compatibility body method, not a replacement helper.
// Every database is a new temporary file with fixed synthetic command data.
// No constructor, worker loop, delivery, HTTP, credentials, UUID or signing.
func TestReviewerDeviceDryRun203CompatBodyNoSocket(t *testing.T) {
	cases := []struct {
		name                 string
		flag                 any
		hasFlag, local       bool
		mode                 string
		patch                map[string]any
		commandType          int
		commandState         string
		serverDry, omitRaw   bool
		wantClaim, wantLocal bool
	}{
		{name: "strict_true", flag: true, hasFlag: true, wantClaim: true},
		{name: "true_local_conflict", flag: true, hasFlag: true, local: true, wantClaim: true},
		{name: "false_local_conflict", flag: false, hasFlag: true, local: true},
		{name: "null_local_conflict", hasFlag: true, local: true},
		{name: "string_local_conflict", flag: "true", hasFlag: true, local: true},
		{name: "number_local_conflict", flag: float64(1), hasFlag: true, local: true},
		{name: "array_local_conflict", flag: []any{}, hasFlag: true, local: true},
		{name: "object_local_conflict", flag: map[string]any{}, hasFlag: true, local: true},
		{name: "wrong_payload_identity", flag: true, hasFlag: true, patch: map[string]any{"commandId": "synthetic-other"}},
		{name: "wrong_payload_type", flag: true, hasFlag: true, patch: map[string]any{"commandType": float64(503)}},
		{name: "wrong_stored_type", flag: true, hasFlag: true, commandType: 503},
		{name: "wrong_final_state", flag: true, hasFlag: true, patch: map[string]any{"finalState": "failed"}},
		{name: "wrong_server_mode", flag: true, hasFlag: true, patch: map[string]any{"dryRun": true}},
		{name: "failed_claim_preserved", flag: true, hasFlag: true, commandState: "failed", patch: map[string]any{"finalState": "failed", "errorCode": float64(201101)}, wantClaim: true},
		{name: "server_mode_independent", flag: true, hasFlag: true, serverDry: true, patch: map[string]any{"dryRun": true}, wantClaim: true},
		{name: "missing_command", flag: true, hasFlag: true, local: true, mode: "missing"},
		{name: "closed_database", flag: true, hasFlag: true, local: true, mode: "closed"},
		// Nil DB has the legacy precondition that rawMsg already exists; the
		// commandPayload fallback requires a DB. Do not change that contract here.
		{name: "nil_database_with_raw", flag: true, hasFlag: true, local: true, mode: "nil"},
		{name: "legacy_no_claim"},
		{name: "legacy_local", local: true, wantLocal: true},
		{name: "claim_raw_fallback", flag: true, hasFlag: true, omitRaw: true, wantClaim: true},
		{name: "explicit_empty_raw_preserved", flag: true, hasFlag: true, patch: map[string]any{"rawMsg": ""}, wantClaim: true},
		{name: "closed_database_raw_fallback", flag: true, hasFlag: true, mode: "closed", omitRaw: true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			ctx := context.Background()
			cmd := sqlite.Command{
				CommandID: "synthetic-reviewer-preview", Target: "synthetic-reviewer-only",
				CommandType: 203, State: "succeeded", RiskClass: "L0",
				Payload: `{"source":"synthetic-command-body"}`, CreatedAt: time.Unix(1800000000, 0).UTC(),
				DryRun: tc.serverDry,
			}
			if tc.commandType != 0 {
				cmd.CommandType = tc.commandType
			}
			if tc.commandState != "" {
				cmd.State = tc.commandState
			}
			var db *sqlite.DB
			if tc.mode != "nil" {
				var err error
				db, err = sqlite.Open(filepath.Join(t.TempDir(), "reviewer-synthetic.db"))
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = db.Close() })
				if tc.mode != "missing" {
					if err := db.InsertCommand(ctx, nil, cmd); err != nil {
						t.Fatal(err)
					}
				}
				if tc.mode == "closed" {
					if err := db.Close(); err != nil {
						t.Fatal(err)
					}
				}
			}
			payload := map[string]any{
				"type": "exec_result", "commandId": cmd.CommandID, "commandType": float64(203),
				"finalState": "succeeded", "dryRun": false, "errorCode": float64(0),
				"errorReason": "synthetic-legacy-reason", "timeCost": float64(12),
				"successList": []any{"synthetic-target"}, "failList": nil,
				"at": float64(1800000000000), "rawMsg": "synthetic-device-body",
			}
			if tc.hasFlag {
				payload["deviceDryRun"] = tc.flag
			}
			if tc.local {
				payload["executionEvidence"] = "LOCAL_SENT"
				payload["recipientDelivery"] = "UNKNOWN"
			}
			for key, value := range tc.patch {
				payload[key] = value
			}
			if tc.omitRaw {
				delete(payload, "rawMsg")
			}
			raw, err := json.Marshal(payload)
			if err != nil {
				t.Fatal(err)
			}
			item := sqlite.OutboxItem{CommandID: cmd.CommandID, Kind: "exec_result", Payload: string(raw)}
			before := item.Payload
			body := (&OutboxWorker{db: db}).compatExecResultBody(ctx, item)
			var got map[string]any
			if err := json.Unmarshal(body, &got); err != nil {
				t.Fatal(err)
			}
			claim, present := got["deviceDryRun"]
			if present != tc.wantClaim || (present && claim != true) {
				t.Errorf("claim=%v present=%v want=%v", claim, present, tc.wantClaim)
			}
			for key, value := range map[string]any{"executionEvidence": "LOCAL_SENT", "recipientDelivery": "UNKNOWN"} {
				actual, exists := got[key]
				if exists != tc.wantLocal || (exists && actual != value) {
					t.Errorf("%s=%v present=%v wantLocal=%v", key, actual, exists, tc.wantLocal)
				}
			}
			if got["kind"] != "exec_result" || got["type"] != payload["commandType"] ||
				got["messageId"] != cmd.CommandID || got["runTime"] != payload["at"] {
				t.Errorf("compatibility aliases changed: %v", got)
			}
			for _, key := range []string{"commandId", "commandType", "finalState", "dryRun", "errorCode", "errorReason", "timeCost", "successList", "failList", "at"} {
				if !reflect.DeepEqual(got[key], payload[key]) {
					t.Errorf("legacy field %s changed: %v -> %v", key, payload[key], got[key])
				}
			}
			wantRaw, hasRaw := payload["rawMsg"]
			if tc.omitRaw && tc.mode != "closed" {
				wantRaw, hasRaw = cmd.Payload, true
			}
			actualRaw, gotRaw := got["rawMsg"]
			if gotRaw != hasRaw || !reflect.DeepEqual(actualRaw, wantRaw) {
				t.Errorf("rawMsg=%v present=%v want=%v present=%v", actualRaw, gotRaw, wantRaw, hasRaw)
			}
			if item.Payload != before {
				t.Error("source outbox payload changed")
			}
			if tc.mode != "nil" && tc.mode != "closed" {
				rows, err := db.QueryDump(ctx, "SELECT count(*) FROM outbox")
				if err != nil || len(rows) != 1 || rows[0][0] != "0" {
					t.Errorf("body projection enqueued work: %v %v", rows, err)
				}
			}
		})
	}
}
