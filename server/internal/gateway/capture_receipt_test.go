package gateway_test

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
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

// captureReceiptGoldenFixturePath 指向双端共享 golden 向量（合同 v1.2 §9 F01
// 授权 W3 写入）。该文件同时是 W2（Android）测试的常量来源；root 集成时以
// 独立脚本对 fixture / W2 内嵌常量 / 公式重算做三方逐字节核验——本测试只承担
// 服务端一侧的公式恒等断言，不构成对 W2 侧的跨端背书。
var captureReceiptGoldenFixturePath = filepath.Join("..", "..", "..", "protocol", "fixtures", "capture-receipt-golden.json")

// TestCaptureReceiptGoldenFixtureVector：回执摘要公式对共享 fixture 的原始
// 字节串逐字节恒等（不经过任何 json.Marshal 重排/结构体反序列化）。
// §10.4 纪律：测试内的 W2 形态 builder 与 fixture 字节逐字节对齐（同固定
// observedAt 下必须重现同一串），防止两边各自漂移。
func TestCaptureReceiptGoldenFixtureVector(t *testing.T) {
	raw, e := os.ReadFile(captureReceiptGoldenFixturePath)
	if e != nil {
		t.Fatal(e)
	}
	var fixture struct {
		Plaintext      string `json:"plaintext"`
		ExpectedDigest string `json:"expectedDigest"`
	}
	if e = json.Unmarshal(raw, &fixture); e != nil || fixture.Plaintext == "" || fixture.ExpectedDigest == "" {
		t.Fatal("golden fixture malformed", e)
	}
	if got := sqlite.CaptureReceiptDigest([]byte(fixture.Plaintext)); got != fixture.ExpectedDigest {
		t.Fatalf("golden vector mismatch: formula=%s fixture=%s", got, fixture.ExpectedDigest)
	}
	if builder := string(w2CaptureReceiptBodyAt(t, 1760000000000)); builder != fixture.Plaintext {
		t.Fatalf("W2-form builder drifted from the fixture bytes:\nbuilder=%s\nfixture=%s", builder, fixture.Plaintext)
	}
}

// 与共享 golden fixture（W2 生产形态样本）一致的固定样本值：测试内 W2 形态
// builder 用同值重现 fixture 字节（§10.4 对齐纪律）；grant 也按同值创建。
const captureReceiptProfile = "golden-sample-profile"
const captureReceiptHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
const captureReceiptAppVersion = "1.2.3(400)"
const captureReceiptTitle = "golden-sample-title"

type captureReceiptEnv struct {
	a     *testApp
	m     *deviceMaterial
	q     *sqlite.QueryRetention
	token string
}

// newCaptureReceiptEnv assembles the existing real grant path (admin HTTP API,
// never hand-inserted grants) on the runtime retention assembly.
func newCaptureReceiptEnv(t *testing.T) *captureReceiptEnv {
	t.Helper()
	a := newTestApp(t)
	q, e := a.db.OpenRuntimeQueryRetention(context.Background(), true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	return newCaptureReceiptEnvFor(t, a, q)
}

// newCaptureReceiptEnvFor completes the fixture (policy enable, real pairing,
// bound robot + type11 receiver, authenticated grant) on an already-opened
// retention assembly — used both for the runtime assembly and for synthetic
// keyed-provider assemblies.
func newCaptureReceiptEnvFor(t *testing.T, a *testApp, q *sqlite.QueryRetention) *captureReceiptEnv {
	t.Helper()
	ctx := context.Background()
	if e := q.ConfigureCapture(ctx, true, sqlite.CapturePolicy); e != nil {
		t.Fatal(e)
	}
	if e := a.apiSrv.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	m := a.pairDevice(t)
	bindPairingTestRobot(t, a, m.deviceID, "capture-robot")
	receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(200) }))
	t.Cleanup(receiver.Close)
	if _, e := a.db.Exec(ctx, `INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms)VALUES('capture-robot',11,?,1,1)`, receiver.URL); e != nil {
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
	approval, _ := json.Marshal(map[string]any{"target": m.deviceID, "policy": sqlite.CapturePolicy, "allowVisibleSnapshots": true, "scopeKind": "display_title_class", "allowSameTitleRooms": true, "approvalRef": "capture-receipt-local-approval", "validUntil": time.Now().Add(time.Hour).UnixMilli(), "expectedOwner": info["expectedOwner"], "expectedCallback": info["expectedCallback"], "profileId": captureReceiptProfile, "profileHash": captureReceiptHash, "appVersion": captureReceiptAppVersion, "roomType": 1, "title": captureReceiptTitle})
	if r = call("POST", "/api/v1/admin/message-observations/grants", approval); r.Code != 201 {
		t.Fatal(r.Code, r.Body.String())
	}
	return &captureReceiptEnv{a: a, m: m, q: q, token: token}
}

