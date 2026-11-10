package sqlite

import (
	"encoding/json"
	"errors"
)

// ValidateQuerySource binds a command-associated report to immutable submission
// data. Empty command IDs retain the existing unsolicited-report contract; they
// must never be resolved from fields in the untrusted item. No execution state
// transition or delivery claim is made here.
func ValidateQuerySource(target, commandID string, item json.RawMessage, cmd Command, found bool) error {
	if commandID == "" {
		return nil
	}
	if !found || cmd.CommandID != commandID || cmd.Target != target {
		return errors.New("query command does not belong to authenticated device")
	}
	var report struct {
		Type      int    `json:"type"`
		Extra     string `json:"extraText"`
		MessageID string `json:"messageId"`
	}
	if err := json.Unmarshal(item, &report); err != nil {
		return errors.New("invalid query correlation")
	}
	alias239 := cmd.CommandType == 239 && report.Type == 504 && report.Extra == "239"
	if report.Type == 504 && report.Extra == "239" && !alias239 {
		return errors.New("239 QR source mismatch")
	}
	if cmd.CommandType != report.Type && !alias239 {
		return errors.New("query command type mismatch")
	}
	if cmd.DryRun {
		return errors.New("dry-run command cannot produce a device query report")
	}
	// OpenAPI exposes the generated command ID as its response messageId, but
	// preserves an explicitly submitted item messageId in commands.payload and
	// the device dispatch. That distinct request correlation takes precedence.
	if report.MessageID != "" {
		var submitted struct {
			MessageID string `json:"messageId"`
		}
		if err := json.Unmarshal([]byte(cmd.Payload), &submitted); err != nil {
			return errors.New("invalid stored query correlation")
		}
		expected := submitted.MessageID
		if expected == "" {
			expected = cmd.CommandID
		}
		if report.MessageID != expected {
			return errors.New("query messageId does not match submission")
		}
	}
	return nil
}
