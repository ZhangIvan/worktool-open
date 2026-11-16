package gateway_test

import (
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"testing"
	"time"
)

func openReliableSession(t *testing.T, a *testApp, m *deviceMaterial, encryptMax int, lastEpoch, lastReceivedSeq int64, tokenVer int64) (*deviceClient, string) {
	t.Helper()
	wsURL, serverPub, _, _ := a.createSession(t, m, nil)
	c := dialV2(t, wsURL, m, serverPub, m.tokenHex, tokenVer)
	hello := map[string]any{
		"type":            "hello",
		"deviceId":        m.deviceID,
		"tokenVersion":    tokenVer,
		"lastEpoch":       lastEpoch,
		"lastReceivedSeq": lastReceivedSeq,
		"capabilities": map[string]any{
			"clientVersion":  "test-0.1",
			"encryptTypeMax": encryptMax,
			"commands":       []int{203, 204},
			"reliableIngest": wire.ReliableProtocol,
		},
	}
	c.mu.Lock()
	c.outSeq = 1 // hello 已消费 seq=1（后续帧自 2 起）
	c.mu.Unlock()
	helloID := wire.NewUUID()
	ts := time.Now().UTC().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	mac, err := wire.ComputeHMAC(c.tokenHex, "", helloID, 1, ts, nonce, wire.EmptyPayloadDigest)
	if err != nil {
		t.Fatal(err)
	}
	hello["meta"] = wire.FrameMeta{
		Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1,
		EventID: helloID, CommandID: "", TokenVersion: tokenVer,
	}
	raw, _ := json.Marshal(hello)
	c.send(raw)
	sessionID := wsURL[strings.LastIndex(wsURL, "/")+1:]
	c.readHelloAck(sessionID, lastReceivedSeq+1)
	var ready []wire.ReliableReady
	readyFrame := c.readFrame()
	if readyFrame.EncryptType != 2 {
		t.Fatal("candidate ready must use negotiated encryption")
	}
	if err := json.Unmarshal(c.verifyServerFrame(readyFrame, sessionID), &ready); err != nil || len(ready) != 1 || ready[0].HelloEventID != helloID || ready[0].Scope != "synthetic-gateway" {
		t.Fatalf("ready mismatch: %+v %v", ready, err)
	}
	return c, sessionID
}

