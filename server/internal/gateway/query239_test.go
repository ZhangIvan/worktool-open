package gateway_test

import (
	"cn.worktool.open/server/internal/api"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestQuery239SignedBodyWaitsForActualResultThenTypeZeroHTTP(t *testing.T) {
	a := newTestApp(t)
	capture := &query239CaptureLog{}
	a.hub.Log = capture
	ctx := context.Background()
	q, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", "", true)
	if e != nil {
		t.Fatal(e)
	}
	if e = a.apiSrv.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	m := a.pairDevice(t)
	bindPairingTestRobot(t, a, m.deviceID, "qr-robot")
	var mu sync.Mutex
	var bodies []string
	r := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		mu.Lock()
		bodies = append(bodies, string(b))
		mu.Unlock()
		w.WriteHeader(200)
	}))
	defer r.Close()
	if _, e = a.db.Exec(ctx, `INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms) VALUES('qr-robot',0,?,1,1)`, r.URL); e != nil {
		t.Fatal(e)
	}
	c, _ := openPairingTestSession(t, a, m, 1)
	id := wire.NewUUID()
	if e = a.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: m.deviceID, CommandType: 239, Payload: `{"type":239}`, State: "running", CreatedAt: time.Now()}); e != nil {
		t.Fatal(e)
	}
	c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(`[{"type":504,"extraText":"239","groupName":"g","qrcode":"local-code"}]`), id, nil))
	awaitSignedHeartbeat(t, a, c)
	row, e := q.Record(ctx, m.deviceID, id, time.Now(), true)
	if e != nil || row.DataState != "provisional" {
		t.Fatal("body admission", row, e)
	}
	if logs := capture.snapshot(); strings.Contains(logs, "未消费载荷 type=504") || strings.Contains(logs, "项入回调 outbox") || !strings.Contains(logs, "事件旁路已接纳") {
		t.Fatal("misleading admission log", logs)
	}

	worker, e := api.NewOutboxWorker(a.db, api.OutboxConfig{CallbackSecret: "local-secret"}, newTestLogger(t))
	if e != nil {
		t.Fatal(e)
	}
	worker.QueryRetention = q
	if e = worker.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	mu.Lock()
	n := len(bodies)
	mu.Unlock()
	if n != 0 {
		t.Fatal("body-only callback")
	}
	c.send(c.buildFrame(3, json.RawMessage(`[{"type":239,"errorCode":0,"timeCost":432}]`), id, nil))
	awaitSignedHeartbeat(t, a, c)
	cmd, _, e := a.db.GetCommand(ctx, id)
	if e != nil || cmd.State != "succeeded" {
		t.Fatal("actual receipt", cmd.State, e)
	}
	if e = worker.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(bodies) != 1 || !strings.Contains(bodies[0], `"type":0`) || !strings.Contains(bodies[0], id) || !strings.Contains(bodies[0], "local-code") {
		t.Fatal("callback", bodies)
	}
}

type query239CaptureLog struct {
	mu    sync.Mutex
	lines []string
}

func (l *query239CaptureLog) Printf(format string, args ...any) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.lines = append(l.lines, fmt.Sprintf(format, args...))
}
func (l *query239CaptureLog) snapshot() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return strings.Join(l.lines, "\n")
}
