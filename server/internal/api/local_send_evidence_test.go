package api

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/admin"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/wire"
)

// This synthetic payload is exported by the actual Android DeviceSessionLoop test.
// The UI and journal adapters in that test are doubles, not a real device.
func TestLocalSendEvidenceProjection(t *testing.T) {
	raw, err := os.ReadFile("testdata/qualified-203-result-payload.json")
	if err != nil {
		t.Fatal(err)
	}
	var frames []json.RawMessage
	if err := json.Unmarshal(raw, &frames); err != nil || len(frames) != 1 {
		t.Fatalf("fixture: %v", err)
	}
	base, err := wire.DecodeExecResult(frames[0])
	if err != nil {
		t.Fatal(err)
	}
	valid := base.MetaJSON
	cases := []struct {
		name, meta                    string
		commandType, resultType, code int
		dry, want                     bool
	}{
		{"actual_android_payload", valid, 203, 203, 0, false, true},
		{"extra_private_metadata_not_projected", `{"executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN","private":"synthetic-private-marker","nested":{"recipientDelivery":"DELIVERED"}}`, 203, 203, 0, false, true},
		{"legacy_absent", "", 203, 203, 0, false, false},
		{"legacy_unrelated", `{"dispatchId":"synthetic-id"}`, 203, 203, 0, false, false},
		{"malformed", `{"executionEvidence":`, 203, 203, 0, false, false},
		{"partial", `{"executionEvidence":"LOCAL_SENT"}`, 203, 203, 0, false, false},
		{"device_preview", `{"executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN","deviceDryRun":true}`, 203, 203, 0, false, false},
		{"ambiguous_preview_flag", `{"executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN","deviceDryRun":false}`, 203, 203, 0, false, false},
		{"contradictory_fail_list", valid, 203, 203, 0, false, false},
		{"delivery_not_supported", `{"executionEvidence":"LOCAL_SENT","recipientDelivery":"DELIVERED"}`, 203, 203, 0, false, false},
		{"wrong_type", `{"executionEvidence":true,"recipientDelivery":"UNKNOWN"}`, 203, 203, 0, false, false},
		{"duplicate", `{"executionEvidence":"UNKNOWN","executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN"}`, 203, 203, 0, false, false},
		{"escaped_duplicate", `{"executionEvidence":"LOCAL_SENT","recipientDelivery":"DELIVERED","recipient\u0044elivery":"UNKNOWN"}`, 203, 203, 0, false, false},
		{"trailing_value", valid + ` {}`, 203, 203, 0, false, false},
		{"array", `[` + valid + `]`, 203, 203, 0, false, false},
		{"oversize", `{"executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN","padding":"` + strings.Repeat("x", 65536) + `"}`, 203, 203, 0, false, false},
		{"other_command", valid, 503, 203, 0, false, false},
		{"other_result", valid, 203, 503, 0, false, false},
		{"failure", valid, 203, 203, 201102, false, false},
		{"dry_run", valid, 203, 203, 0, true, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			f := newOpenAPIFixture(t)
			ctx := context.Background()
			res, err := f.api.Pipeline.Submit(ctx, scheduler.SubmitRequest{
				Target: "v1:" + f.robot, CommandType: tc.commandType, RiskClass: scheduler.RiskL0,
				Payload: fmt.Sprintf(`{"type":%d,"targetRoom":"synthetic-room","receivedContent":"synthetic-body"}`, tc.commandType), DryRun: tc.dry,
			})
			if err != nil {
				t.Fatal(err)
			}
			if err := f.api.Pipeline.MarkDispatched(ctx, res.CommandID, 1, 1, wire.NewUUID()); err != nil {
				t.Fatal(err)
			}
			r := *base
			r.MetaJSON = tc.meta
			r.Type = tc.resultType
			r.ErrorCode = tc.code
			if tc.name == "contradictory_fail_list" {
				r.FailList = []string{"synthetic-failed-target"}
			}
			state, err := f.api.Pipeline.HandleResult(ctx, res.CommandID, &r)
			if err != nil {
				t.Fatal(err)
			}
			wantState := "succeeded"
			if tc.code != 0 {
				wantState = "failed"
			}
			if state != wantState {
				t.Fatalf("legacy state changed: %s", state)
			}
			items, err := f.db.OutboxByCommand(ctx, res.CommandID)
			if err != nil || len(items) != 1 {
				t.Fatalf("outbox: %d %v", len(items), err)
			}
			var stored map[string]any
			if err := json.Unmarshal([]byte(items[0].Payload), &stored); err != nil {
				t.Fatal(err)
			}
			assertEvidenceProjection(t, stored, tc.want)
			if strings.Contains(items[0].Payload, "synthetic-private-marker") || stored["metaJson"] != nil || stored["dispatchId"] != nil {
				t.Fatal("arbitrary metadata escaped")
			}
			status, env := f.get(t, res.CommandID)
			if status != http.StatusOK {
				t.Fatalf("OpenAPI HTTP %d", status)
			}
			assertEvidenceProjection(t, dataMap(t, env), tc.want)
			// Exercise the real admin detail route, not a fabricated outbox DTO.
			adm := admin.New(admin.Deps{DB: f.db, Pipeline: f.api.Pipeline, Now: func() time.Time { return *f.now }})
			token, err := adm.IssueAdminToken(ctx)
			if err != nil {
				t.Fatal(err)
			}
			mux := http.NewServeMux()
			adm.Register(mux)
			req := httptest.NewRequest(http.MethodGet, "/api/v1/admin/commands/"+res.CommandID, nil)
			req.Header.Set("Authorization", "Bearer "+token)
			recorder := httptest.NewRecorder()
			mux.ServeHTTP(recorder, req)
			if recorder.Code != http.StatusOK {
				t.Fatalf("admin HTTP %d", recorder.Code)
			}
			var detail struct {
				Results []struct {
					Kind    string         `json:"kind"`
					Payload map[string]any `json:"payload"`
				} `json:"results"`
			}
			if err := json.Unmarshal(recorder.Body.Bytes(), &detail); err != nil || len(detail.Results) != 1 || detail.Results[0].Kind != "exec_result" {
				t.Fatalf("admin results: %v", err)
			}
			assertEvidenceProjection(t, detail.Results[0].Payload, tc.want)
			var callback map[string]any
			if err := json.Unmarshal((&OutboxWorker{db: f.db}).compatExecResultBody(ctx, items[0]), &callback); err != nil {
				t.Fatal(err)
			}
			assertEvidenceProjection(t, callback, tc.want)
			// A terminal replay cannot upgrade or overwrite the original observation.
			r.MetaJSON = valid
			if _, err := f.api.Pipeline.HandleResult(ctx, res.CommandID, &r); err != nil {
				t.Fatal(err)
			}
			after, err := f.db.OutboxByCommand(ctx, res.CommandID)
			if err != nil || len(after) != 1 || after[0].Payload != items[0].Payload {
				t.Fatal("replay changed stored result")
			}
		})
	}
}

func assertEvidenceProjection(t *testing.T, data map[string]any, want bool) {
	t.Helper()
	if want {
		if data["executionEvidence"] != "LOCAL_SENT" || data["recipientDelivery"] != "UNKNOWN" {
			t.Fatalf("qualified result lost: %v", data)
		}
	} else if data["executionEvidence"] != nil || data["recipientDelivery"] != nil {
		t.Fatalf("invalid qualification accepted: %v", data)
	}
}
