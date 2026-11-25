package gateway_test

import (
	"bytes"
	"cn.worktool.open/server/internal/admin"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"
)

func TestCaptureScopeEncryptedProductionGrantAndRevoke(t *testing.T) {
	payload, e := os.ReadFile("testdata/capture101-actual-producer.json")
	if e != nil {
		t.Fatal(e)
	}
	var body struct {
		RoomType int      `json:"roomType"`
		Titles   []string `json:"titleList"`
		Capture  struct {
			Profile  string `json:"profileId"`
			Hash     string `json:"profileHash"`
			Version  string `json:"appVersion"`
			Observed int64  `json:"observedAt"`
		} `json:"capture"`
	}
	if e = json.Unmarshal(payload, &body); e != nil {
		t.Fatal(e)
	}
	now := time.Now()
	ctx := context.Background()
	a := newTestApp(t)
	q, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = q.ConfigureCapture(ctx, true, sqlite.CapturePolicy, now.Add(-time.Second)); e != nil {
		t.Fatal(e)
	}
	if e = a.apiSrv.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	a.apiSrv.Now = func() time.Time { return now }
	a.hub.SetNow(func() time.Time { return time.Now() })
	m := a.pairDevice(t)
	bindPairingTestRobot(t, a, m.deviceID, "capture-robot")
	receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(200) }))
	defer receiver.Close()
	if _, e = a.db.Exec(ctx, `INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms)VALUES('capture-robot',11,?,1,1)`, receiver.URL); e != nil {
		t.Fatal(e)
	}
	adm := admin.New(admin.Deps{DB: a.db, QueryRetention: q, Now: func() time.Time { return now.Add(-time.Millisecond) }})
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
	approval, _ := json.Marshal(map[string]any{"target": m.deviceID, "policy": sqlite.CapturePolicy, "allowVisibleSnapshots": true, "scopeKind": "display_title_class", "allowSameTitleRooms": true, "approvalRef": "synthetic-local-approval", "validUntil": now.Add(time.Hour).UnixMilli(), "expectedOwner": info["expectedOwner"], "expectedCallback": info["expectedCallback"], "profileId": body.Capture.Profile, "profileHash": body.Capture.Hash, "appVersion": body.Capture.Version, "roomType": body.RoomType, "title": body.Titles[0]})
	if r = call("POST", "/api/v1/admin/message-observations/grants", approval); r.Code != 201 {
		t.Fatal(r.Code, r.Body.String())
	}

	c, sid := openPairingTestSession(t, a, m, 1)
	send := func(list json.RawMessage) {
		env, _ := wire.DecodeEnvelope(c.buildFrame(2, list, "", nil))
		meta, _ := env.V2Meta()
		sealed, e := wire.SealList(c.sessionKey(sid), wire.GCMNonce(meta.EventID), wire.GCMAAD(meta.Seq, meta.EventID, meta.Ts), list)
		if e != nil {
			t.Fatal(e)
		}
		digest, _ := wire.PayloadDigest(2, nil, sealed)
		meta.HMAC, _ = wire.ComputeHMAC(c.tokenHex, "", meta.EventID, meta.Seq, meta.Ts, meta.Nonce, digest)
		c.send(testJSON(map[string]any{"socketType": 2, "messageId": env.MessageID, "encryptType": 2, "encryptedList": sealed, "meta": meta}))
	}
	read := func(nonce string, want int) {
		for i := 0; i < 5; i++ {
			env := c.readFrame()
			raw := c.verifyServerFrame(env, sid)
			if strings.Contains(string(raw), "journal_replay") {
				continue
			}
			var got []struct {
				Nonce, Status              string
				ServerTime, LeaseExpiresAt int64
				Scopes                     []sqlite.CaptureScope
			}
			if json.Unmarshal(raw, &got) != nil || len(got) != 1 {
				t.Fatal("shape")
			}
			v := got[0]
			if env.EncryptType != 2 || v.Nonce != nonce || v.Status != "ok" || v.LeaseExpiresAt-v.ServerTime != 10000 || len(v.Scopes) != want {
				t.Fatalf("scope contract mismatch %s", raw)
			}
			if want == 1 && (v.Scopes[0].Title != body.Titles[0] || !v.Scopes[0].AllowSameTitleRooms) {
				t.Fatal("grant mismatch")
			}
			if want == 1 {
				if path := os.Getenv("WT_CAPTURE_SCOPE_RESPONSE_FIXTURE"); path != "" {
					if e := os.WriteFile(path, raw, 0600); e != nil {
						t.Fatal(e)
					}
				}
			}
			return
		}
		t.Fatal("missing reply")
	}
	before := reliableCount(t, a, `SELECT count(*) FROM inbound_events`)
	request, e := os.ReadFile("testdata/capture-scope-actual-request.json")
	if e != nil {
		t.Fatal(e)
	}
	var requestItems []json.RawMessage
	if e = json.Unmarshal(request, &requestItems); e != nil || len(requestItems) != 1 {
		t.Fatal("actual Android request shape", e)
	}
	nonce, e := sqlite.ParseCaptureScopeRequest(requestItems[0])
	if e != nil {
		t.Fatal(e)
	}
	send(request)
	read(nonce, 1)
	if reliableCount(t, a, `SELECT count(*) FROM inbound_events`) != before || reliableCount(t, a, `SELECT count(*) FROM commands`) != "0" || reliableCount(t, a, `SELECT count(*) FROM outbox`) != "0" {
		t.Fatal("control persisted or scheduled")
	}
	var created map[string]any
	json.Unmarshal(r.Body.Bytes(), &created)
	if e = q.RevokeCaptureGrant(ctx, created["grantId"].(string), time.Now()); e != nil {
		t.Fatal(e)
	}
	send(json.RawMessage(`[{"type":904,"request":"capture_scope_v1","nonce":"` + strings.Repeat("b", 32) + `"}]`))
	read(strings.Repeat("b", 32), 0)
}

