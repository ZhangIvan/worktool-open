package wire

import (
	"encoding/json"
	"io"
	"strings"
)

// HasLocalSendEvidence accepts only the paired, bounded execution qualification.
// It is a device claim of local execution, not proof of recipient delivery.
// Legacy/invalid metadata retains legacy result semantics but grants no evidence.
// Arbitrary metadata is never returned or copied to consumer-facing projections.
func (r *ExecResult) HasLocalSendEvidence() bool {
	if r == nil || r.Type != 203 || r.ErrorCode != 0 || len(r.FailList) != 0 || len(r.MetaJSON) == 0 || len(r.MetaJSON) > 64*1024 {
		return false
	}
	d := json.NewDecoder(strings.NewReader(r.MetaJSON))
	start, err := d.Token()
	if err != nil || start != json.Delim('{') {
		return false
	}
	seen := map[string]bool{}
	values := map[string]string{}
	for d.More() {
		key, err := d.Token()
		if err != nil {
			return false
		}
		name, ok := key.(string)
		if !ok {
			return false
		}
		var raw json.RawMessage
		if d.Decode(&raw) != nil {
			return false
		}
		// A device-side preview cannot qualify, even if the server command is live.
		if name == "deviceDryRun" {
			return false
		}
		if name != "executionEvidence" && name != "recipientDelivery" {
			continue
		}
		if seen[name] {
			return false
		}
		seen[name] = true
		var value string
		if json.Unmarshal(raw, &value) != nil {
			return false
		}
		values[name] = value
	}
	end, err := d.Token()
	if err != nil || end != json.Delim('}') {
		return false
	}
	var trailing any
	if d.Decode(&trailing) != io.EOF {
		return false
	}
	return values["executionEvidence"] == "LOCAL_SENT" && values["recipientDelivery"] == "UNKNOWN"
}

// HasDeviceDryRunClaim preserves only a matching 203 client's mode declaration.
// It is not proof of no side effects, no prior attempts, or recipient delivery.
// Only the literal JSON boolean true qualifies. All duplicate top-level keys
// (after JSON unescaping), malformed/oversized objects and trailing values fail.
// Nested/unknown metadata is ignored, never projected.
func (r *ExecResult) HasDeviceDryRunClaim() bool {
	if r == nil || r.Type != 203 || len(r.MetaJSON) == 0 || len(r.MetaJSON) > 64*1024 {
		return false
	}
	d := json.NewDecoder(strings.NewReader(r.MetaJSON))
	start, err := d.Token()
	if err != nil || start != json.Delim('{') {
		return false
	}
	seen := map[string]bool{}
	declared := false
	for d.More() {
		key, err := d.Token()
		if err != nil {
			return false
		}
		name, ok := key.(string)
		if !ok || seen[name] {
			return false
		}
		seen[name] = true
		var raw json.RawMessage
		if d.Decode(&raw) != nil {
			return false
		}
		if name == "deviceDryRun" {
			declared = strings.TrimSpace(string(raw)) == "true"
		}
	}
	end, err := d.Token()
	if err != nil || end != json.Delim('}') {
		return false
	}
	var trailing any
	if d.Decode(&trailing) != io.EOF {
		return false
	}
	return declared
}
