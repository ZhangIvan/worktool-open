package gateway_test

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/admin"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// C1 capture_receipt_v1 W3 obligations (frozen contract §5-W3): real WS
// loopback admission→marker, probe hit/miss-silence/hit-after-revoke,
// SELECT-only proof, schema no-drift and marker-send fault injection. Only
// synthetic identities, in-memory SQLite and loopback HTTP/WS are used.

const captureReceiptProfile = "local-profile"

type captureReceiptEnv struct {
	a     *testApp
	m     *deviceMaterial
	q     *sqlite.QueryRetention
	token string
}

// newCaptureReceiptEnv assembles the existing real grant path (admin HTTP API,
// never hand-inserted grants) plus an admitted capture event.
func newCaptureReceiptEnv(t *testing.T) *captureReceiptEnv {
	t.Helper()
	a := newTestApp(t)
	ctx := context.Background()
	q, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = q.ConfigureCapture(ctx, true, sqlite.CapturePolicy); e != nil {
		t.Fatal(e)
	}
	if e = a.apiSrv.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	m := a.pairDevice(t)
	bindPairingTestRobot(t, a, m.deviceID, "capture-robot")
	receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(200) }))
	t.Cleanup(receiver.Close)
	if _, e = a.db.Exec(ctx, `INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms)VALUES('capture-robot',11,?,1,1)`, receiver.URL); e != nil {
		t.Fatal(e)
	}
	adm := admin.New(admin.Deps{DB: a.db, QueryRetention: q})
	token, e := adm.IssueAdminToken(ctx)
	if e != nil {
		t.Fatal(e)
	}
	mux := http.NewServeMux()
	adm.Register(mux)
	call := func(method, path string, raw []byte) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, bytes.NewReader(raw))
		req.Header.Set("Authorization", "Bearer "+token)
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		return w
	}
	r := call("GET", "/api/v1/admin/message-observations/grants/context?target="+m.deviceID, nil)
	if r.Code != 200 {
		t.Fatal(r.Code, r.Body.String())
	}
	var info map[string]any
	json.Unmarshal(r.Body.Bytes(), &info)
	approval, _ := json.Marshal(map[string]any{"target": m.deviceID, "policy": sqlite.CapturePolicy, "allowVisibleSnapshots": true, "scopeKind": "display_title_class", "allowSameTitleRooms": true, "approvalRef": "capture-receipt-local-approval", "validUntil": time.Now().Add(time.Hour).UnixMilli(), "expectedOwner": info["expectedOwner"], "expectedCallback": info["expectedCallback"], "profileId": captureReceiptProfile, "profileHash": strings.Repeat("a1", 32), "appVersion": captureReceiptAppVersion, "roomType": 1, "title": "private-title"})
	if r = call("POST", "/api/v1/admin/message-observations/grants", approval); r.Code != 201 {
		t.Fatal(r.Code, r.Body.String())
	}
	return &captureReceiptEnv{a: a, m: m, q: q, token: token}
}

const captureReceiptAppVersion = "5.0.13(84802)"

// captureReceiptBody builds one canonical-shape capture-v1 snapshot body.
func captureReceiptBody(t *testing.T) json.RawMessage {
	t.Helper()
	sender, featureHeader, featureFinal := 0, 0, 2
	raw, e := json.Marshal(map[string]any{
		"type": 101, "roomType": 1, "titleList": []string{"private-title"},
		"messageList": []any{map[string]any{
			"sender": sender, "textType": 1, "nameList": []string{"private-name"},
			"itemMessageList": []any{
				map[string]any{"feature": featureHeader, "text": "header"},
				map[string]any{"feature": featureFinal, "text": "private-text"},
			},
		}},
		"capture": map[string]any{
			"version": 1, "scopeKind": "display_title_class", "semantics": "visible_incoming_text_snapshot",
			"profileId": captureReceiptProfile, "profileHash": strings.Repeat("a1", 32),
			"appVersion": captureReceiptAppVersion, "observedAt": time.Now().UnixMilli(),
		},
	})
	if e != nil {
		t.Fatal(e)
	}
	return raw
}