func TestCaptureScopePlainRequestRejectedWithoutPersistence(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, _ := openPairingTestSession(t, a, m, 1)
	before := reliableCount(t, a, `SELECT count(*) FROM inbound_events`)
	c.send(c.buildFrame(2, json.RawMessage(`[{"type":904,"request":"capture_scope_v1","nonce":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]`), "", nil))
	_ = c.conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	for {
		_, _, e := c.conn.ReadMessage()
		if e != nil {
			break
		}
	}
	if reliableCount(t, a, `SELECT count(*) FROM inbound_events`) != before || reliableCount(t, a, `SELECT count(*) FROM commands`) != "0" {
		t.Fatal("scope probe persisted")
	}
}
func TestCaptureScopeLegacyUnknownRequestStillRecordsOnlyTransport(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, _ := openPairingTestSession(t, a, m, 1)
	insertPairingTestQuery(t, a, m.deviceID, "legacy-query", "running")
	raw := c.buildFrame(2, json.RawMessage(`[{"type":904,"request":"unknown_capture_probe","nonce":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]`), "", nil)
	env, _ := wire.DecodeEnvelope(raw)
	meta, _ := env.V2Meta()
	c.send(raw)
	awaitSignedHeartbeat(t, a, c)
	if reliableCount(t, a, `SELECT count(*) FROM inbound_events WHERE event_id=?`, meta.EventID) != "1" || reliableCount(t, a, `SELECT state FROM commands WHERE command_id='legacy-query'`) != "running" {
		t.Fatal("legacy probe behavior changed")
	}
}

func TestCaptureScopeBusinessLiteralDoesNotHijackTransport(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, _ := openPairingTestSession(t, a, m, 1)
	// Normal robot report contains the literal as content, not request discriminator.
	raw := c.buildFrame(2, json.RawMessage(`[{"type":301,"message":"capture_scope_v1","nested":{"request":"capture_scope_v1"}}]`), "", nil)
	env, _ := wire.DecodeEnvelope(raw)
	meta, _ := env.V2Meta()
	c.send(raw)
	awaitSignedHeartbeat(t, a, c)
	if reliableCount(t, a, `SELECT count(*) FROM inbound_events WHERE event_id=?`, meta.EventID) != "1" {
		t.Fatal("normal report hijacked")
	}
}
