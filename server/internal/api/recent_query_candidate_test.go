package api

import (
	"context"
	"database/sql"
	"encoding/json"
	"reflect"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

func TestRecentQueryCandidateValidation(t *testing.T) {
	_, db := newEventsServer(t)
	ctx := context.Background()
	for _, c := range []sqlite.Command{
		{CommandID: "recent", Target: "synthetic-device", CommandType: 505, Payload: `{}`, State: "running", CreatedAt: time.Now()},
		{CommandID: "failed", Target: "synthetic-device", CommandType: 505, Payload: `{}`, State: "failed", TerminalState: sql.NullString{String: "failed", Valid: true}, CreatedAt: time.Now()},
		{CommandID: "requested", Target: "synthetic-device", CommandType: 505, Payload: `{"messageId":"request-id"}`, State: "running", CreatedAt: time.Now()},
		{CommandID: "dry", Target: "synthetic-device", CommandType: 505, Payload: `{}`, DryRun: true, State: "running", CreatedAt: time.Now()},
		{CommandID: "other-type", Target: "synthetic-device", CommandType: 512, Payload: `{}`, State: "running", CreatedAt: time.Now()},
	} {
		if err := db.InsertCommand(ctx, nil, c); err != nil {
			t.Fatal(err)
		}
	}
	for _, tc := range []struct {
		name, id, target, item string
		want                   []string
		valid                  bool
	}{
		{"names", "recent", "synthetic-device", `{"type":505,"messageList":["synthetic-name","<script>synthetic</script>"]}`, []string{"synthetic-name", "<script>synthetic</script>"}, true},
		{"failed-command-does-not-erase-body-evidence", "failed", "synthetic-device", `{"type":505,"messageList":["synthetic"]}`, []string{"synthetic"}, true},
		{"empty-array-shape-only", "recent", "synthetic-device", `{"type":505,"messageList":[]}`, []string{}, true},
		{"generated-mid", "recent", "synthetic-device", `{"type":505,"messageId":"recent","messageList":["synthetic"]}`, []string{"synthetic"}, true},
		{"request-mid", "requested", "synthetic-device", `{"type":505,"messageId":"request-id","messageList":["synthetic"]}`, []string{"synthetic"}, true},
		{"item-identity-ignored", "recent", "synthetic-device", `{"type":505,"commandId":"fake","deviceId":"fake","robotId":"fake","messageList":["synthetic"]}`, []string{"synthetic"}, true},
		{"missing-command", "", "synthetic-device", `{"type":505,"commandId":"recent","messageId":"recent","messageList":[]}`, nil, false},
		{"blank-command", "  ", "synthetic-device", `{"type":505,"messageList":[]}`, nil, false},
		{"unknown-command", "unknown", "synthetic-device", `{"type":505,"messageList":[]}`, nil, false},
		{"wrong-device", "recent", "other-device", `{"type":505,"deviceId":"synthetic-device","messageList":[]}`, nil, false},
		{"missing-device", "recent", "", `{"type":505,"messageList":[]}`, nil, false},
		{"wrong-command-type", "other-type", "synthetic-device", `{"type":505,"messageList":[]}`, nil, false},
		{"wrong-report-type", "recent", "synthetic-device", `{"type":512,"messageList":[]}`, nil, false},
		{"both-wrong-type", "other-type", "synthetic-device", `{"type":512,"messageList":[]}`, nil, false},
		{"dry-run", "dry", "synthetic-device", `{"type":505,"messageList":[]}`, nil, false},
		{"forged-mid", "recent", "synthetic-device", `{"type":505,"messageId":"foreign","messageList":[]}`, nil, false},
		{"generated-not-request-mid", "requested", "synthetic-device", `{"type":505,"messageId":"requested","messageList":[]}`, nil, false},
		{"numeric-mid", "recent", "synthetic-device", `{"type":505,"messageId":123,"messageList":[]}`, nil, false},
		{"missing-list", "recent", "synthetic-device", `{"type":505}`, nil, false},
		{"null-list", "recent", "synthetic-device", `{"type":505,"messageList":null}`, nil, false},
		{"object-list", "recent", "synthetic-device", `{"type":505,"messageList":{}}`, nil, false},
		{"string-list", "recent", "synthetic-device", `{"type":505,"messageList":"synthetic"}`, nil, false},
		{"null-element", "recent", "synthetic-device", `{"type":505,"messageList":[null]}`, nil, false},
		{"number-element", "recent", "synthetic-device", `{"type":505,"messageList":[1]}`, nil, false},
		{"bool-element", "recent", "synthetic-device", `{"type":505,"messageList":[true]}`, nil, false},
		{"object-element", "recent", "synthetic-device", `{"type":505,"messageList":[{"name":"synthetic"}]}`, nil, false},
		{"array-element", "recent", "synthetic-device", `{"type":505,"messageList":[[]]}`, nil, false},
		{"mixed-elements", "recent", "synthetic-device", `{"type":505,"messageList":["synthetic",null]}`, nil, false},
		{"invalid-json", "recent", "synthetic-device", `{"type":505,`, nil, false},
		{"null-item", "recent", "synthetic-device", `null`, nil, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cmd, found, err := db.GetCommand(ctx, tc.id)
			if err != nil {
				t.Fatal(err)
			}
			got, err := validateRecentQueryCandidate(tc.target, tc.id, json.RawMessage(tc.item), cmd, found)
			if (err == nil) != tc.valid {
				t.Fatalf("valid=%v want=%v err=%v", err == nil, tc.valid, err)
			}
			if !reflect.DeepEqual(got.MessageList, tc.want) {
				t.Fatalf("candidate=%v want=%v", got.MessageList, tc.want)
			}
		})
	}
	assertRecentNoBodyRows(t, db)
}

func assertRecentNoBodyRows(t *testing.T, db *sqlite.DB) {
	t.Helper()
	for _, table := range []string{"outbox", "inbound_events", "audit_log"} {
		rows, err := db.QueryDump(context.Background(), "SELECT COUNT(*) FROM "+table)
		if err != nil {
			t.Fatal(err)
		}
		if len(rows) != 1 || rows[0][0] != "0" {
			t.Fatalf("unexpected rows in %s: %v", table, rows)
		}
	}
}

// These are policy gates, not proof of validation: ordinary ingress still drops
// 505. No worker, receiver or callback URL is constructed in these tests.
func TestRecentQueryOrdinaryIngressRemainsDisabled(t *testing.T) {
	s, db := newEventsServer(t)
	ctx := context.Background()
	if err := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "recent", Target: "synthetic-device", CommandType: 505, Payload: `{}`, State: "running", CreatedAt: time.Now()}); err != nil {
		t.Fatal(err)
	}
	setEventSwitches(t, db, true, false)
	for _, item := range []string{`{"type":505,"messageList":["synthetic"]}`, `{"type":505,"messageList":null}`} {
		ok, err := s.HandleQueryResult(ctx, "synthetic-device", "recent", json.RawMessage(item))
		if err == nil || ok {
			t.Fatalf("505 handler enabled: %v %v", ok, err)
		}
		n, err := s.HandleEventFrameItems(ctx, "synthetic-device", "recent", json.RawMessage("["+item+",{\"type\":999999}]"))
		if err != nil || n != 0 {
			t.Fatalf("505 dispatch enabled: %d %v", n, err)
		}
	}
	assertRecentNoBodyRows(t, db)
}