// captureReceiptBody builds the SAME logical snapshot in a NON-W2 form (Go
// map serialization: alphabetical key order + HTML escaping of '<'). Its
// parsed content matches the W2 sample exactly while its bytes differ — used
// to prove the raw-byte storage/digest paths never re-serialize.
func captureReceiptBody(t *testing.T) json.RawMessage {
	t.Helper()
	sender, featureHeader, featureFinal := 0, 0, 2
	raw, e := json.Marshal(map[string]any{
		"type": 101, "roomType": 1, "titleList": []string{captureReceiptTitle},
		"messageList": []any{map[string]any{
			"sender": sender, "textType": 1, "nameList": []string{"golden-sample-name"},
			"itemMessageList": []any{
				map[string]any{"feature": featureHeader, "text": "golden < header"},
				map[string]any{"feature": featureFinal, "text": "golden < final text"},
			},
		}},
		"capture": map[string]any{
			"version": 1, "scopeKind": "display_title_class", "semantics": "visible_incoming_text_snapshot",
			"profileId": captureReceiptProfile, "profileHash": captureReceiptHash,
			"appVersion": captureReceiptAppVersion, "observedAt": time.Now().UnixMilli(),
		},
	})
	if e != nil {
		t.Fatal(e)
	}
	return raw
}

// w2CaptureReceiptBodyAt serializes exactly like the W2 production client
// (contract v1.3 §10.3/§10.4 discipline): Kotlin declaration order — the
// messageList item puts itemMessageList BEFORE nameList and the capture
// header starts version,semantics,scopeKind — kotlinx.serialization-style no
// HTML escaping, and a literal '<' in the final text to anchor the escaping
// difference. §10.4: test client models must use this form (or the fixture
// bytes themselves); self-invented canonical shapes are forbidden. Since
// v1.3 §10.1 the server stores these raw bytes verbatim, so admission
// marker, stored-body probe and the client's local digest all share them.
func w2CaptureReceiptBodyAt(t *testing.T, observedAt int64) json.RawMessage {
	t.Helper()
	sender, featureHeader, featureFinal := 0, 0, 2
	type w2Item struct {
		Feature *int   `json:"feature"`
		Text    string `json:"text"`
	}
	type w2Message struct {
		Sender   *int     `json:"sender"`
		TextType int      `json:"textType"`
		Items    []w2Item `json:"itemMessageList"`
		Names    []string `json:"nameList"`
	}
	type w2Header struct {
		Version     int    `json:"version"`
		Semantics   string `json:"semantics"`
		ScopeKind   string `json:"scopeKind"`
		ProfileID   string `json:"profileId"`
		ProfileHash string `json:"profileHash"`
		AppVersion  string `json:"appVersion"`
		ObservedAt  int64  `json:"observedAt"`
	}
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if e := enc.Encode(struct {
		Type     int         `json:"type"`
		RoomType int         `json:"roomType"`
		Titles   []string    `json:"titleList"`
		Messages []w2Message `json:"messageList"`
		Capture  w2Header    `json:"capture"`
	}{
		Type: 101, RoomType: 1, Titles: []string{captureReceiptTitle},
		Messages: []w2Message{{
			Sender: &sender, TextType: 1,
			Items: []w2Item{{Feature: &featureHeader, Text: "golden < header"}, {Feature: &featureFinal, Text: "golden < final text"}},
			Names: []string{"golden-sample-name"},
		}},
		Capture: w2Header{
			Version: 1, Semantics: "visible_incoming_text_snapshot", ScopeKind: "display_title_class",
			ProfileID: captureReceiptProfile, ProfileHash: captureReceiptHash,
			AppVersion: captureReceiptAppVersion, ObservedAt: observedAt,
		},
	}); e != nil {
		t.Fatal(e)
	}
	return bytes.TrimSpace(buf.Bytes())
}