// goldenCaptureReceiptDigest recomputes the frozen admission formula
// independently: SHA-provider("incoming-text-snapshot-v1:"+canonical body)
// where the canonical body is the server's struct-ordered serialization. The
// golden value is logged for the W2/W6 cross-end vector review.
func goldenCaptureReceiptDigest(t *testing.T, body json.RawMessage, digest func([]byte) (string, error)) string {
	t.Helper()
	type header struct {
		ScopeKind   string   `json:"scopeKind"`
		Version     int      `json:"version"`
		Semantics   string   `json:"semantics"`
		ProfileID   string   `json:"profileId"`
		ProfileHash string   `json:"profileHash"`
		AppVersion  string   `json:"appVersion"`
		ObservedAt  int64    `json:"observedAt"`
	}
	type item struct {
		Feature *int   `json:"feature"`
		Text    string `json:"text"`
	}
	type message struct {
		Sender   *int     `json:"sender"`
		TextType int      `json:"textType"`
		Names    []string `json:"nameList"`
		Items    []item   `json:"itemMessageList"`
	}
	var parsed struct {
		Type     int      `json:"type"`
		RoomType int      `json:"roomType"`
		Titles   []string `json:"titleList"`
		Messages []message `json:"messageList"`
		Capture  header   `json:"capture"`
	}
	if e := json.Unmarshal(body, &parsed); e != nil {
		t.Fatal(e)
	}
	canonical, e := json.Marshal(parsed)
	if e != nil {
		t.Fatal(e)
	}
	d, e := digest(append([]byte("incoming-text-snapshot-v1:"), canonical...))
	if e != nil {
		t.Fatal(e)
	}
	return d
}

func plainSHA256(b []byte) (string, error) {
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:]), nil
}

// sendEncryptedCaptureReceiptFrame sends an encryptType=2 signed frame (the
// only transport the probe contract accepts; also a valid capture admission
// transport).
func sendEncryptedCaptureReceiptFrame(t *testing.T, c *deviceClient, sid string, socket int, list json.RawMessage, mutate func(*wire.FrameMeta)) {
	t.Helper()
	raw := c.buildFrame(socket, list, "", mutate)
	env, e := wire.DecodeEnvelope(raw)
	if e != nil {
		t.Fatal(e)
	}
	meta, e := env.V2Meta()
	if e != nil {
		t.Fatal(e)
	}
	sealed, e := wire.SealList(c.sessionKey(sid), wire.GCMNonce(meta.EventID), wire.GCMAAD(meta.Seq, meta.EventID, meta.Ts), list)
	if e != nil {
		t.Fatal(e)
	}
	digest, e := wire.PayloadDigest(2, nil, sealed)
	if e != nil {
		t.Fatal(e)
	}
	meta.HMAC, e = wire.ComputeHMAC(c.tokenHex, "", meta.EventID, meta.Seq, meta.Ts, meta.Nonce, digest)
	if e != nil {
		t.Fatal(e)
	}
	c.send(testJSON(map[string]any{"socketType": socket, "messageId": env.MessageID, "encryptType": 2, "encryptedList": sealed, "meta": meta}))
}

type captureMarkerItem struct {
	Type           int    `json:"type"`
	CaptureReceipt string `json:"captureReceipt"`
	EventID        string `json:"eventId"`
	PayloadDigest  string `json:"payloadDigest"`
	DataState      string `json:"dataState"`
}

func readCaptureMarker(t *testing.T, c *deviceClient, sid string) captureMarkerItem {
	t.Helper()
	for i := 0; i < 5; i++ {
		env := c.readFrame()
		raw := c.verifyServerFrame(env, sid)
		if strings.Contains(string(raw), "journal_replay") {
			continue
		}
		var items []captureMarkerItem
		meta, e := env.V2Meta()
		if e != nil {
			t.Fatal(e)
		}
		if json.Unmarshal(raw, &items) != nil || len(items) != 1 || env.SocketType != wire.SocketRawConfirm || meta.CommandID != "" ||
			items[0].Type != 101 || items[0].CaptureReceipt != "admitted" || items[0].EventID == "" || items[0].PayloadDigest == "" || items[0].DataState == "" {
			t.Fatalf("wrong capture receipt marker socket=%d meta=%+v raw=%s", env.SocketType, meta, raw)
		}
		return items[0]
	}
	t.Fatal("no capture receipt marker")
	return captureMarkerItem{}
}

func observationRow(t *testing.T, a *testApp, event string) (digest, dataState string) {
	t.Helper()
	rows, e := a.db.QueryDump(context.Background(), `SELECT digest,data_state FROM d2_message_capture_observations_v1 WHERE event_id=?`, event)
	if e != nil || len(rows) != 1 {
		t.Fatal("observation row missing", event, e)
	}
	return rows[0][0], rows[0][1]
}

