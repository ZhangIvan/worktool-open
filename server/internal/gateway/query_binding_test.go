package gateway_test

import (
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"testing"
	"time"
)

// A report followed by a type-101 marker on the same socket gives a processing
// barrier without sleeps or assuming a transport ACK means business acceptance.
func TestQueryCommandBindingSignedFrame(t *testing.T) {
	for _, tc := range []struct {
		name, owner, command, mid string
		typ                       int
		want                      int
	}{
		{"owner", "self", "known", "request-correlation", 512, 1},
		{"other-device", "other", "known", "request-correlation", 512, 0},
		{"unknown", "self", "unknown", "request-correlation", 512, 0},
		{"wrong-type", "self", "known", "request-correlation", 515, 0},
		{"forged-message", "self", "known", "forged", 512, 0},
		{"missing-message", "self", "known", "", 512, 1},
		{"legacy-empty-command", "self", "", "legacy-unsolicited", 512, 1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			a := newTestApp(t)
			m := a.pairDevice(t)
			c, _ := openV2Session(t, a, m, 2, 0, 0, 1)
			// hello_ack precedes the server's automatic queued flush. Prove
			// startup has reached frame processing before creating a command,
			// so the later unchanged-state assertion observes only this report.
			heartbeat := c.buildFrame(wire.SocketHeartbeat, nil, "", nil)
			env, err := wire.DecodeEnvelope(heartbeat)
			if err != nil {
				t.Fatal(err)
			}
			meta, err := env.V2Meta()
			if err != nil {
				t.Fatal(err)
			}
			c.send(heartbeat)
			waitFor(t, 3*time.Second, func() (bool, string) {
				rows, err := a.db.QueryDump(context.Background(), `SELECT count(*) FROM inbound_events WHERE device_id=? AND event_id=?`, m.deviceID, meta.EventID)
				return err == nil && len(rows) == 1 && rows[0][0] == "1", ""
			})
			owner := m.deviceID
			if tc.owner == "other" {
				owner = "synthetic-device-A"
			}
			res, err := a.pipeline.Submit(context.Background(), scheduler.SubmitRequest{Target: owner, CommandType: 512, Payload: `{"type":512,"messageId":"request-correlation"}`})
			if err != nil {
				t.Fatal(err)
			}
			id := res.CommandID
			if tc.command == "unknown" {
				id = wire.NewUUID()
			}
			if tc.command == "" {
				id = ""
			}
			item := map[string]any{"type": tc.typ, "groupName": "synthetic-group", "memberList": []string{}, "messageId": tc.mid, "commandId": res.CommandID, "deviceId": owner, "target": owner}
			payload, _ := json.Marshal([]any{item})
			c.send(c.buildFrame(wire.SocketMessageList, payload, id, nil))
			awaitSignedHeartbeat(t, a, c)
			rows, err := a.db.QueryDump(context.Background(), `SELECT command_id,payload FROM outbox WHERE kind='query_result'`)
			if err != nil {
				t.Fatal(err)
			}
			if len(rows) != tc.want {
				t.Fatalf("query rows=%d want=%d: %v", len(rows), tc.want, rows)
			}
			if tc.want == 1 && rows[0][0] != id {
				t.Fatalf("body identity overrode outer command: %v", rows)
			}
			cmd, _, err := a.db.GetCommand(context.Background(), res.CommandID)
			if err != nil || cmd.State != "queued" {
				t.Fatalf("query changed execution state: %+v %v", cmd, err)
			}
			t.Log(fmt.Sprintf("signed report %s: rows=%d, execution remains queued", tc.name, len(rows)))
		})
	}
}