func w2CaptureReceiptBody(t *testing.T) json.RawMessage {
	t.Helper()
	return w2CaptureReceiptBodyAt(t, time.Now().UnixMilli())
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
		// payloadDigest may legitimately be empty/omitted (v1.1 §8: retained
		// body already cleared) — callers assert its presence per case.
		if json.Unmarshal(raw, &items) != nil || len(items) != 1 || env.SocketType != wire.SocketRawConfirm || meta.CommandID != "" ||
			items[0].Type != 101 || items[0].CaptureReceipt != "admitted" || items[0].EventID == "" || items[0].DataState == "" {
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

// observationBody returns the retained stored body byte string — since
// v1.3 §10.1/F08 this is the RAW decrypted item bytes verbatim.
func observationBody(t *testing.T, a *testApp, event string) string {
	t.Helper()
	rows, e := a.db.QueryDump(context.Background(), `SELECT body FROM d2_message_capture_observations_v1 WHERE event_id=?`, event)
	if e != nil || len(rows) != 1 {
		t.Fatal("observation body missing", event, e)
	}
	return rows[0][0]
}

func TestCaptureReceiptAdmissionMarkerSignedWS(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	// Deliberately NON-W2 raw bytes (Go map serialization: alphabetical key
	// order + HTML escaping — same parsed content, different bytes than the
	// W2 form): every raw-byte path must follow the client's exact bytes.
	body := captureReceiptBody(t)
	event := wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	marker := readCaptureMarker(t, c, sid)
	rowDigest, rowState := observationRow(t, env.a, event)
	if marker.EventID != event || marker.DataState != rowState || rowState != "observed" {
		t.Fatalf("marker/row mismatch marker=%+v row=(%s,%s)", marker, rowDigest, rowState)
	}
	// F01（v1.2 §9）：回执摘要 = 纯公式 over **当次发送的原始字节**。
	clientDigest := sqlite.CaptureReceiptDigest(body)
	if marker.PayloadDigest != clientDigest {
		t.Fatalf("receipt digest drift: marker=%s client-raw-formula=%s", marker.PayloadDigest, clientDigest)
	}
	// F08（v1.3 §10.1）：存储 body = 原始字节逐字入库（无 canonical 重排），
	// 且探针口径的存储串摘要与 marker 摘要同源。若服务端在任何一侧做了
	// json.Marshal 重排，存储串将不等于发送字节，断言即失败。
	stored := observationBody(t, env.a, event)
	if stored != string(body) {
		t.Fatalf("stored body is not the raw decrypted bytes (F08 violation):\nstored=%s\nsent  =%s", stored, body)
	}
	if marker.PayloadDigest != sqlite.CaptureReceiptDigest([]byte(stored)) {
		t.Fatal("marker digest and stored-body digest disagree on the same byte basis")
	}
	// Decoupling from the keyed/HMAC stored observation digest still holds.
	if marker.PayloadDigest == rowDigest {
		t.Fatal("receipt digest still coupled to the keyed stored digest")
	}
	t.Logf("capture_receipt_v1 admission digest eventId=%s receiptDigest(raw)=%s storedDigest(keyed)=%s", event, marker.PayloadDigest, rowDigest)
	// Duplicate resend (same event, same bytes) re-answers with the same identity.
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	dup := readCaptureMarker(t, c, sid)
	if dup.EventID != event || dup.PayloadDigest != clientDigest || dup.DataState != "observed" {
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
	// answered with dataState=conflict and, per v1.1 §8.3, the receipt digest
	// of the CURRENT inbound (conflicting) body — not the original one —
	// before the existing identity-conflict close.
	// map 形态 body 中 '<' 被 Go 序列化转义为 \u003c，按实际字节替换。
	conflicting := bytes.Replace(body, []byte("golden \\u003c final text"), []byte("divergent final text"), 1)
	if string(conflicting) == string(body) {
		t.Fatal("conflicting body replacement did not match any bytes")
	}
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(conflicting)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	conflict := readCaptureMarker(t, c, sid)
	// F01（v1.2 §9 §8.3）：conflict marker 回执摘要 = 当次入站（冲突帧）原始
	// 字节的纯公式值，而非原 observation 的摘要。
	if conflict.EventID != event || conflict.DataState != "conflict" || conflict.PayloadDigest != sqlite.CaptureReceiptDigest(conflicting) || conflict.PayloadDigest == first.PayloadDigest {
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
	body := w2CaptureReceiptBody(t)
	eventA, eventB := wire.NewUUID(), wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = eventA })
	admissionA := readCaptureMarker(t, c, sid)
	bodyB := w2CaptureReceiptBody(t)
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
	// happened, digest comparison skipped (contract §3), dataState follows the
	// row. §10.5(d) sweep anchor: the cleanup path erases the RAW-stored body
	// (JSON-transparent; no string equality involved anywhere).
	rows, e := env.a.db.QueryDump(context.Background(), `SELECT id FROM d2_message_capture_grants_v1 WHERE target=? AND revoked=0`, env.m.deviceID)
	if e != nil || len(rows) != 1 {
		t.Fatal(e)
	}
	if e = env.q.RevokeCaptureGrant(context.Background(), rows[0][0], time.Now().UTC()); e != nil {
		t.Fatal(e)
	}
	if observationBody(t, env.a, eventA) != "" {
		t.Fatal("revocation sweep did not clear the raw-stored body")
	}
	probe(eventA, strings.Repeat("d4", 32)) // deliberately wrong digest: body is gone
	revoked := readCaptureMarker(t, c, sid)
	if revoked.EventID != eventA || revoked.DataState != "revoked" || revoked.PayloadDigest != "" {
		t.Fatalf("post-revoke probe mismatch %+v", revoked)
	}
}

// TestCaptureReceiptLegacyCanonicalRowConflictsConservatively（合同 v1.3
// §10.2 已知边界锚定）：v1.3 之前入库的历史行为 canonical 重排串（存储摘要
// 亦基于 canonical）。跨版本重放同 (target,eventId) 的**原始字节**帧时，字
// 节差异会被误判为 conflict——保守失败：不清伪数据、body 逻辑擦除、回
// dataState=conflict marker（端侧按 §2 记 EXPIRED 收口）、不重写历史行摘要。
func TestCaptureReceiptLegacyCanonicalRowConflictsConservatively(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	ctx := context.Background()
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	// W2 生产形态帧（原始字节）——v1.3 服务端按原始字节入库。
	body := w2CaptureReceiptBody(t)
	event := wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	admission := readCaptureMarker(t, c, sid)
	storedRaw := observationBody(t, env.a, event)
	if storedRaw != string(body) {
		t.Fatal("precondition: v1.3 row must store the raw bytes")
	}
	// 把该行改写成「v1.3 之前的 legacy 形态」：body=Go canonical 重排串
	//（json.Marshal：结构体键序 + HTML 转义），digest=对 canonical 串取的
	// keyed 存储摘要（历史行的真实口径）。schema/其余列不动（§10.2 不重写
	// 历史行）。
	var legacy any
	if e := json.Unmarshal(body, &legacy); e != nil {
		t.Fatal(e)
	}
	canonical, e := json.Marshal(legacy)
	if e != nil {
		t.Fatal(e)
	}
	if canonical == nil || string(canonical) == storedRaw {
		t.Fatal("canonical re-marshal unexpectedly equals the W2 raw bytes; boundary test is vacuous")
	}
	legacyDigest, e := env.q.DigestBytes(append([]byte("incoming-text-snapshot-v1:"), canonical...))
	if e != nil {
		t.Fatal(e)
	}
	if _, e = env.a.db.Exec(ctx, `UPDATE d2_message_capture_observations_v1 SET body=?,digest=? WHERE event_id=?`, string(canonical), legacyDigest, event); e != nil {
		t.Fatal(e)
	}
	// 重放同 eventId 的同一原始字节帧：digest(raw) ≠ 行内 legacy digest
	//（canonical 口径）→ 字节差异被保守误判为 conflict（§10.2 已知行为）。
	// 内容其实相同——这正是该边界的本质：误判不损数据、不伪造，端侧按 §2
	// conflict 语义 EXPIRED 收口。
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	conflict := readCaptureMarker(t, c, sid)
	if conflict.EventID != event || conflict.DataState != "conflict" || conflict.PayloadDigest != sqlite.CaptureReceiptDigest(body) {
		t.Fatalf("legacy-boundary conflict marker mismatch %+v", conflict)
	}
	// 与原 admission 同一入站字节 → 同一回执摘要（§8.3：conflict 取当次入站）。
	if conflict.PayloadDigest != admission.PayloadDigest {
		t.Fatal("conflict marker must carry the current inbound raw digest (same bytes as the original admission)")
	}
	c.expectClose(wire.CloseSeqOrEventID)
	// 保守收口：body 擦除、data_state=conflict、历史行 digest 不被重写。
	digestAfter, stateAfter := observationRow(t, env.a, event)
	if stateAfter != "conflict" || observationBody(t, env.a, event) != "" {
		t.Fatalf("conservative close-out missing: state=%s body-present=%v", stateAfter, observationBody(t, env.a, event) != "")
	}
	if digestAfter != legacyDigest {
		t.Fatal("legacy row digest must not be rewritten across the boundary")
	}
}

func TestCaptureReceiptProbeIsSelectOnly(t *testing.T) {
	env := newCaptureReceiptEnv(t)
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	body := w2CaptureReceiptBody(t)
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
	body := w2CaptureReceiptBody(t)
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
	body := w2CaptureReceiptBody(t)
	event, other := wire.NewUUID(), wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	admission := readCaptureMarker(t, c, sid)
	bodyB := w2CaptureReceiptBody(t)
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

// TestCaptureReceiptDigestDecoupledFromKeyedStorageProvider（合同 v1.1 §8.5）：
// 显式 keyed HMAC 摘要 provider（与 OpenRuntimeQueryRetention 生产 provider
// 同形）装配下——
//   - admission marker 的回执摘要 == 端侧纯公式值（≠ 存储 HMAC 摘要）；
//   - 活 body 探针以纯公式值命中，应答摘要同为纯公式值；
//   - body 清理（撤销）后探针仍回 marker，payloadDigest 省略/为空；
//   - 存储摘要/provider 完全不动（行内仍是 keyed 值）。
func TestCaptureReceiptDigestDecoupledFromKeyedStorageProvider(t *testing.T) {
	a := newTestApp(t)
	ctx := context.Background()
	// 引导持久普通 D2 runtime（ConfigureCapture 的前置）；其自身 provider 亦为
	// keyed，本用例随后叠加显式构造的 keyed synthetic provider 模拟生产形态
	//（cohort 沿用 runtime 已落的边界，不做回溯导入）。
	if _, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", ""); e != nil {
		t.Fatal(e)
	}
	rows, e := a.db.QueryDump(ctx, `SELECT cohort_start FROM query_retention_config_v1 WHERE id=1`)
	if e != nil || len(rows) != 1 {
		t.Fatal(e)
	}
	cohort, e := strconv.ParseInt(rows[0][0], 10, 64)
	if e != nil {
		t.Fatal(e)
	}
	key := make([]byte, 32)
	if _, e := rand.Read(key); e != nil { // 合成测试密钥，非任何真实凭据
		t.Fatal(e)
	}
	q, e := a.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{
		CohortStart: time.UnixMilli(cohort),
		Digest: func(b []byte) (string, error) {
			mac := hmac.New(sha256.New, key)
			mac.Write(b)
			return hex.EncodeToString(mac.Sum(nil)), nil
		},
	})
	if e != nil {
		t.Fatal(e)
	}
	env := newCaptureReceiptEnvFor(t, a, q)
	c, sid := openPairingTestSession(t, env.a, env.m, 1)
	body := w2CaptureReceiptBody(t)
	event := wire.NewUUID()
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
	admission := readCaptureMarker(t, c, sid)
	clientDigest := sqlite.CaptureReceiptDigest(body)
	rowDigest, rowState := observationRow(t, env.a, event)
	if rowState != "observed" || rowDigest == clientDigest || len(rowDigest) != 64 {
		t.Fatalf("fixture is not actually keyed: row=%s client=%s", rowDigest, clientDigest)
	}
	if admission.PayloadDigest != clientDigest || admission.PayloadDigest == rowDigest {
		t.Fatalf("admission marker digest not decoupled: marker=%s client=%s row=%s", admission.PayloadDigest, clientDigest, rowDigest)
	}
	// 活 body 探针：以端侧纯公式值命中，应答摘要同为纯公式值。
	probeList, _ := json.Marshal([]map[string]any{{"type": 904, "request": "capture_receipt_v1", "eventId": event, "payloadDigest": clientDigest}})
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, probeList, nil)
	hit := readCaptureMarker(t, c, sid)
	if hit.EventID != event || hit.DataState != "observed" || hit.PayloadDigest != clientDigest || hit.PayloadDigest == rowDigest {
		t.Fatalf("live-body probe digest not decoupled: %+v row=%s", hit, rowDigest)
	}
	// 撤销（body 清理）后：探针仍回 marker，payloadDigest 省略/空。
	grants, e := env.a.db.QueryDump(context.Background(), `SELECT id FROM d2_message_capture_grants_v1 WHERE target=? AND revoked=0`, env.m.deviceID)
	if e != nil || len(grants) != 1 {
		t.Fatal(e)
	}
	if e = env.q.RevokeCaptureGrant(context.Background(), grants[0][0], time.Now().UTC()); e != nil {
		t.Fatal(e)
	}
	clearedList, _ := json.Marshal([]map[string]any{{"type": 904, "request": "capture_receipt_v1", "eventId": event, "payloadDigest": clientDigest}})
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, clearedList, nil)
	cleared := readCaptureMarker(t, c, sid)
	if cleared.EventID != event || cleared.DataState != "revoked" || cleared.PayloadDigest != "" {
		t.Fatalf("cleared-body probe must omit the digest: %+v", cleared)
	}
	// 存储摘要/provider 未被触碰：行内摘要仍是 keyed 值。
	if afterDigest, _ := observationRow(t, env.a, event); afterDigest != rowDigest {
		t.Fatalf("stored digest changed: %s -> %s", rowDigest, afterDigest)
	}
}