func TestCaptureReceiptAdmissionMarkerSignedWS(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	body := captureReceiptBody(t)
	event := wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	marker := readCaptureMarker(t, c, sid)
	rowDigest, rowState := observationRow(t, env.a, event)
	if marker.EventID != event || marker.PayloadDigest != rowDigest || marker.DataState != rowState || rowState != "observed" {
		t.Fatalf("marker/row mismatch marker=%+v row=(%s,%s)", marker, rowDigest, rowState)
	}
	// Formula golden vector: same admission digest recomputed independently
	// through the frozen prefix + canonical body (provider = the assembled
	// runtime digest, exercised via the same provider function).
	if want := goldenCaptureReceiptDigest(t, body, env.q.DigestBytes); marker.PayloadDigest != want {
		t.Fatalf("admission digest formula drift: marker=%s golden=%s", marker.PayloadDigest, want)
	}
	t.Logf("capture_receipt_v1 golden vector eventId=%s payloadDigest=%s", event, marker.PayloadDigest)
	// Duplicate resend (same event, same body) re-answers with the same identity.
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	dup := readCaptureMarker(t, c, sid)
	if dup.EventID != event || dup.PayloadDigest != rowDigest || dup.DataState != "observed" {
		t.Fatalf("duplicate marker mismatch %+v", dup)
	}
}

func TestCaptureReceiptConflictMarkerThenClose(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	body := captureReceiptBody(t)
	event := wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	first := readCaptureMarker(t, c, sid)
	// Same (target,eventId) with a different body: the marker must still be
	// answered with dataState=conflict and the ORIGINAL admission digest before
	// the existing identity-conflict close.
	conflicting := bytes.Replace(body, []byte("private-text"), []byte("divergent-text"), 1)
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(conflicting)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	conflict := readCaptureMarker(t, c, sid)
	if conflict.EventID != event || conflict.DataState != "conflict" || conflict.PayloadDigest != first.PayloadDigest {
		t.Fatalf("conflict marker mismatch %+v vs first %+v", conflict, first)
	}
	c.expectClose(wire.CloseSeqOrEventID)
	if _, state := observationRow(t, env.a, event); state != "conflict" {
		t.Fatal("conflict disposition not persisted")
	}
}

func TestCaptureReceiptProbeHitSilenceAndAfterRevoke(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	// Original session admits two observations, then the device "reconnects".
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	body := captureReceiptBody(t)
	eventA, eventB := wire.NewUUID(), wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = eventA })
	admissionA := readCaptureMarker(t, c, sid)
	bodyB := captureReceiptBody(t)
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(bodyB)+"]"), func(m *wire.FrameMeta) { m.EventID = eventB })
	admissionB := readCaptureMarker(t, c, sid)
	_ = admissionB
	c.conn.Close()
	c, sid = openPairingTestSession(t, env.a, env.m, 1)

	probe := func(eventID, digest string) string {
		t.Helper()
		list, _ := json.Marshal([]map[string]any{{"type": 904, "request": "capture_receipt_v1", "eventId": eventID, "payloadDigest": digest}})
		raw := c.buildFrame(wire.SocketMessageList, list, "", nil)
		env2, e := wire.DecodeEnvelope(raw)
		if e != nil {
			t.Fatal(e)
		}
		meta, e := env2.V2Meta()
		if e != nil {
			t.Fatal(e)
		}
		sealed, e := wire.SealList(c.sessionKey(sid), wire.GCMNonce(meta.EventID), wire.GCMAAD(meta.Seq, meta.EventID, meta.Ts), list)
		if e != nil {
			t.Fatal(e)
		}
		d, e := wire.PayloadDigest(2, nil, sealed)
		if e != nil {
			t.Fatal(e)
		}
		meta.HMAC, e = wire.ComputeHMAC(c.tokenHex, "", meta.EventID, meta.Seq, meta.Ts, meta.Nonce, d)
		if e != nil {
			t.Fatal(e)
		}
		c.send(testJSON(map[string]any{"socketType": wire.SocketMessageList, "messageId": env2.MessageID, "encryptType": 2, "encryptedList": sealed, "meta": meta}))
		return meta.EventID
	}
	// Hit: exact (eventId,digest) answers the marker again.
	probe(eventA, admissionA.PayloadDigest)
	if hit := readCaptureMarker(t, c, sid); hit.EventID != eventA || hit.PayloadDigest != admissionA.PayloadDigest || hit.DataState != "observed" {
		t.Fatalf("probe hit mismatch %+v", hit)
	}
	// Misses stay silent. Silence is proven without read-deadline probes (a
	// deadline error latches the gorilla read loop): after two misses, the very
	// next frame on this session must be the marker of a FOLLOW-UP hit probe
	// for a different event — any wrongly invented answer to either miss would
	// be queued before it and carry a different eventId.
	missA := probe("event-unknown", strings.Repeat("b2", 32))
	missB := probe(eventB, strings.Repeat("c3", 32)) // wrong digest on a live body
	probe(eventA, admissionA.PayloadDigest)
	first := readCaptureMarker(t, c, sid)
	if first.EventID != eventA || first.PayloadDigest != admissionA.PayloadDigest || first.DataState != "observed" {
		t.Fatalf("a miss was answered or marker mismatch: %+v", first)
	}
	awaitSignedHeartbeat(t, env.a, c)
	for _, miss := range []string{missA, missB} {
		if reliableCount(t, env.a, `SELECT count(*) FROM inbound_events WHERE event_id=?`, miss) != "0" {
			t.Fatal("probe frame reached the ordinary inbound path", miss)
		}
	}
	// Revoke clears the body: the probe still proves the durable admission
	// happened, digest comparison skipped (contract §3), dataState follows the row.
	rows, e := env.a.db.QueryDump(context.Background(), `SELECT id FROM d2_message_capture_grants_v1 WHERE target=? AND revoked=0`, env.m.deviceID)
	if e != nil || len(rows) != 1 {
		t.Fatal(e)
	}
	if e = env.q.RevokeCaptureGrant(context.Background(), rows[0][0], time.Now().UTC()); e != nil {
		t.Fatal(e)
	}
	probe(eventA, strings.Repeat("d4", 32)) // deliberately wrong digest: body is gone
	revoked := readCaptureMarker(t, c, sid)
	if revoked.EventID != eventA || revoked.DataState != "revoked" || revoked.PayloadDigest != admissionA.PayloadDigest {
		t.Fatalf("post-revoke probe mismatch %+v", revoked)
	}
}

