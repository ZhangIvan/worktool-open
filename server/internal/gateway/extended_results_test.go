package gateway_test

import (
	"bytes"
	"cn.worktool.open/server/internal/api"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"compress/gzip"
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
)

func TestExtendedQueriesSignedSocketProducerConsumer(t *testing.T) {
	for _, typ := range []int{508, 514} {
		t.Run(map[int]string{508: "multi", 514: "log"}[typ], func(t *testing.T) {
			a := newTestApp(t)
			ctx := context.Background()
			q, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", "", false, true, true)
			if e != nil {
				t.Fatal(e)
			}
			if e = a.apiSrv.EnableQueryRetention(q); e != nil {
				t.Fatal(e)
			}
			m := a.pairDevice(t)
			bindPairingTestRobot(t, a, m.deviceID, "result-robot")
			var mu sync.Mutex
			var bodies [][]byte
			r := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				b, _ := io.ReadAll(r.Body)
				mu.Lock()
				bodies = append(bodies, b)
				mu.Unlock()
				w.WriteHeader(200)
			}))
			defer r.Close()
			cb := 11
			if typ == 514 {
				cb = 1
			}
			if _, e = a.db.Exec(ctx, `INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms)VALUES('result-robot',?,?,1,1)`, cb, r.URL); e != nil {
				t.Fatal(e)
			}
			c, sid := openPairingTestSession(t, a, m, 1)
			payload, _ := json.Marshal(map[string]int{"type": typ})
			submitted, e := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: typ, Payload: string(payload)})
			if e != nil {
				t.Fatal(e)
			}
			id := submitted.CommandID
			stored, _, e := a.db.GetCommand(ctx, id)
			if e != nil || bytes.Contains([]byte(stored.Payload), []byte("queryResultVersion")) {
				t.Fatal("version must come from real dispatch", e)
			}
			if n, e := a.hub.DispatchQueued(ctx, m.deviceID); e != nil || n != 1 {
				t.Fatal("actual dispatch", n, e)
			}
			dispatched := c.readFrame()
			actual := c.verifyServerFrame(dispatched, sid)
			frameMeta, e := dispatched.V2Meta()
			if e != nil || frameMeta.CommandID != id || !bytes.Contains(actual, []byte(`"queryResultVersion":1`)) {
				t.Fatal("missing actual versioned dispatch", e)
			}
			result := map[string]any{"epoch": 1, "type": typ, "errorCode": 0, "timeCost": 17, "errorReason": "PRIVATE_SENTINEL"}
			if typ == 508 {
				c.send(c.buildFrame(2, json.RawMessage(`[{"type":501,"queryResultVersion":1,"resultItemIndex":0,"groupName":"g","groupOwner":"o","groupAnnouncement":"","nameList":[]}]`), id, nil))
				awaitSignedHeartbeat(t, a, c)
				meta, _ := json.Marshal(map[string]any{"dispatchId": id, "query508": map[string]any{"version": 1, "emittedItemCount": 1, "coverage": "unverified"}})
				result["metaJson"] = string(meta)
			} else {
				var b bytes.Buffer
				z := gzip.NewWriter(&b)
				z.Write([]byte("redacted"))
				z.Close()
				log := base64.StdEncoding.EncodeToString(b.Bytes())
				meta, _ := json.Marshal(map[string]any{"dispatchId": id, "excludedSensitiveLines": 0, "compression": "gzip", "encoding": "base64", "charset": "utf-8", "originalBytes": 8, "compressedBytes": b.Len(), "payloadBytes": len(log), "truncated": false})
				result["log"] = log
				result["metaJson"] = string(meta)
			}
			originalMeta := result["metaJson"].(string)
			for _, kind := range []string{"missing", "wrong", "duplicate"} {
				var metadata map[string]any
				json.Unmarshal([]byte(originalMeta), &metadata)
				if kind == "missing" {
					delete(metadata, "dispatchId")
				} else {
					metadata["dispatchId"] = "other-command"
				}
				badMeta, _ := json.Marshal(metadata)
				if kind == "duplicate" {
					badMeta = append([]byte(`{"dispatchId":"`+id+`",`), badMeta[1:]...)
				}
				result["metaJson"] = string(badMeta)
				bad, _ := json.Marshal([]any{result})
				c.send(c.buildFrame(3, bad, id, nil))
				awaitSignedHeartbeat(t, a, c)
				cmd, _, e := a.db.GetCommand(ctx, id)
				if e != nil || cmd.State != "dispatched" {
					t.Fatal("invalid receipt changed actual state", kind, e)
				}
			}
			result["metaJson"] = originalMeta
			raw, _ := json.Marshal([]any{result})
			c.send(c.buildFrame(3, raw, id, nil))
			awaitSignedHeartbeat(t, a, c)
			cmd, _, e := a.db.GetCommand(ctx, id)
			if e != nil || cmd.State != "succeeded" {
				t.Fatal("signed actual receipt", cmd.State, e)
			}
			w, e := api.NewOutboxWorker(a.db, api.OutboxConfig{CallbackSecret: "local-secret"}, newTestLogger(t))
			if e != nil {
				t.Fatal(e)
			}
			w.QueryRetention = q
			if e = w.DeliverDue(ctx); e != nil {
				t.Fatal(e)
			}
			mu.Lock()
			defer mu.Unlock()
			if len(bodies) != 1 || bytes.Contains(bodies[0], []byte("PRIVATE_SENTINEL")) {
				t.Fatal("controlled callback count/privacy", len(bodies))
			}
		})
	}
}
func TestExtendedQueriesRefuseReliableDispatch(t *testing.T) {
	a := newTestApp(t)
	ctx := context.Background()
	q, e := a.db.OpenRuntimeQueryRetention(ctx, true, "", "", false, true, true)
	if e != nil {
		t.Fatal(e)
	}
	if e = a.apiSrv.EnableQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	m := a.pairDevice(t)
	bindPairingTestRobot(t, a, m.deviceID, "ordinary-only")
	if _, e = a.db.Exec(ctx, `INSERT INTO openapi_callbacks(robot_id,type,callback_url,created_ms,updated_ms)VALUES('ordinary-only',11,'http://127.0.0.1/unused',1,1),('ordinary-only',1,'http://127.0.0.1/unused',1,1)`); e != nil {
		t.Fatal(e)
	}
	if e = a.hub.EnableSyntheticReliableIngest(ctx, "synthetic-gateway", map[string]string{m.deviceID: "synthetic-pairing-v1"}, sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); e != nil {
		t.Fatal(e)
	}
	_, _ = openReliableSession(t, a, m, 2, 0, 0, 1)
	for _, typ := range []int{508, 514} {
		payload, _ := json.Marshal(map[string]int{"type": typ})
		submitted, e := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: typ, Payload: string(payload)})
		if e != nil {
			t.Fatal(e)
		}
		if n, e := a.hub.DispatchQueued(ctx, m.deviceID); e == nil || n != 0 {
			t.Fatal("unsupported reliable dispatch", n, e)
		}
		cmd, _, e := a.db.GetCommand(ctx, submitted.CommandID)
		if e != nil || cmd.State != "queued" {
			t.Fatal("unsupported dispatch mutated command", e)
		}
	}
}
