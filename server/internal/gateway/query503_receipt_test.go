package gateway_test

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

const signed503Body = `[{"type":503,"name":"local-fixture","corporation":"","alias":"","gender":"","job":"","phone":"","showName":"","sumInfo":"","workSign":""}]`

func read503Ack(t *testing.T, c *deviceClient, sid, id, phase, event, digest string) {
	t.Helper()
	for i := 0; i < 5; i++ {
		env := c.readFrame()
		raw := c.verifyServerFrame(env, sid)
		if strings.Contains(string(raw), `"journal_replay"`) {
			continue
		}
		var items []struct {
			Type   int    `json:"type"`
			Phase  string `json:"queryReceipt"`
			Event  string `json:"eventId"`
			Digest string `json:"payloadDigest"`
		}
		meta, e := env.V2Meta()
		if e != nil {
			t.Fatal(e)
		}
		if json.Unmarshal(raw, &items) != nil || len(items) != 1 || env.SocketType != 3 || meta.CommandID != id || items[0].Type != 503 || items[0].Phase != phase || items[0].Event != event || items[0].Digest != digest {
			t.Fatalf("wrong ACK: %s", raw)
		}
		return
	}
	t.Fatal("no receipt")
}

func TestQuery503DispatchVersionAndActualFailureWithoutBody(t *testing.T) {
	a := newTestApp(t)
	ctx := context.Background()
	q, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = a.apiSrv.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	m := a.pairDevice(t)
	c, sid := openPairingTestSession(t, a, m, 1)
	submitted, e := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: 503, Payload: `{"type":503}`})
	if e != nil {
		t.Fatal(e)
	}
	if n, e := a.hub.DispatchQueued(ctx, m.deviceID); e != nil || n != 1 {
		t.Fatal("dispatch", n, e)
	}
	env := c.readFrame()
	raw := c.verifyServerFrame(env, sid)
	if !strings.Contains(string(raw), `"queryReceiptVersion":1`) {
		t.Fatal("missing version", string(raw))
	}
	id := submitted.CommandID
	if _, e = a.pipeline.HandleResultFromTarget(ctx, m.deviceID, id, &wire.ExecResult{Type: 503, ErrorCode: 0, TimeCost: 999}); e == nil {
		t.Fatal("legacy result bypassed durable receipt")
	}
	// A missing timeCost is not interpreted as a real zero duration.
	c.send(c.buildFrame(3, json.RawMessage(`[{"type":503,"errorCode":1}]`), id, nil))
	valid := c.buildFrame(3, json.RawMessage(`[{"type":503,"errorCode":1,"errorReason":"local fixture unavailable","timeCost":21}]`), id, nil)
	event, digest := frame503Identity(t, valid)
	c.send(valid)
	read503Ack(t, c, sid, id, "result", event, digest)
	cmd, _, e := a.db.GetCommand(ctx, id)
	if e != nil || cmd.State != "failed" {
		t.Fatal("real failure lost", cmd.State, e)
	}
	rows, e := a.db.QueryDump(ctx, `SELECT count(*) FROM query_retention_v1`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal("failure invented body", rows, e)
	}
}
func frame503Identity(t *testing.T, frame []byte) (string, string) {
	t.Helper()
	env, e := wire.DecodeEnvelope(frame)
	if e != nil {
		t.Fatal(e)
	}
	meta, e := env.V2Meta()
	if e != nil {
		t.Fatal(e)
	}
	digest, e := wire.PayloadDigest(env.EncryptType, env.List, env.EncryptedList)
	if e != nil {
		t.Fatal(e)
	}
	return meta.EventID, digest
}

