package api

import (
	"encoding/json"
	"reflect"
	"testing"

	"cn.worktool.open/server/internal/store/sqlite"
)

// Calls only the actual shared projection predicate used by detail, history and
// callback bodies. No Server/OutboxWorker/fixture, SQL, auth, socket or signing.
func TestDeviceDryRun203StoredProjectionPure(t *testing.T) {
	cmd := sqlite.Command{CommandID: "synthetic-preview", CommandType: 203, State: "succeeded", DryRun: false}
	base := map[string]any{"type": "exec_result", "commandId": cmd.CommandID, "commandType": float64(203), "errorCode": float64(0), "failList": nil, "finalState": "succeeded", "dryRun": false}
	clone := func(p map[string]any) map[string]any {
		raw, _ := json.Marshal(p)
		var out map[string]any
		_ = json.Unmarshal(raw, &out)
		return out
	}
	for _, flag := range []any{true, false, nil, "true", float64(1), []any{}, map[string]any{}} {
		p := clone(base)
		p["deviceDryRun"] = flag
		p["executionEvidence"] = "LOCAL_SENT"
		p["recipientDelivery"] = "UNKNOWN"
		p["private"] = "private-marker"
		before := clone(p)
		got := project203ResultClaims(cmd, p)
		want := map[string]any{}
		if flag == true {
			want["deviceDryRun"] = true
		}
		if !reflect.DeepEqual(got, want) {
			t.Errorf("flag=%v claims=%v want=%v", flag, got, want)
		}
		if !reflect.DeepEqual(before, p) {
			t.Error("projection mutated source before checking conflicts")
		}
	}
	p := clone(base)
	p["deviceDryRun"] = true
	for _, patch := range []map[string]any{{"commandId": "other"}, {"commandType": float64(503)}, {"commandType": "203"}, {"type": "query_result"}, {"finalState": "failed"}, {"dryRun": true}, {"dryRun": "false"}} {
		changed := clone(p)
		for k, v := range patch {
			changed[k] = v
		}
		if len(project203ResultClaims(cmd, changed)) != 0 {
			t.Errorf("mismatch accepted: %v", patch)
		}
	}
	for _, key := range []string{"commandId", "commandType", "type", "finalState", "dryRun", "deviceDryRun"} {
		missing := clone(p)
		delete(missing, key)
		if len(project203ResultClaims(cmd, missing)) != 0 {
			t.Errorf("missing %s accepted", key)
		}
	}
	for _, state := range []string{"queued", "execution_unknown", "cancelled"} {
		other := cmd
		other.State = state
		q := clone(p)
		q["finalState"] = state
		if len(project203ResultClaims(other, q)) != 0 {
			t.Errorf("state %s accepted", state)
		}
	}
	other := cmd
	other.CommandType = 503
	if len(project203ResultClaims(other, p)) != 0 {
		t.Error("other command received declaration")
	}
	// Failed and server-dry-run results keep only the mode declaration, not success.
	failed := cmd
	failed.State = "failed"
	q := clone(p)
	q["finalState"] = "failed"
	q["errorCode"] = float64(101004)
	if !reflect.DeepEqual(project203ResultClaims(failed, q), map[string]any{"deviceDryRun": true}) {
		t.Error("failure declaration lost")
	}
	dry := cmd
	dry.DryRun = true
	q = clone(p)
	q["dryRun"] = true
	if !reflect.DeepEqual(project203ResultClaims(dry, q), map[string]any{"deviceDryRun": true}) {
		t.Error("server and device dry-run conflated")
	}
	if len(project203ResultClaims(cmd, base)) != 0 {
		t.Error("legacy absence became a declaration")
	}
	local := clone(base)
	local["executionEvidence"] = "LOCAL_SENT"
	local["recipientDelivery"] = "UNKNOWN"
	if !reflect.DeepEqual(project203ResultClaims(cmd, local), map[string]any{"executionEvidence": "LOCAL_SENT", "recipientDelivery": "UNKNOWN"}) {
		t.Error("legacy valid local qualification changed")
	}
	blank := cmd
	blank.CommandID = ""
	q = clone(p)
	q["commandId"] = ""
	if len(project203ResultClaims(blank, q)) != 0 {
		t.Error("empty command identity accepted")
	}
	if len(project203ResultClaims(cmd, nil)) != 0 {
		t.Error("nil payload qualified")
	}
}
