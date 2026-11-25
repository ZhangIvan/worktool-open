package gateway_test

import (
	"cn.worktool.open/server/internal/api"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"net/http"
	"sync/atomic"
	"testing"
)

func TestCaptureBodyRejectsSignedPlaintextDespiteValidGrant(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	c, _ := openPairingTestSession(t, env.a, env.m, 1)
	required, err := env.a.db.EncryptionRequired(context.Background())
	if err != nil || required {
		t.Fatal("fixture must exercise optional global encryption", err)
	}
	raw := c.buildFrame(wire.SocketMessageList, json.RawMessage("["+string(captureReceiptBody(t))+"]"), "", nil)
	envelope, err := wire.DecodeEnvelope(raw)
	if err != nil {
		t.Fatal(err)
	}
	meta, err := envelope.V2Meta()
	if err != nil {
		t.Fatal(err)
	}
	event := meta.EventID
	c.send(raw)
	c.expectClose(wire.CloseFrameInvalid)
	for _, table := range []string{"d2_message_capture_observations_v1", "outbox", "commands"} {
		if n := reliableCount(t, env.a, "SELECT count(*) FROM "+table); n != "0" {
			t.Fatal("plaintext created work", table, n)
		}
	}
	if n := reliableCount(t, env.a, `SELECT count(*) FROM inbound_events WHERE event_id=?`, event); n != "0" {
		t.Fatal("plaintext entered generic inbox")
	}
}

type captureCountingTransport struct{ calls atomic.Int64 }

func (c *captureCountingTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	c.calls.Add(1)
	return http.DefaultTransport.RoundTrip(r)
}
func TestCaptureTransportGateEncryptedCallbackAndOrdinary101(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	counter := &captureCountingTransport{}
	worker, err := api.NewOutboxWorker(env.a.db, api.OutboxConfig{CallbackSecret: "synthetic-callback-secret", Client: &http.Client{Transport: counter}}, newTestLogger(t))
	if err != nil {
		t.Fatal(err)
	}
	worker.QueryRetention = env.q
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	raw := c.buildFrame(wire.SocketMessageList, json.RawMessage("["+string(captureReceiptBody(t))+"]"), "", nil)
	c.send(raw)
	c.expectClose(wire.CloseFrameInvalid)
	if err = worker.DeliverDue(context.Background()); err != nil {
		t.Fatal(err)
	}
	if counter.calls.Load() != 0 {
		t.Fatal("plaintext capture caused callback")
	}
	c, sid = openPairingTestSession(t, env.a, env.m, 1)
	body := captureReceiptBody(t)
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), nil)
	marker := readCaptureMarker(t, c, sid)
	if marker.DataState != "observed" {
		t.Fatal("encrypted body not admitted")
	}
	if err = worker.DeliverDue(context.Background()); err != nil {
		t.Fatal(err)
	}
	if counter.calls.Load() != 1 {
		t.Fatal("encrypted callback absent")
	}
	// Ordinary101 event remains independent of capture transport approval.
	c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(`[{"type":101,"groupName":"synthetic-event","roomType":1,"memberList":["synthetic"]}]`), "", nil))
	awaitSignedHeartbeat(t, env.a, c)
	if n := reliableCount(t, env.a, `SELECT count(*) FROM outbox WHERE kind='event_callback'`); n != "1" {
		t.Fatal("ordinary plaintext101 was hijacked", n)
	}
}