func TestQuery503SignedDurableBodyResultAndReconnectProbe(t *testing.T) {
	a := newTestApp(t)
	ctx := context.Background()
	q, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = a.apiSrv.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	m := a.pairDevice(t)
	c, sid := openV2Session(t, a, m, 2, 0, 0, 1)
	id := wire.NewUUID()
	if e = a.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: m.deviceID, CommandType: 503, Payload: `{"type":503}`, State: "running", CreatedAt: time.Now().UTC()}); e != nil {
		t.Fatal(e)
	}
	body := c.buildFrame(2, json.RawMessage(signed503Body), id, nil)
	// Digest confirmation binds the actual ciphertext frame, not a reconstructed
	// plaintext bean (the reconnect probe must retain this original identity).
	be, _ := wire.DecodeEnvelope(body)
	bm, _ := be.V2Meta()
	cipher, e := wire.SealList(c.sessionKey(sid), wire.GCMNonce(bm.EventID), wire.GCMAAD(bm.Seq, bm.EventID, bm.Ts), []byte(signed503Body))
	if e != nil {
		t.Fatal(e)
	}
	cd, _ := wire.PayloadDigest(2, nil, cipher)
	bm.HMAC, e = wire.ComputeHMAC(c.tokenHex, id, bm.EventID, bm.Seq, bm.Ts, bm.Nonce, cd)
	if e != nil {
		t.Fatal(e)
	}
	var enc map[string]any
	json.Unmarshal(body, &enc)
	delete(enc, "list")
	enc["encryptType"] = 2
	enc["encryptedList"] = cipher
	enc["meta"] = bm
	body, e = json.Marshal(enc)
	if e != nil {
		t.Fatal(e)
	}
	bodyEvent, bodyDigest := frame503Identity(t, body)
	c.send(body)
	read503Ack(t, c, sid, id, "body", bodyEvent, bodyDigest)
	cmd, _, e := a.db.GetCommand(ctx, id)
	if e != nil || cmd.State != "running" {
		t.Fatal("body is not execution", cmd.State, e)
	}
	if _, e = a.db.Exec(ctx, `CREATE TRIGGER fail503result BEFORE INSERT ON query503_receipt_v1 WHEN NEW.phase='result' BEGIN SELECT RAISE(ABORT,'result-fault');END`); e != nil {
		t.Fatal(e)
	}
	c.send(c.buildFrame(3, json.RawMessage(`[{"type":503,"errorCode":0,"timeCost":947}]`), id, nil))
	c.send(c.buildFrame(2, json.RawMessage(`[{"type":101,"list":[]}]`), "", nil))
	waitFor(t, 3*time.Second, func() (bool, string) {
		r, e := a.db.QueryDump(ctx, `SELECT count(*) FROM outbox WHERE kind='report'`)
		return e == nil && r[0][0] == "1", ""
	})
	cmd, _, e = a.db.GetCommand(ctx, id)
	if e != nil || cmd.State != "running" {
		t.Fatal("result committed before receipt", cmd.State, e)
	}
	if _, e = a.db.Exec(ctx, `DROP TRIGGER fail503result`); e != nil {
		t.Fatal(e)
	}
	result := c.buildFrame(3, json.RawMessage(`[{"type":503,"errorCode":0,"timeCost":947,"successList":[],"failList":[]}]`), id, nil)
	resultEvent, resultDigest := frame503Identity(t, result)
	c.send(result)
	read503Ack(t, c, sid, id, "result", resultEvent, resultDigest)
	cmd, _, e = a.db.GetCommand(ctx, id)
	if e != nil || cmd.State != "succeeded" {
		t.Fatal(cmd.State, e)
	}
	rows, e := a.db.QueryDump(ctx, `SELECT payload FROM outbox WHERE command_id=?`, id)
	if e != nil || len(rows) != 1 || !strings.Contains(rows[0][0], `"timeCost":947`) {
		t.Fatal("actual timeCost lost", rows, e)
	}
	c.conn.Close()
	c, sid = openPairingTestSession(t, a, m, 1)
	before, e := a.db.QueryDump(ctx, `SELECT count(*) FROM query503_receipt_v1`)
	if e != nil {
		t.Fatal(e)
	}
	for _, p := range []struct{ phase, event, digest string }{{"body", bodyEvent, bodyDigest}, {"result", resultEvent, resultDigest}} {
		list, _ := json.Marshal([]map[string]any{{"type": 904, "request": "query503_receipt_v1", "phase": p.phase, "eventId": p.event, "payloadDigest": p.digest}})
		c.send(c.buildFrame(2, list, id, nil))
		read503Ack(t, c, sid, id, p.phase, p.event, p.digest)
	}
	after, e := a.db.QueryDump(ctx, `SELECT count(*) FROM query503_receipt_v1`)
	if e != nil || before[0][0] != after[0][0] {
		t.Fatal("probe added receipt", e)
	}
	rows, e = a.db.QueryDump(ctx, `SELECT count(*) FROM outbox WHERE command_id=?`, id)
	if e != nil || rows[0][0] != "1" {
		t.Fatal("probe replayed execution", rows, e)
	}
	changedBody := strings.Replace(signed503Body, "local-fixture", "different-fixture", 1)
	c.send(c.buildFrame(2, json.RawMessage(changedBody), id, nil))
	c.send(c.buildFrame(2, json.RawMessage(`[{"type":101,"list":[]}]`), "", nil))
	waitFor(t, 3*time.Second, func() (bool, string) {
		r, e := a.db.QueryDump(ctx, `SELECT count(*) FROM outbox WHERE kind='report'`)
		return e == nil && r[0][0] == "2", ""
	})
	rows, e = a.db.QueryDump(ctx, `SELECT data_state,delivery_state FROM query_retention_v1 WHERE command_id=?`, id)
	if e != nil || rows[0][0] != "conflict" || rows[0][1] != "suppressed" {
		t.Fatal("actual conflicting body did not suppress", rows, e)
	}
	owner, found, e := a.db.CurrentPairingOwnerTx(ctx, nil, m.deviceID)
	if e != nil || !found {
		t.Fatal(e)
	}
	confirmed, e := q.Query503ReceiptProbe(sqlite.WithPairingOwner(ctx, owner), m.deviceID, id, "result", resultEvent, resultDigest, time.Now().UTC())
	if e == nil || confirmed {
		t.Fatal("result confirmation ignored conflicting body")
	}
}

