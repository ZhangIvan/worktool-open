package gateway_test

import (
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"
)

func encryptionSetting(t *testing.T, a *testApp, value string) {
	t.Helper()
	_, err := a.db.Exec(context.Background(), `CREATE TABLE IF NOT EXISTS admin_settings(key TEXT PRIMARY KEY,value TEXT NOT NULL,updated_ms INTEGER NOT NULL); INSERT INTO admin_settings VALUES('comm_encryption_enabled',?,0) ON CONFLICT(key) DO UPDATE SET value=excluded.value`, value)
	if err != nil {
		t.Fatal(err)
	}
}
func TestEncryptionPolicyRejectsHelloWithoutCapability(t *testing.T) {
	for _, value := range []string{"1", "corrupt"} {
		t.Run(value, func(t *testing.T) {
			a := newTestApp(t)
			m := a.pairDevice(t)
			encryptionSetting(t, a, value)
			u, pub, _, _ := a.createSession(t, m, nil)
			c := dialV2(t, u, m, pub, m.tokenHex, 1)
			ts := time.Now().UnixMilli()
			event := wire.NewUUID()
			nonce, _ := wire.RandomHex(16)
			mac, _ := wire.ComputeHMAC(c.tokenHex, "", event, 1, ts, nonce, wire.EmptyPayloadDigest)
			c.send(testJSON(map[string]any{"type": "hello", "deviceId": m.deviceID, "tokenVersion": 1, "lastEpoch": 0, "lastReceivedSeq": 0, "capabilities": map[string]any{"clientVersion": "test", "encryptTypeMax": 0, "commands": []int{502}}, "meta": wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1, EventID: event, TokenVersion: 1}}))
			c.expectClose(wire.CloseFrameInvalid)
			if a.hub.HasActiveSession(m.deviceID) {
				t.Fatal("rejected hello published online")
			}
		})
	}
}
func TestEncryptionPolicyRejectsPlainBusinessAndAllowsControl(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	encryptionSetting(t, a, "1")
	c, _ := openV2Session(t, a, m, 2, 0, 0, 1)
	c.send(c.buildFrame(wire.SocketHeartbeat, nil, "", nil))
	c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(`[{"type":102,"groupName":"synthetic"}]`), "", nil))
	c.expectClose(wire.CloseFrameInvalid)
	rows, e := a.db.OutboxByStatus(context.Background(), "pending")
	if e != nil || len(rows) != 0 {
		t.Fatalf("plaintext had effect %d %v", len(rows), e)
	}
}
func TestEncryptionPolicyToggleBlocksExistingLowCapabilityDispatch(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, _ := openV2Session(t, a, m, 0, 0, 0, 1)
	defer c.conn.Close()
	waitFor(t, time.Second, func() (bool, string) { return a.hub.HasActiveSession(m.deviceID), "" })
	encryptionSetting(t, a, "1")
	r, e := a.pipeline.Submit(context.Background(), scheduler.SubmitRequest{Target: m.deviceID, CommandType: 502, Payload: `{"type":502}`})
	if e != nil {
		t.Fatal(e)
	}
	if n, e := a.hub.DispatchQueued(context.Background(), m.deviceID); e == nil || n != 0 {
		t.Fatalf("unprotected dispatch %d %v", n, e)
	}
	cmd, _, _ := a.db.GetCommand(context.Background(), r.CommandID)
	if cmd.State != "queued" {
		t.Fatal(cmd.State)
	}
	encryptionSetting(t, a, "0")
	if n, e := a.hub.DispatchQueued(context.Background(), m.deviceID); e != nil || n != 1 {
		t.Fatalf("disabled compatibility %d %v", n, e)
	}
	frame := c.readFrame()
	meta, _ := frame.V2Meta()
	if frame.EncryptType != 0 || meta.Seq != 2 {
		t.Fatalf("blocked send consumed sequence: %d", meta.Seq)
	}
}
func TestEncryptionPolicyEncryptedDispatchAndInbound(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	encryptionSetting(t, a, "1")
	c, sid := openV2Session(t, a, m, 2, 0, 0, 1)
	r, e := a.pipeline.Submit(context.Background(), scheduler.SubmitRequest{Target: m.deviceID, CommandType: 502, Payload: `{"type":502}`})
	if e != nil {
		t.Fatal(e)
	}
	if _, e = a.hub.DispatchQueued(context.Background(), m.deviceID); e != nil {
		t.Fatal(e)
	}
	f := c.readFrame()
	if f.EncryptType != 2 {
		t.Fatal("plaintext output")
	}
	c.verifyServerFrame(f, sid)
	body := json.RawMessage(`[{"type":502,"errorCode":1,"errorReason":"synthetic rejection","timeCost":7}]`)
	raw := c.buildFrame(3, body, r.CommandID, nil)
	env, _ := wire.DecodeEnvelope(raw)
	meta, _ := env.V2Meta()
	sealed, e := wire.SealList(c.sessionKey(sid), wire.GCMNonce(meta.EventID), wire.GCMAAD(meta.Seq, meta.EventID, meta.Ts), body)
	if e != nil {
		t.Fatal(e)
	}
	digest, _ := wire.PayloadDigest(2, nil, sealed)
	meta.HMAC, _ = wire.ComputeHMAC(c.tokenHex, r.CommandID, meta.EventID, meta.Seq, meta.Ts, meta.Nonce, digest)
	env.List = nil
	env.EncryptType = 2
	env.EncryptedList = sealed
	env.MetaRaw = testJSON(meta)
	c.send(testJSON(env))
	waitFor(t, 3*time.Second, func() (bool, string) {
		cmd, ok, _ := a.db.GetCommand(context.Background(), r.CommandID)
		return ok && cmd.State == "failed", ""
	})
}
func TestEncryptionPolicyV1RejectedBeforeDeviceRegistration(t *testing.T) {
	a := newTestApp(t)
	encryptionSetting(t, a, "1")
	resp, e := http.Get(a.httpSrv.URL + "/webserver/wework/policy-v1")
	if e != nil {
		t.Fatal(e)
	}
	defer resp.Body.Close()
	if resp.StatusCode != 403 {
		t.Fatalf("status %d", resp.StatusCode)
	}
	_, found, e := a.db.GetDevice(context.Background(), "v1:policy-v1")
	if e != nil || found {
		t.Fatal("v1 registered despite policy")
	}
}
func TestDispatchFiltersExpiredBeforeScannerAndPreservesTieOrder(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	now := time.Now().UTC()
	a.pipeline.Now = func() time.Time { return now }
	var ids []string
	for i := 0; i < 3; i++ {
		r, e := a.pipeline.Submit(context.Background(), scheduler.SubmitRequest{Target: m.deviceID, CommandType: 502, Payload: `{"type":502}`})
		if e != nil {
			t.Fatal(e)
		}
		ids = append(ids, r.CommandID)
	}
	if _, e := a.db.Exec(context.Background(), `UPDATE commands SET created_at=? WHERE command_id=?`, now.Add(-25*time.Hour).UnixMilli(), ids[0]); e != nil {
		t.Fatal(e)
	}
	c, _ := openV2Session(t, a, m, 0, 0, 0, 1)
	waitFor(t, time.Second, func() (bool, string) {
		cmd, _, _ := a.db.GetCommand(context.Background(), ids[2])
		return cmd.State == "dispatched", ""
	})
	n, e := a.hub.DispatchQueued(context.Background(), m.deviceID)
	if e != nil || n != 0 {
		t.Fatalf("dispatch count %d %v", n, e)
	}
	for _, want := range ids[1:] {
		f := c.readFrame()
		meta, _ := f.V2Meta()
		if meta.CommandID != want {
			t.Fatalf("FIFO mismatch got=%s want=%s ids=%v", meta.CommandID, want, ids)
		}
	}
	cmd, _, _ := a.db.GetCommand(context.Background(), ids[0])
	if cmd.State != "queued" {
		t.Fatal("dispatch inferred expired outcome")
	}
	cancelled, e := a.pipeline.ScanQueuedTTL(context.Background(), scheduler.QueuedTTLDefault)
	if e != nil || len(cancelled) != 1 || !strings.EqualFold(cancelled[0], ids[0]) {
		t.Fatalf("scanner %v %v", cancelled, e)
	}
}