func reliableFixture(t *testing.T) (*testApp, *deviceMaterial, *deviceClient, string) {
	t.Helper()
	a := newTestApp(t)
	m := a.pairDevice(t)
	if err := a.hub.EnableSyntheticReliableIngest(context.Background(), "synthetic-gateway", map[string]string{m.deviceID: "synthetic-pairing-v1"}, sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err != nil {
		t.Fatal(err)
	}
	c, sid := openReliableSession(t, a, m, 2, 0, 0, 1)
	return a, m, c, sid
}
func reliableEvent(t *testing.T, m *deviceMaterial, command, purpose string, payload string) wire.ReliableEvent {
	t.Helper()
	canonical, err := wire.ReliableCanonical([]byte(payload))
	if err != nil {
		t.Fatal(err)
	}
	digest, err := wire.PayloadDigest(0, canonical, "")
	if err != nil {
		t.Fatal(err)
	}
	socket := 2
	if purpose == "result" {
		socket = 3
	}
	return wire.ReliableEvent{Kind: "reliable_event", ReliableBinding: wire.ReliableBinding{Protocol: wire.ReliableProtocol, Scope: "synthetic-gateway", PairingIncarnation: "synthetic-pairing-v1", DeviceID: m.deviceID, TokenVersion: 1, LogicalEventID: wire.NewUUID(), CommandID: command, Purpose: purpose, SocketType: socket, APISend: 1, EncryptType: 2, CreatedAt: time.Now().UnixMilli(), PayloadDigest: digest}, Payload: canonical}
}
func sendReliable(t *testing.T, c *deviceClient, sid string, e wire.ReliableEvent, read bool) string {
	t.Helper()
	c.outSeq++
	attempt := wire.NewUUID()
	now := time.Now().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	list := testJSON([]wire.ReliableEvent{e})
	encrypted, err := wire.SealList(c.sessionKey(sid), wire.GCMNonce(attempt), wire.GCMAAD(c.outSeq, attempt, now), list)
	if err != nil {
		t.Fatal(err)
	}
	digest, _ := wire.PayloadDigest(2, nil, encrypted)
	mac, _ := wire.ComputeHMAC(c.tokenHex, e.CommandID, attempt, c.outSeq, now, nonce, digest)
	c.send(testJSON(map[string]any{"socketType": e.SocketType, "apiSend": e.APISend, "encryptType": 2, "encryptedList": encrypted, "meta": wire.FrameMeta{Ver: 2, Ts: now, Nonce: nonce, HMAC: mac, Seq: c.outSeq, EventID: attempt, CommandID: e.CommandID, TokenVersion: 1}}))
	if !read {
		return ""
	}
	ackFrame := c.readFrame()
	if ackFrame.EncryptType != 2 {
		t.Fatal("candidate ACK must use negotiated encryption")
	}
	actual := c.verifyServerFrame(ackFrame, sid)
	want, err := e.Receipt()
	if err != nil {
		t.Fatal(err)
	}
	canonical, err := wire.ReliableCanonical(actual)
	if err != nil || string(canonical) != want {
		t.Fatalf("durable ACK not exact: %s want %s err %v", actual, want, err)
	}
	return want
}
func reliableCount(t *testing.T, a *testApp, q string, args ...any) string {
	t.Helper()
	rows, err := a.db.QueryDump(context.Background(), q, args...)
	if err != nil || len(rows) != 1 {
		t.Fatalf("query %s: %v %v", q, rows, err)
	}
	return rows[0][0]
}
func TestReliableEncryptedAdmissionRecovery(t *testing.T) {
	ctx := context.Background()
	a, m, c, sid := reliableFixture(t)
	res, err := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: 203, Payload: `{"type":203,"targetRoom":"synthetic-only","receivedContent":"diagnostic"}`})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = a.hub.DispatchQueued(ctx, m.deviceID); err != nil {
		t.Fatal(err)
	}
	c.verifyServerFrame(c.readFrame(), sid)
	e := reliableEvent(t, m, res.CommandID, "result", `[{"type":203,"errorCode":0,"timeCost":7,"successList":["synthetic-only"],"failList":[]}]`)
	sendReliable(t, c, sid, e, true)
	if got := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, res.CommandID); got != "dispatched" {
		t.Fatal("ACK must not mean applied", got)
	}
	if _, err = a.db.Exec(ctx, `CREATE TRIGGER reliable_test_abort BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT,'synthetic fault'); END`); err != nil {
		t.Fatal(err)
	}
	if n, err := a.hub.ProcessSyntheticReliableBatch(ctx, 1); n != 1 || err == nil {
		t.Fatalf("fault barrier n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM outbox WHERE command_id=?`, res.CommandID); got != "0" {
		t.Fatal(got)
	}
	if got := reliableCount(t, a, `SELECT state FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID); got != "PENDING" {
		t.Fatal(got)
	}
	if _, err = a.db.Exec(ctx, `DROP TRIGGER reliable_test_abort`); err != nil {
		t.Fatal(err)
	}
	// Same logical identity, new attempt and a new authenticated session/key.
	c.conn.Close()
	c, sid = openReliableSession(t, a, m, 2, 0, 0, 1)
	sendReliable(t, c, sid, e, true)
	a.hub.Now = func() time.Time { return time.Now().Add(3 * time.Second) }
	if n, err := a.hub.ProcessSyntheticReliableBatch(ctx, 4); n != 1 || err != nil {
		t.Fatalf("recovery barrier n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, res.CommandID); got != "succeeded" {
		t.Fatal(got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM outbox WHERE command_id=?`, res.CommandID); got != "1" {
		t.Fatal(got)
	}
	sendReliable(t, c, sid, e, true)
	if n, err := a.hub.ProcessSyntheticReliableBatch(ctx, 4); n != 0 || err != nil {
		t.Fatalf("duplicate processing n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_result_v1`); got != "1" {
		t.Fatal(got)
	}
}
func TestReliableAtomicReportBatchAndFairness(t *testing.T) {
	ctx := context.Background()
	a, m, c, sid := reliableFixture(t)
	e := reliableEvent(t, m, "", "report", `[{"type":301,"message":"synthetic first"},{"type":302,"message":"synthetic second"}]`)
	sendReliable(t, c, sid, e, true)
	if _, err := a.db.Exec(ctx, `CREATE TRIGGER reliable_test_second BEFORE INSERT ON outbox WHEN (SELECT count(*) FROM outbox)>0 BEGIN SELECT RAISE(ABORT,'second item'); END`); err != nil {
		t.Fatal(err)
	}
	if n, err := a.hub.ProcessSyntheticReliableBatch(ctx, 1); n != 1 || err == nil {
		t.Fatalf("n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM outbox`); got != "0" {
		t.Fatal("partial batch", got)
	}
	other := reliableEvent(t, m, "", "report", `[{"type":301,"message":"later independent"}]`)
	sendReliable(t, c, sid, other, true)
	if n, err := a.hub.ProcessSyntheticReliableBatch(ctx, 4); n != 1 || err != nil {
		t.Fatalf("later record starved n=%d err=%v", n, err)
	}
	if _, err := a.db.Exec(ctx, `DROP TRIGGER reliable_test_second`); err != nil {
		t.Fatal(err)
	}
	a.hub.Now = func() time.Time { return time.Now().Add(3 * time.Second) }
	if n, err := a.hub.ProcessSyntheticReliableBatch(ctx, 4); n != 1 || err != nil {
		t.Fatalf("n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM outbox`); got != "3" {
		t.Fatal(got)
	}
}
func TestReliableInvalidBindingsNoAdmission(t *testing.T) {
	for _, which := range []string{"scope", "incarnation", "device", "token", "digest", "unknown-command", "type", "legacy"} {
		t.Run(which, func(t *testing.T) {
			a, m, c, sid := reliableFixture(t)
			e := reliableEvent(t, m, "", "report", `[{"type":301}]`)
			switch which {
			case "scope":
				e.Scope = "wrong"
			case "incarnation":
				e.PairingIncarnation = "wrong"
			case "device":
				e.DeviceID = "other-device"
			case "token":
				e.TokenVersion = 2
			case "digest":
				e.PayloadDigest = strings.Repeat("0", 64)
			case "unknown-command":
				e.CommandID = wire.NewUUID()
			case "type":
				e = reliableEvent(t, m, "", "report", `[{"type":666}]`)
			case "legacy":
				c.send(c.buildFrame(2, json.RawMessage(`[{"type":301}]`), "", nil))
			}
			if which != "legacy" {
				sendReliable(t, c, sid, e, false)
			}
			_ = c.conn.SetReadDeadline(time.Now().Add(5 * time.Second))
			if _, _, err := c.conn.ReadMessage(); err == nil {
				t.Fatal("invalid event received ACK")
			}
			if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "0" {
				t.Fatal(got)
			}
		})
	}
}
func TestReliableTerminalConflictHeld(t *testing.T) {
	ctx := context.Background()
	a, m, c, sid := reliableFixture(t)
	id := wire.NewUUID()
	tx, err := a.db.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err = a.db.InsertCommand(ctx, tx, sqlite.Command{CommandID: id, Target: m.deviceID, CommandType: 203, Payload: `{"type":203}`, State: "dispatched", RiskClass: "L0", CreatedAt: time.Now()}); err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(); err != nil {
		t.Fatal(err)
	}
	for i, code := range []int{0, 1} {
		e := reliableEvent(t, m, id, "result", fmt.Sprintf(`[{"type":203,"errorCode":%d,"timeCost":7}]`, code))
		sendReliable(t, c, sid, e, true)
		n, err := a.hub.ProcessSyntheticReliableBatch(ctx, 1)
		if n != 1 || (i == 0 && err != nil) || (i == 1 && err == nil) {
			t.Fatalf("i=%d n=%d err=%v", i, n, err)
		}
	}
	if got := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, id); got != "succeeded" {
		t.Fatal(got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM outbox`); got != "1" {
		t.Fatal(got)
	}
}

func TestReliableActualEventCallbackAtomicity(t *testing.T) {
	ctx := context.Background()
	a, m, c, sid := reliableFixture(t)
	e := reliableEvent(t, m, "", "report", `[{"type":102,"groupName":"synthetic-group","roomType":1},{"type":512,"groupName":"synthetic-group","memberList":[]}]`)
	sendReliable(t, c, sid, e, true)
	if _, err := a.db.Exec(ctx, `CREATE TRIGGER synthetic_api_audit BEFORE INSERT ON audit_log WHEN NEW.kind='event_callback' BEGIN SELECT RAISE(ABORT,'synthetic audit failure'); END;`); err != nil {
		t.Fatal(err)
	}
	if n, err := a.hub.ProcessSyntheticReliableBatch(ctx, 4); n != 1 || err == nil {
		t.Fatal(n, err)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM outbox`); got != "0" {
		t.Fatal(got)
	}
	if _, err := a.db.Exec(ctx, `DROP TRIGGER synthetic_api_audit`); err != nil {
		t.Fatal(err)
	}
	a.hub.Now = func() time.Time { return time.Now().Add(3 * time.Second) }
	if n, err := a.hub.ProcessSyntheticReliableBatch(ctx, 4); n != 1 || err != nil {
		t.Fatal(n, err)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM outbox WHERE kind IN ('event_callback','query_result')`); got != "2" {
		t.Fatal(got)
	}
}
func TestReliableGatewayCommitFailureNoAck(t *testing.T) {
	ctx := context.Background()
	a, m, c, sid := reliableFixture(t)
	if _, err := a.db.Exec(ctx, `PRAGMA foreign_keys=ON; CREATE TABLE synthetic_parent(id INTEGER PRIMARY KEY); CREATE TABLE synthetic_child(id INTEGER REFERENCES synthetic_parent(id) DEFERRABLE INITIALLY DEFERRED); CREATE TRIGGER synthetic_gateway_commit AFTER INSERT ON reliable_inbox_v1 BEGIN INSERT INTO synthetic_child(id) VALUES(123); END;`); err != nil {
		t.Fatal(err)
	}
	e := reliableEvent(t, m, "", "report", `[{"type":301}]`)
	sendReliable(t, c, sid, e, false)
	_ = c.conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, _, err := c.conn.ReadMessage(); err == nil {
		t.Fatal("uncertain admission returned ACK")
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "0" {
		t.Fatal(got)
	}
	if _, err := a.hub.ProcessSyntheticReliableBatch(ctx, 1); err == nil {
		t.Fatal("poisoned owner continued")
	}
}

func TestReliableDispatchRetryKeepsImmutableIdentity(t *testing.T) {
	ctx := context.Background()
	a, m, c, sid := reliableFixture(t)
	res, err := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: 203, Payload: `{"type":203,"targetRoom":"synthetic-only","receivedContent":"stable"}`})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = a.db.Exec(ctx, `CREATE TRIGGER synthetic_mark_dispatch BEFORE UPDATE ON commands WHEN NEW.state='dispatched' BEGIN SELECT RAISE(ABORT,'synthetic mark failure'); END`); err != nil {
		t.Fatal(err)
	}
	if _, err = a.hub.DispatchQueued(ctx, m.deviceID); err == nil {
		t.Fatal("mark failure absent")
	}
	first := c.verifyServerFrame(c.readFrame(), sid)
	if _, err = a.db.Exec(ctx, `DROP TRIGGER synthetic_mark_dispatch`); err != nil {
		t.Fatal(err)
	}
	if _, err = a.hub.DispatchQueued(ctx, m.deviceID); err != nil {
		t.Fatal(err)
	}
	second := c.verifyServerFrame(c.readFrame(), sid)
	one, err := wire.ReliableCanonical(first)
	if err != nil {
		t.Fatal(err)
	}
	two, err := wire.ReliableCanonical(second)
	if err != nil || string(one) != string(two) {
		t.Fatalf("retry changed command: %s / %s (%v)", one, two, err)
	}
	var items []struct{ Epoch, Ts, OriginalCreatedAt int64 }
	if err = json.Unmarshal(second, &items); err != nil || len(items) != 1 || items[0].Epoch <= 0 || items[0].Ts != items[0].OriginalCreatedAt || items[0].Ts <= 0 {
		t.Fatal(items, err)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_dispatch_v1 WHERE command_id=?`, res.CommandID); got != "1" {
		t.Fatal(got)
	}
}

func TestReliableMissingErrorCodeCannotBecomeSuccess(t *testing.T) {
	ctx := context.Background()
	a, m, c, sid := reliableFixture(t)
	id := wire.NewUUID()
	tx, err := a.db.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err = a.db.InsertCommand(ctx, tx, sqlite.Command{CommandID: id, Target: m.deviceID, CommandType: 203, Payload: `{"type":203}`, State: "dispatched", RiskClass: "L0", CreatedAt: time.Now()}); err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(); err != nil {
		t.Fatal(err)
	}
	e := reliableEvent(t, m, id, "result", `[{"type":203,"timeCost":7}]`)
	sendReliable(t, c, sid, e, false)
	_ = c.conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, _, err = c.conn.ReadMessage(); err == nil {
		t.Fatal("missing result evidence ACKed")
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "0" {
		t.Fatal(got)
	}
	if got := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, id); got != "dispatched" {
		t.Fatal(got)
	}
}
func TestReliableDispatchRejectsRotatedCachedCredential(t *testing.T) {
	ctx := context.Background()
	a, m, _, _ := reliableFixture(t)
	if _, err := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: 203, Payload: `{"type":203,"targetRoom":"synthetic-only","receivedContent":"fenced"}`}); err != nil {
		t.Fatal(err)
	}
	if _, err := a.db.Exec(ctx, `UPDATE devices SET token_version=2 WHERE device_id=?`, m.deviceID); err != nil {
		t.Fatal(err)
	}
	if n, err := a.hub.DispatchQueued(ctx, m.deviceID); n != 0 || err == nil {
		t.Fatal("stale cached credential dispatched", n, err)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_dispatch_v1`); got != "0" {
		t.Fatal(got)
	}
}

func TestReliableLogicalObjectByteBoundary(t *testing.T) {
	a, m, c, sid := reliableFixture(t)
	base := reliableEvent(t, m, "", "report", `[{"type":301,"message":""}]`)
	obj, err := base.CanonicalObject()
	if err != nil {
		t.Fatal(err)
	}
	pad := wire.ReliableMaxEventBytes - len(obj)
	makeEvent := func(extra int) wire.ReliableEvent {
		return reliableEvent(t, m, "", "report", `[{"type":301,"message":"`+strings.Repeat("x", pad+extra)+`"}]`)
	}
	e := makeEvent(0)
	obj, err = e.CanonicalObject()
	if err != nil || len(obj) != wire.ReliableMaxEventBytes {
		t.Fatal(len(obj), err)
	}
	sendReliable(t, c, sid, e, true)
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "1" {
		t.Fatal(got)
	}
	sendReliable(t, c, sid, makeEvent(1), false)
	_ = c.conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, _, err = c.conn.ReadMessage(); err == nil {
		t.Fatal("oversized logical event ACKed")
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "1" {
		t.Fatal(got)
	}
}

func TestReliableCommandPayloadByteBudget(t *testing.T) {
	for _, extra := range []int{0, 1} {
		t.Run(fmt.Sprint(extra), func(t *testing.T) {
			ctx := context.Background()
			a, m, c, sid := reliableFixture(t)
			prefix := `{"type":203,"targetRoom":"synthetic-only","receivedContent":"`
			suffix := `"}`
			payload := prefix + strings.Repeat("x", sqlite.ReliableMaxCommandPayloadBytes-len(prefix)-len(suffix)+extra) + suffix
			res, err := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: 203, Payload: payload})
			if err != nil {
				t.Fatal(err)
			}
			n, err := a.hub.DispatchQueued(ctx, m.deviceID)
			if extra == 1 {
				if n != 0 || err == nil {
					t.Fatal("oversized command dispatched", n, err)
				}
				if got := reliableCount(t, a, `SELECT count(*) FROM reliable_dispatch_v1`); got != "0" {
					t.Fatal("oversized command reserved", got)
				}
				if got := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, res.CommandID); got != "queued" {
					t.Fatal("oversized command lost", got)
				}
				return
			}
			if n != 1 || err != nil {
				t.Fatal(n, err)
			}
			list := c.verifyServerFrame(c.readFrame(), sid)
			var items []map[string]json.RawMessage
			if err = json.Unmarshal(list, &items); err != nil || len(items) != 1 {
				t.Fatal(err)
			}
			digest, err := wire.PayloadDigest(0, list, "")
			if err != nil {
				t.Fatal(err)
			}
			// Same complete command-ledger fields as Android DeviceSessionLoop. Use the
			// maximum configured scope sizes, not only this fixture's short strings.
			wrapped := map[string]any{"protocol": wire.ReliableProtocol, "scope": strings.Repeat("s", 128), "pairingIncarnation": strings.Repeat("p", 128), "deviceId": strings.Repeat("d", 64), "tokenVersion": 2147483647, "commandId": res.CommandID, "type": 203, "epoch": items[0]["epoch"], "originalTs": items[0]["originalCreatedAt"], "originalTtlMillis": 9007199254740991, "payload": json.RawMessage(list), "payloadDigest": digest}
			canonical, err := wire.ReliableCanonical(testJSON(wrapped))
			if err != nil || len(canonical) > wire.ReliableMaxEventBytes {
				t.Fatalf("receiver command budget exceeded: %d %v", len(canonical), err)
			}
		})
	}
}