func TestQuery503SignedRejectsPartialCommitAndJournalSuccess(t *testing.T) {
	a := newTestApp(t)
	ctx := context.Background()
	q, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = a.apiSrv.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	m := a.pairDevice(t)
	c, sid := openV2Session(t, a, m, 0, 0, 0, 1)
	id := wire.NewUUID()
	if e = a.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: m.deviceID, CommandType: 503, Payload: `{"type":503}`, State: "running", CreatedAt: time.Now().UTC()}); e != nil {
		t.Fatal(e)
	}
	// A success result without a committed body is not evidence of success.
	c.send(c.buildFrame(3, json.RawMessage(`[{"type":503,"errorCode":0,"timeCost":55}]`), id, nil))
	c.send(c.buildFrame(2, json.RawMessage(`[{"type":904,"entries":[{"commandId":"`+id+`","outcome":"success"}]}]`), "", nil))
	c.send(c.buildFrame(2, json.RawMessage(`[{"type":101,"list":[]}]`), "", nil))
	waitFor(t, 3*time.Second, func() (bool, string) {
		r, e := a.db.QueryDump(ctx, `SELECT count(*) FROM outbox WHERE kind='report'`)
		return e == nil && r[0][0] == "1", ""
	})
	cmd, _, e := a.db.GetCommand(ctx, id)
	if e != nil || cmd.State != "running" {
		t.Fatal("fabricated result", cmd.State, e)
	}
	if _, e = a.db.Exec(ctx, `CREATE TRIGGER fail503 BEFORE INSERT ON query503_receipt_v1 BEGIN SELECT RAISE(ABORT,'receipt-fault');END`); e != nil {
		t.Fatal(e)
	}
	c.send(c.buildFrame(2, json.RawMessage(signed503Body), id, nil))
	c.send(c.buildFrame(2, json.RawMessage(`[{"type":101,"list":[]}]`), "", nil))
	waitFor(t, 3*time.Second, func() (bool, string) {
		r, e := a.db.QueryDump(ctx, `SELECT count(*) FROM outbox WHERE kind='report'`)
		return e == nil && r[0][0] == "2", ""
	})
	rows, e := a.db.QueryDump(ctx, `SELECT count(*) FROM query_retention_v1`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal("partial body", rows, e)
	}
	if _, e = a.db.Exec(ctx, `DROP TRIGGER fail503`); e != nil {
		t.Fatal(e)
	}
	valid := c.buildFrame(2, json.RawMessage(signed503Body), id, nil)
	event, digest := frame503Identity(t, valid)
	c.send(valid)
	// If any rejected phase had emitted a legacy ACK it would precede this ACK.
	read503Ack(t, c, sid, id, "body", event, digest)
}
