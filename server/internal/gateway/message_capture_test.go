package gateway_test

import (
	"bytes"
	"cn.worktool.open/server/internal/admin"
	"cn.worktool.open/server/internal/api"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"
)

// Fixture bytes are exported by actual Android factory + codec, not reconstructed here.
// Only server business clocks are aligned; signed transport continues using real time.
func TestCaptureActualAndroidProducerSignedWSAndHTTP(t *testing.T) {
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
	now := time.UnixMilli(body.Capture.Observed)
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
	m := a.pairDevice(t)
	bindPairingTestRobot(t, a, m.deviceID, "capture-robot")
	var mu sync.Mutex
	var received []byte
	var eventHeader string
	var callbackCount int
	receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		mu.Lock()
		received = append([]byte(nil), raw...)
		eventHeader = r.Header.Get("X-WT-Observation-Event")
		callbackCount++
		mu.Unlock()
		var ts int64
		json.Unmarshal([]byte(r.Header.Get("X-WT-Timestamp")), &ts)
		if !api.VerifySign("local-secret", ts, raw, r.Header.Get("X-WT-Signature")) {
			t.Error("invalid callback signature")
		}
		w.WriteHeader(200)
	}))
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
	event := wire.NewUUID()
	list := append([]byte("["), payload...)
	list = append(list, ']')
	sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, list, func(meta *wire.FrameMeta) { meta.EventID = event })
	marker := readCaptureMarker(t, c, sid)
	if marker.EventID != event || marker.PayloadDigest != sqlite.CaptureReceiptDigest(payload) {
		t.Fatal("actual producer encrypted receipt mismatch")
	}
	awaitSignedHeartbeat(t, a, c)
	if reliableCount(t, a, `SELECT count(*) FROM d2_message_capture_observations_v1 WHERE event_id=?`, event) != "1" {
		t.Fatal("actual producer not admitted")
	}
	if reliableCount(t, a, `SELECT count(*) FROM outbox`) != "0" {
		t.Fatal("private generic outbox")
	}
	w, e := api.NewOutboxWorker(a.db, api.OutboxConfig{CallbackSecret: "local-secret", Now: func() time.Time { return now }}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.QueryRetention = q
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	// The authorized callback sees the same raw Android item bytes and event.
	mu.Lock()
	callbackMatches := bytes.Equal(payload, received) && eventHeader == event && callbackCount == 1
	mu.Unlock()
	if !callbackMatches {
		t.Fatal("actual callback bytes, event, or delivery count mismatch")
	}
	r = call("GET", "/api/v1/admin/message-observations?target="+m.deviceID, nil)
	var page sqlite.CapturePage
	if r.Code != http.StatusOK || r.Header().Get("Cache-Control") != "no-store" ||
		json.Unmarshal(r.Body.Bytes(), &page) != nil || page.Target != m.deviceID ||
		len(page.Items) != 1 || !page.Items[0].BodyAvailable || len(page.Items[0].Body) != 0 ||
		page.Items[0].EventID != event || page.Items[0].DeliveryState != "delivered" {
		t.Fatal("admin metadata did not report the actual delivered event without its body", r.Code)
	}
	for _, privateField := range []string{`"titleList"`, `"messageList"`, `"nameList"`, `"itemMessageList"`} {
		if strings.Contains(r.Body.String(), privateField) {
			t.Fatal("admin metadata exposed observation content")
		}
	}
	r = call("GET", "/api/v1/admin/message-observations/"+event+"/body?target="+m.deviceID, nil)
	var observation sqlite.CaptureObservation
	if r.Code != http.StatusOK || r.Header().Get("Cache-Control") != "no-store" ||
		json.Unmarshal(r.Body.Bytes(), &observation) != nil || observation.DeviceID != m.deviceID ||
		observation.EventID != event || observation.DataState != "observed" ||
		observation.DeliveryState != "delivered" || !observation.BodyAvailable ||
		!bytes.Equal(payload, observation.Body) {
		t.Fatal("admin explicit body did not return the delivered Android item bytes", r.Code)
	}
}
func TestCaptureMalformedEnvelopeNeverLogsPrivateCanary(t *testing.T) {
	for _, field := range []string{"messageId", "eventId", "commandId", "unknown-meta", "meta-type", "envelope-type"} {
		t.Run(field, func(t *testing.T) {
			a := newTestApp(t)
			capture := &query239CaptureLog{}
			a.hub.Log = capture
			m := a.pairDevice(t)
			c, _ := openPairingTestSession(t, a, m, 1)
			raw := c.buildFrame(2, json.RawMessage(`[{"type":105,"friendName":"local"}]`), "", nil)
			var frame map[string]any
			json.Unmarshal(raw, &frame)
			meta := frame["meta"].(map[string]any)
			canary := "PRIVATE_CAPTURE_CANARY"
			switch field {
			case "messageId":
				frame[field] = canary
			case "eventId", "commandId":
				meta[field] = canary
			case "unknown-meta":
				meta[canary] = canary
			case "meta-type":
				meta["seq"] = canary
			case "envelope-type":
				frame["messageId"] = []string{canary}
			}
			raw, _ = json.Marshal(frame)
			c.send(raw)
			c.expectClose(wire.CloseFrameInvalid)
			if strings.Contains(capture.snapshot(), canary) {
				t.Fatal("private malformed field reached logs")
			}
		})
	}
}
