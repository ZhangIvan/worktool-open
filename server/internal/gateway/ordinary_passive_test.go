package gateway_test

import (
	"cn.worktool.open/server/internal/api"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestOrdinaryPassiveSignedLoopbackAtomicRoute(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	bindPairingTestRobot(t, a, m.deviceID, "signed-passive-robot")
	var mu sync.Mutex
	var bodies []string
	receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		mu.Lock()
		bodies = append(bodies, string(b))
		mu.Unlock()
		w.WriteHeader(200)
	}))
	defer receiver.Close()
	if _, e := a.db.Exec(context.Background(), `INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms) VALUES(?,11,?,1,1)`, "signed-passive-robot", receiver.URL); e != nil {
		t.Fatal(e)
	}
	c, _ := openPairingTestSession(t, a, m, 1)
	item := json.RawMessage(`[{"type":105,"friendName":"local-signed"}]`)
	id := wire.NewUUID()
	c.send(c.buildFrameResigned(wire.SocketMessageList, item, "", func(m *wire.FrameMeta) { m.EventID = id }))
	waitFor(t, 3*time.Second, func() (bool, string) {
		return reliableCount(t, a, `SELECT COUNT(*) FROM inbound_events WHERE event_id=?`, id) == "1", ""
	})
	c.send(c.buildFrameResigned(wire.SocketMessageList, item, "", func(m *wire.FrameMeta) { m.EventID = id }))
	heartbeat := c.buildFrame(wire.SocketHeartbeat, nil, "", nil)
	env, _ := wire.DecodeEnvelope(heartbeat)
	meta, _ := env.V2Meta()
	c.send(heartbeat)
	waitFor(t, 3*time.Second, func() (bool, string) {
		return reliableCount(t, a, `SELECT COUNT(*) FROM inbound_events WHERE event_id=?`, meta.EventID) == "1", ""
	})
	if reliableCount(t, a, `SELECT COUNT(*) FROM outbox WHERE kind='event_callback'`) != "1" {
		t.Fatal("duplicate callback")
	}
	worker, e := api.NewOutboxWorker(a.db, api.OutboxConfig{CallbackSecret: "local-secret"}, newTestLogger(t))
	if e != nil {
		t.Fatal(e)
	}
	if e = worker.DeliverDue(context.Background()); e != nil {
		t.Fatal(e)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(bodies) != 1 || strings.Contains(bodies[0], "_passiveRoute") || !strings.Contains(bodies[0], "local-signed") {
		t.Fatal("wire contract", bodies)
	}
}

func awaitSignedHeartbeat(t *testing.T, a *testApp, c *deviceClient) {
	t.Helper()
	raw := c.buildFrame(wire.SocketHeartbeat, nil, "", nil)
	env, e := wire.DecodeEnvelope(raw)
	if e != nil {
		t.Fatal(e)
	}
	meta, e := env.V2Meta()
	if e != nil {
		t.Fatal(e)
	}
	c.send(raw)
	waitFor(t, 3*time.Second, func() (bool, string) {
		return reliableCount(t, a, `SELECT count(*) FROM inbound_events WHERE event_id=?`, meta.EventID) == "1", ""
	})
}
