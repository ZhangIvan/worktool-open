package sqlite

import (
	"encoding/json"
	"testing"
)

func TestValidateQuerySource(t *testing.T) {
	for _, tc := range []struct {
		name, target, id, payload, item string
		found, dry, want                bool
	}{
		{"generated-id", "device", "cmd", `{"type":512}`, `{"type":512,"messageId":"cmd"}`, true, false, true},
		{"request-id", "device", "cmd", `{"type":512,"messageId":"request"}`, `{"type":512,"messageId":"request"}`, true, false, true},
		{"not-generated-if-request-id", "device", "cmd", `{"messageId":"request"}`, `{"type":512,"messageId":"cmd"}`, true, false, false},
		{"owner", "other", "cmd", `{}`, `{"type":512}`, true, false, false},
		{"unknown", "device", "cmd", `{}`, `{"type":512}`, false, false, false},
		{"wrong-type", "device", "cmd", `{}`, `{"type":515}`, true, false, false},
		{"forged-mid", "device", "cmd", `{}`, `{"type":512,"messageId":"forged"}`, true, false, false},
		{"bad-mid-type", "device", "cmd", `{}`, `{"type":512,"messageId":12}`, true, false, false},
		{"dry-run", "device", "cmd", `{}`, `{"type":512}`, true, true, false},
		{"absent-mid", "device", "cmd", `{}`, `{"type":512}`, true, false, true},
		{"body-identity-ignored", "device", "cmd", `{}`, `{"type":512,"commandId":"fake","deviceId":"fake","target":"fake"}`, true, false, true},
		{"legacy-unsolicited", "device", "", `{}`, `{"type":512,"messageId":"legacy","commandId":"fake"}`, false, false, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cmd := Command{CommandID: "cmd", Target: "device", CommandType: 512, Payload: tc.payload, DryRun: tc.dry}
			err := ValidateQuerySource(tc.target, tc.id, json.RawMessage(tc.item), cmd, tc.found)
			if (err == nil) != tc.want {
				t.Fatalf("valid=%v want=%v err=%v", err == nil, tc.want, err)
			}
		})
	}
}