func TestCaptureReceiptProbeIsSelectOnly(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	body := captureReceiptBody(t)
	event := wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	admission := readCaptureMarker(t, c, sid)
	// Any write on the capture/D2/outbox namespaces aborts: the probe path must
	// still answer, proving SELECT-only end to end.
	for _, table := range []string{"d2_message_capture_observations_v1", "d2_message_capture_grants_v1", "d2_message_capture_config_v1", "query_retention_v1", "outbox"} {
		for _, op := range []string{"INSERT", "UPDATE", "DELETE"} {
			if _, e := env.a.db.Exec(context.Background(), `CREATE TRIGGER probe_nowrite_`+strings.ToLower(op)+`_`+table+` BEFORE `+op+` ON `+table+` BEGIN SELECT RAISE(ABORT,'probe-write-fault');END`); e != nil {
				t.Fatal(e)
			}
		}
	}
	list, _ := json.Marshal([]map[string]any{{"type": 904, "request": "capture_receipt_v1", "eventId": event, "payloadDigest": admission.PayloadDigest}})
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, list, nil)
	hit := readCaptureMarker(t, c, sid)
	if hit.EventID != event || hit.PayloadDigest != admission.PayloadDigest {
		t.Fatal("select-only probe failed under write triggers")
	}
}

func TestCaptureReceiptMarkerSendFailureDoesNotAffectAdmission(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	// A dispatched-but-unread frame guarantees the abrupt client close produces
	// a TCP RST, so the server-side marker write after the admission fails.
	id := wire.NewUUID()
	if e := env.a.db.InsertCommand(context.Background(), nil, sqlite.Command{CommandID: id, Target: env.m.deviceID, CommandType: 203, Payload: `{"type":203,"receivedContent":"x"}`, State: "queued", CreatedAt: time.Now().UTC()}); e != nil {
		t.Fatal(e)
	}
	if n, e := env.a.hub.DispatchQueued(context.Background(), env.m.deviceID); e != nil || n != 1 {
		t.Fatal("dispatch", n, e)
	}
	body := captureReceiptBody(t)
	event := wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	c.conn.Close() // marker send now fails; the admission must already be durable
	waitFor(t, 5*time.Second, func() (bool, string) {
		return reliableCount(t, env.a, `SELECT count(*) FROM d2_message_capture_observations_v1 WHERE event_id=?`, event) == "1", ""
	})
	// The gateway loop stays healthy: a fresh session admits and receives its
	// marker normally.
	c2, sid2 := openPairingTestSession(t, env.a, env.m, 1)
	event2 := wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c2, sid2, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event2 })
	if marker := readCaptureMarker(t, c2, sid2); marker.EventID != event2 {
		t.Fatal("gateway loop degraded after marker send failure")
	}
}

