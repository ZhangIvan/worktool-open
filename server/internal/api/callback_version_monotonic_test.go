package api

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strconv"
	"sync/atomic"
	"testing"
)

// Same-millisecond A->B->A must not resurrect an already-frozen callback grant.
// Registration uses the authenticated real HTTP handler and actual probe server.
func TestCallbackVersionSameMillisecondABARejectsFrozenRoute(t *testing.T) {
	f := newOpenAPIFixture(t)
	ctx := queryPairFixture(t, f.db, "callback-version-device", f.robot, *f.now)
	setEventSwitches(t, f.db, true, true)
	var deliveries atomic.Int64
	receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-WT-Signature") != "" {
			deliveries.Add(1)
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"code":0}`))
	}))
	defer receiver.Close()
	update := func(method, path string, seq int) int64 {
		t.Helper()
		body, _ := json.Marshal(map[string]any{"type": 11, "callBackUrl": receiver.URL + path})
		status, env := f.rest(t, method, "callbacks", string(body), map[string]string{"Idempotency-Key": fmt.Sprintf("synthetic-callback-version-%d", seq)})
		if status != http.StatusOK || codeOf(t, env) != 0 {
			t.Fatalf("callback registration rejected: %d %v", status, env)
		}
		rows, e := f.db.QueryDump(context.Background(), `SELECT updated_ms FROM openapi_callbacks WHERE robot_id=? AND type=11`, f.robot)
		if e != nil || len(rows) != 1 {
			t.Fatal(rows, e)
		}
		version, e := strconv.ParseInt(rows[0][0], 10, 64)
		if e != nil {
			t.Fatal(e)
		}
		return version
	}
	first := update(http.MethodPost, "/a", 1)
	handled, dup, conflict, _, e := f.api.HandleOrdinaryPassiveFrame(ctx, "callback-version-device", "", "synthetic-frozen-event", "synthetic-digest", json.RawMessage(passiveEvent))
	if e != nil || !handled || dup || conflict {
		t.Fatal("failed to freeze actual event route", handled, dup, conflict, e)
	}
	if passiveCount(t, f.db, "outbox") != "1" {
		t.Fatal("fixture has no actual frozen callback")
	}
	// f.now intentionally stays exactly constant; there is no sleep to hide ABA.
	second := update(http.MethodPut, "/b", 2)
	third := update(http.MethodPut, "/a", 3)
	if !(first < second && second < third) {
		t.Errorf("callback version must increase despite identical clock: %d -> %d -> %d", first, second, third)
	}
	worker, e := NewOutboxWorker(f.db, OutboxConfig{CallbackSecret: "synthetic-callback-version-secret", Now: f.api.Now}, nil)
	if e != nil {
		t.Fatal(e)
	}
	if e = worker.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if got := deliveries.Load(); got != 0 {
		t.Errorf("old frozen route resurrected after same-clock A->B->A: %d private callback(s)", got)
	}
	rows, e := f.db.QueryDump(context.Background(), `SELECT status FROM outbox`)
	if e != nil || len(rows) != 1 || rows[0][0] == "delivered" {
		t.Errorf("revoked old grant was not held/suppressed: %v %v", rows, e)
	}
}
