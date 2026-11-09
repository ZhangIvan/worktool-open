package wire

import (
	"encoding/json"
	"strings"
	"testing"
)

// Strict result-JSON metadata parsing only. No frame/session/auth calls.
func TestDeviceDryRun203MetadataStrictJSONPure(t *testing.T) {
	cases := []struct {
		name, meta string
		want       bool
	}{
		{"true", `{"deviceDryRun":true}`, true},
		{"spaces", ` { "deviceDryRun" : true } `, true},
		{"escaped_key", `{"device\u0044ryRun":true}`, true},
		{"local_conflict_keeps_claim", `{"deviceDryRun":true,"executionEvidence":"LOCAL_SENT","recipientDelivery":"UNKNOWN"}`, true},
		{"absent", "", false}, {"empty", `{}`, false},
		{"false", `{"deviceDryRun":false}`, false}, {"null", `{"deviceDryRun":null}`, false},
		{"string", `{"deviceDryRun":"true"}`, false}, {"number", `{"deviceDryRun":1}`, false},
		{"object", `{"deviceDryRun":{}}`, false}, {"array_value", `{"deviceDryRun":[]}`, false},
		{"nested_only", `{"nested":{"deviceDryRun":true}}`, false},
		{"top_array", `[{"deviceDryRun":true}]`, false},
		{"duplicate", `{"deviceDryRun":true,"deviceDryRun":true}`, false},
		{"escaped_duplicate", `{"deviceDryRun":true,"device\u0044ryRun":false}`, false},
		{"unknown_duplicate", `{"deviceDryRun":true,"x":1,"x":2}`, false},
		{"nested_duplicate_ignored", `{"deviceDryRun":true,"unused":{"x":1,"x":2}}`, true},
		{"trailing", `{"deviceDryRun":true} false`, false},
		{"broken", `{"deviceDryRun":true`, false},
		{"too_large", `{"deviceDryRun":true,"unused":"` + strings.Repeat("x", 64*1024) + `"}`, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			b, _ := json.Marshal(map[string]any{"type": 203, "errorCode": 0, "metaJson": tc.meta})
			r, err := DecodeExecResult(b)
			if err != nil {
				t.Fatal(err)
			}
			if got := r.HasDeviceDryRunClaim(); got != tc.want {
				t.Errorf("claim=%v want=%v", got, tc.want)
			}
			if r.MetaJSON != tc.meta {
				t.Error("decoder rewrote metadata")
			}
			if r.HasLocalSendEvidence() {
				t.Error("preview input granted local send")
			}
		})
	}
	for _, typ := range []int{0, 202, 503} {
		if (&ExecResult{Type: typ, MetaJSON: `{"deviceDryRun":true}`}).HasDeviceDryRunClaim() {
			t.Errorf("wrong type %d", typ)
		}
	}
	var empty *ExecResult
	if empty.HasDeviceDryRunClaim() {
		t.Error("nil claim")
	}
	if _, err := DecodeExecResult([]byte(`{"type":203,"errorCode":0,"metaJson":{"deviceDryRun":true}}`)); err == nil {
		t.Error("outer metaJson object accepted as string")
	}
}