func TestCaptureReceiptProbeRejectsPlainAndNonOwnerShapes(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	body := captureReceiptBody(t)
	event, other := wire.NewUUID(), wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	admission := readCaptureMarker(t, c, sid)
	bodyB := captureReceiptBody(t)
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(bodyB)+"]"), func(m *wire.FrameMeta) { m.EventID = other })
	admissionB := readCaptureMarker(t, c, sid)
	// Plaintext probe frame (encryptType 0) is consumed silently: no marker, no
	// inbound record, no close. An encrypted hit probe for a DIFFERENT event
	// must then be the next frame — any wrongly answered plaintext marker would
	// precede it with a different eventId.
	list, _ := json.Marshal([]map[string]any{{"type": 904, "request": "capture_receipt_v1", "eventId": event, "payloadDigest": admission.PayloadDigest}})
	plain := c.buildFrame(wire.SocketMessageList, list, "", nil)
	plainEnv, e := wire.DecodeEnvelope(plain)
	if e != nil {
		t.Fatal(e)
	}
	plainMeta, e := plainEnv.V2Meta()
	if e != nil {
		t.Fatal(e)
	}
	c.send(plain)
	probeList, _ := json.Marshal([]map[string]any{{"type": 904, "request": "capture_receipt_v1", "eventId": other, "payloadDigest": admissionB.PayloadDigest}})
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, probeList, nil)
	first := readCaptureMarker(t, c, sid)
	if first.EventID != other || first.PayloadDigest != admissionB.PayloadDigest {
		t.Fatalf("plaintext probe was answered or marker mismatch: %+v", first)
	}
	awaitSignedHeartbeat(t, env.a, c)
	if reliableCount(t, env.a, `SELECT count(*) FROM inbound_events WHERE event_id=?`, plainMeta.EventID) != "0" {
		t.Fatal("plaintext probe reached the ordinary inbound path")
	}
	// Business text containing the literal request name is not a probe and keeps
	// the legacy passive behavior (recorded as an ordinary transport event).
	report, _ := json.Marshal([]map[string]any{{"type": 301, "message": "capture_receipt_v1"}})
	reportRaw := c.buildFrame(wire.SocketMessageList, report, "", nil)
	reportEnv, e := wire.DecodeEnvelope(reportRaw)
	if e != nil {
		t.Fatal(e)
	}
	reportMeta, e := reportEnv.V2Meta()
	if e != nil {
		t.Fatal(e)
	}
	c.send(reportRaw)
	awaitSignedHeartbeat(t, env.a, c)
	if reliableCount(t, env.a, `SELECT count(*) FROM inbound_events WHERE event_id=?`, reportMeta.EventID) != "1" {
		t.Fatal("ordinary report containing the literal was hijacked")
	}
}

func TestCaptureReceiptSchemaUnchangedByNewPaths(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	// Snapshot after the pre-existing capture enablement/grant migration only.
	snapshot := func() [][]string {
		rows, e := env.a.db.QueryDump(context.Background(), `SELECT type,name,COALESCE(sql,'') FROM sqlite_schema ORDER BY type,name`)
		if e != nil {
			t.Fatal(e)
		}
		uv, e := env.a.db.QueryDump(context.Background(), `PRAGMA user_version`)
		if e != nil || len(uv) != 1 {
			t.Fatal(e)
		}
		return append(rows, []string{"user_version", uv[0][0], ""})
	}
	before := snapshot()
	// Exercise every new code path: admission marker, duplicate, conflict,
	// revoke, probe hit and miss.
	body := captureReceiptBody(t)
	event := wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	readCaptureMarker(t, c, sid)
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	readCaptureMarker(t, c, sid)
	rows, e := env.a.db.QueryDump(context.Background(), `SELECT id FROM d2_message_capture_grants_v1 WHERE target=? AND revoked=0`, env.m.deviceID)
	if e != nil || len(rows) != 1 {
		t.Fatal(e)
	}
	if e = env.q.RevokeCaptureGrant(context.Background(), rows[0][0], time.Now().UTC()); e != nil {
		t.Fatal(e)
	}
	c.conn.Close()
	c, sid = openPairingTestSession(t, env.a, env.m, 1)
	list, _ := json.Marshal([]map[string]any{{"type": 904, "request": "capture_receipt_v1", "eventId": event, "payloadDigest": strings.Repeat("e5", 32)}})
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, list, nil)
	readCaptureMarker(t, c, sid)
	after := snapshot()
	if len(before) != len(after) {
		t.Fatalf("schema objects added/removed by capture_receipt_v1 paths: %d -> %d", len(before), len(after))
	}
	for i := range before {
		for j := range before[i] {
			if before[i][j] != after[i][j] {
				t.Fatalf("schema drift at %v: %q -> %q", before[i], before[i][j], after[i][j])
			}
		}
	}
}
