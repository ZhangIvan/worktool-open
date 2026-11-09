package api

import "cn.worktool.open/server/internal/store/sqlite"

// Shared by OpenAPI and legacy callbacks before renaming callback fields.
// The stored projection is a local-execution claim, never delivery evidence.
func hasProjectedLocalSendEvidence(cmd sqlite.Command, p map[string]any) bool {
	// Check the original presence before any invalid declaration is removed.
	// False/null/wrong-type preview markers must not downgrade into LOCAL_SENT.
	if _, present := p["deviceDryRun"]; present {
		return false
	}
	failures, present := p["failList"]
	emptyFailures := present && failures == nil
	if list, ok := failures.([]any); ok {
		emptyFailures = len(list) == 0
	}
	return cmd.CommandType == 203 && !cmd.DryRun && cmd.State == "succeeded" && emptyFailures &&
		p["type"] == "exec_result" && p["finalState"] == "succeeded" && p["dryRun"] == false &&
		p["commandId"] == cmd.CommandID && p["commandType"] == float64(203) && p["errorCode"] == float64(0) &&
		p["executionEvidence"] == "LOCAL_SENT" && p["recipientDelivery"] == "UNKNOWN"
}

// project203ResultClaims is shared by detail, history and callback consumers.
// It only returns allowlisted, command-bound claims and never mutates its input.
// Evaluate both qualifications against the original payload before sanitizing.
func project203ResultClaims(cmd sqlite.Command, p map[string]any) map[string]any {
	claims := map[string]any{}
	if cmd.CommandID != "" && cmd.CommandType == 203 && (cmd.State == "succeeded" || cmd.State == "failed") &&
		p["type"] == "exec_result" && p["commandId"] == cmd.CommandID &&
		p["commandType"] == float64(203) && p["finalState"] == cmd.State &&
		p["dryRun"] == cmd.DryRun && p["deviceDryRun"] == true {
		claims["deviceDryRun"] = true
	}
	if hasProjectedLocalSendEvidence(cmd, p) {
		claims["executionEvidence"] = "LOCAL_SENT"
		claims["recipientDelivery"] = "UNKNOWN"
	}
	return claims
}