func TestQueryOpenAPICorrelationDispatch(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, sid := openV2Session(t, a, m, 2, 0, 0, 1)
	ctx := context.Background()
	if _, err := a.db.Exec(ctx, `UPDATE devices SET robot_id='synthetic-query-robot' WHERE device_id=?`, m.deviceID); err != nil {
		t.Fatal(err)
	}
	token, err := a.apiSrv.IssueOpenAPIToken(ctx, "synthetic-query-robot", "synthetic-tenant")
	if err != nil {
		t.Fatal(err)
	}
	req, err := http.NewRequest(http.MethodPost, a.httpSrv.URL+"/wework/sendRawMessage?robotId=synthetic-query-robot", strings.NewReader(`{"socketType":2,"list":[{"type":512,"groupName":"synthetic-group","titleList":["synthetic-group"],"messageId":"caller-correlation"}]}`))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var result struct {
		Code int    `json:"code"`
		Data string `json:"data"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&result); err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != 200 || result.Code != 0 || result.Data == "" || result.Data == "caller-correlation" {
		t.Fatalf("OpenAPI response %d %+v", resp.StatusCode, result)
	}
	cmd, ok, err := a.db.GetCommand(ctx, result.Data)
	if err != nil || !ok || !strings.Contains(cmd.Payload, `"messageId":"caller-correlation"`) {
		t.Fatalf("stored mapping %+v %v", cmd, err)
	}
	if _, err = a.hub.DispatchQueued(ctx, m.deviceID); err != nil {
		t.Fatal(err)
	}
	frame := c.readFrame()
	meta, _ := frame.V2Meta()
	payload := c.verifyServerFrame(frame, sid)
	if meta.CommandID != result.Data || !strings.Contains(string(payload), `"messageId":"caller-correlation"`) {
		t.Fatalf("dispatch correlation %s %s", meta.CommandID, payload)
	}
	report := json.RawMessage(`[{"type":512,"groupName":"synthetic-group","messageId":"caller-correlation"}]`)
	c.send(c.buildFrame(2, report, result.Data, nil))
	awaitSignedHeartbeat(t, a, c)
	rows, err := a.db.QueryDump(ctx, `SELECT command_id,payload FROM outbox WHERE kind='query_result'`)
	if err != nil || len(rows) != 1 || rows[0][0] != result.Data || !strings.Contains(rows[0][1], `"messageId":"caller-correlation"`) {
		t.Fatalf("correlation mapping failed %v %v", rows, err)
	}
}

func TestReliableQuerySourceBinding(t *testing.T) {
	for _, which := range []string{"valid", "wrong-type", "wrong-message", "empty-command"} {
		t.Run(which, func(t *testing.T) {
			a, m, c, sid := reliableFixture(t)
			ctx := context.Background()
			res, err := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: 512, Payload: `{"type":512,"messageId":"request-mid"}`})
			if err != nil {
				t.Fatal(err)
			}
			// hello-ready precedes the automatic queued flush. Explicitly finish
			// dispatch and consume its signed command before expecting a close;
			// otherwise a legitimate queued frame can be mistaken for no close.
			if _, err = a.hub.DispatchQueued(ctx, m.deviceID); err != nil {
				t.Fatal(err)
			}
			sent := c.readFrame()
			_ = c.verifyServerFrame(sent, sid)
			sentMeta, err := sent.V2Meta()
			if err != nil || sentMeta.CommandID != res.CommandID {
				t.Fatal("unexpected queued dispatch", err)
			}
			typ, mid, id := 512, "request-mid", res.CommandID
			if which == "wrong-type" {
				typ = 515
			}
			if which == "wrong-message" {
				mid = "forged"
			}
			if which == "empty-command" {
				id = ""
			}
			e := reliableEvent(t, m, id, "report", fmt.Sprintf(`[{"type":%d,"messageId":%q,"groupName":"synthetic"}]`, typ, mid))
			valid := which == "valid" || which == "empty-command"
			sendReliable(t, c, sid, e, valid)
			if !valid {
				c.expectClose(wire.CloseFrameInvalid)
				if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "0" {
					t.Fatal("invalid admitted", got)
				}
				return
			}
			if got := reliableCount(t, a, `SELECT count(*) FROM outbox WHERE kind='query_result'`); got != "0" {
				t.Fatal("ACK is not processing", got)
			}
			if n, err := a.hub.ProcessSyntheticReliableBatch(ctx, 4); n != 1 || err != nil {
				t.Fatal(n, err)
			}
			if got := reliableCount(t, a, `SELECT count(*) FROM outbox WHERE kind='query_result'`); got != "1" {
				t.Fatal(got)
			}
		})
	}
}