func TestReliableCommandProfileRejectsBeforeReservation(t *testing.T) {
	cases := []string{`{"type":203,"value":1,"value":2}`, `{"type":203,"value":1e0}`, `{"type":203,"value":"\ufffd"}`, `{"type":203,"value":` + strings.Repeat("[", 31) + `1` + strings.Repeat("]", 31) + `}`}
	for i, payload := range cases {
		t.Run(fmt.Sprint(i), func(t *testing.T) {
			ctx := context.Background()
			a, m, _, _ := reliableFixture(t)
			tx, err := a.db.Tx(ctx)
			if err != nil {
				t.Fatal(err)
			}
			id := wire.NewUUID()
			if err = a.db.InsertCommand(ctx, tx, sqlite.Command{CommandID: id, Target: m.deviceID, CommandType: 203, Payload: payload, State: "queued", RiskClass: "L0", CreatedAt: time.Now()}); err != nil {
				t.Fatal(err)
			}
			if err = tx.Commit(); err != nil {
				t.Fatal(err)
			}
			if n, err := a.hub.DispatchQueued(ctx, m.deviceID); n != 0 || err == nil {
				t.Fatal("noninteroperable command sent", n, err)
			}
			if got := reliableCount(t, a, `SELECT count(*) FROM reliable_dispatch_v1`); got != "0" {
				t.Fatal("invalid command reserved", got)
			}
			if got := reliableCount(t, a, `SELECT epoch FROM commands WHERE command_id=?`, id); got != "0" {
				t.Fatal("invalid command assigned epoch", got)
			}
		})
	}
}
func TestReliableEnableRequiresCompleteHandler(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	if err := a.hub.EnableSyntheticReliableIngest(context.Background(), "synthetic-gateway", map[string]string{m.deviceID: "synthetic-pairing-v1"}, sqlite.DefaultReliableLimits(), nil); err == nil {
		t.Fatal("partial capability enabled")
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM sqlite_master WHERE name LIKE 'reliable_%'`); got != "0" {
		t.Fatal("failed enable wrote namespace", got)
	}
}

func TestReliableCaptureNeverEntersInbox(t *testing.T) {
	for _, payload := range []string{
		`[{"type":101,"messageList":[{"itemMessageList":[{"text":"synthetic-capture-body"}]}]}]`,
		`[{"type":101,"subMessageList":[]}]`,
		`[{"type":101,"capture":{"version":1}},{"type":301}]`,
	} {
		t.Run(payload, func(t *testing.T) {
			a, m, c, sid := reliableFixture(t)
			e := reliableEvent(t, m, "", "report", payload)
			sendReliable(t, c, sid, e, false)
			_ = c.conn.SetReadDeadline(time.Now().Add(2 * time.Second))
			if _, _, err := c.conn.ReadMessage(); err == nil {
				t.Error("capture report received a reliable ACK")
			}
			if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "0" {
				t.Errorf("capture payload entered durable reliable inbox: %s rows", got)
			}
		})
	}
}
