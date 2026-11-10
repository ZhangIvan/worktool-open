package api

import (
	"bytes"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"compress/gzip"
	"context"
	"encoding/base64"
	"encoding/json"
	"testing"
	"time"
)

func test514Receipt(t *testing.T) json.RawMessage {
	var b bytes.Buffer
	z := gzip.NewWriter(&b)
	z.Write([]byte("redacted log"))
	z.Close()
	v := base64.StdEncoding.EncodeToString(b.Bytes())
	meta, _ := json.Marshal(map[string]any{"dispatchId": "log-command", "compression": "gzip", "encoding": "base64", "charset": "utf-8", "originalBytes": 12, "compressedBytes": b.Len(), "payloadBytes": len(v), "truncated": false})
	raw, _ := json.Marshal(map[string]any{"type": 514, "errorCode": 0, "timeCost": 231, "runTime": "2026-11-10", "log": v, "metaJson": string(meta), "errorReason": "PRIVATE_SENTINEL", "successList": []string{"PRIVATE_SENTINEL"}})
	return raw
}
func TestLog514ActualReceiptControlledDelivery(t *testing.T) {
	_, db := newEventsServer(t)
	ctx := context.Background()
	q, e := db.OpenRuntimeQueryRetention(ctx, true, "", "", false, true, false)
	if e != nil {
		t.Fatal(e)
	}
	ctx = queryPairFixture(t, db, "log-device", "log-robot", time.Now())
	r := newReceiver(t, "local-secret", 0)
	bindRobotCallback(t, db, "log-robot", 1, r.srv.URL+"/callback")
	if e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "log-command", Target: "log-device", CommandType: 514, Payload: `{"type":514}`, State: "running", CreatedAt: time.Now()}); e != nil {
		t.Fatal(e)
	}
	p := scheduler.New(db, statemachine.Default())
	p.QueryRetention = q
	raw := test514Receipt(t)
	if e = p.HandleLog514Result(ctx, "log-device", "log-command", "log-event", "digest", raw); e != nil {
		t.Fatal(e)
	}
	if e = p.HandleLog514Result(ctx, "log-device", "log-command", "log-event", "digest", raw); e != nil {
		t.Fatal("duplicate", e)
	}
	rec, e := q.Record(ctx, "log-device", "log-command", time.Now(), true)
	if e != nil || rec.DataState != "confirmed" {
		t.Fatal(rec, e)
	}
	dump, e := db.QueryDump(ctx, `SELECT payload FROM outbox`)
	if e != nil {
		t.Fatal(e)
	}
	if len(dump) != 0 {
		t.Fatal("duplicate ordinary callback", dump)
	}
	cmd, ok, e := db.GetCommand(ctx, "log-command")
	if e != nil || !ok || cmd.State != "succeeded" {
		t.Fatal(cmd, e)
	}
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "local-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.QueryRetention = q
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if r.attempts() != 1 || r.badSignSeen {
		t.Fatal("controlled delivery", r.attempts())
	}
	var got map[string]any
	json.Unmarshal([]byte(r.gotBodies[0]), &got)
	if got["type"] != float64(514) || got["messageId"] != "log-command" || got["errorCode"] != float64(0) || got["timeCost"] != float64(231) {
		t.Fatal("wrong controlled receipt")
	}
	if bytes.Contains([]byte(r.gotBodies[0]), []byte("PRIVATE_SENTINEL")) {
		t.Fatal("uncontrolled text leaked")
	}
}
func TestLog514AtomicRollbackConflictAndRevocation(t *testing.T) {
	for _, mode := range []string{"rollback", "conflict", "opposite", "flag", "receiver", "owner"} {
		t.Run(mode, func(t *testing.T) {
			_, db := newEventsServer(t)
			ctx := context.Background()
			q, e := db.OpenRuntimeQueryRetention(ctx, true, "", "", false, true, false)
			if e != nil {
				t.Fatal(e)
			}
			ctx = queryPairFixture(t, db, "log-device", "log-robot", time.Now())
			r := newReceiver(t, "local-secret", 0)
			bindRobotCallback(t, db, "log-robot", 1, r.srv.URL+"/callback")
			if e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "log-command", Target: "log-device", CommandType: 514, Payload: `{"type":514}`, State: "running", CreatedAt: time.Now()}); e != nil {
				t.Fatal(e)
			}
			p := scheduler.New(db, statemachine.Default())
			p.QueryRetention = q
			if mode == "rollback" {
				if _, e = db.Exec(ctx, `CREATE TRIGGER reject514 BEFORE INSERT ON inbound_events BEGIN SELECT RAISE(ABORT,'fixture');END`); e != nil {
					t.Fatal(e)
				}
			}
			raw := test514Receipt(t)
			e = p.HandleLog514Result(ctx, "log-device", "log-command", "first", "digest", raw)
			if mode == "rollback" {
				if e == nil {
					t.Fatal("rollback missed")
				}
				cmd, _, _ := db.GetCommand(ctx, "log-command")
				rows, _ := db.QueryDump(ctx, `SELECT * FROM query_retention_v1`)
				if cmd.State != "running" || len(rows) != 0 {
					t.Fatal("partial commit")
				}
				return
			}
			if e != nil {
				t.Fatal(e)
			}
			switch mode {
			case "conflict":
				var v map[string]any
				json.Unmarshal(raw, &v)
				v["runTime"] = "different"
				raw, _ = json.Marshal(v)
				if e = p.HandleLog514Result(ctx, "log-device", "log-command", "first", "differentdigest", raw); e == nil {
					t.Fatal("same-event different body accepted")
				}
			case "opposite":
				if e = p.HandleLog514Result(ctx, "log-device", "log-command", "second", "otherdigest", []byte(`{"type":514,"errorCode":201104,"timeCost":20}`)); e != nil {
					t.Fatal(e)
				}
			case "flag":
				q, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", false, false, false)
				if e != nil {
					t.Fatal(e)
				}
				q, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", false, true, false)
				if e != nil {
					t.Fatal(e)
				}
			case "receiver":
				if _, e = db.Exec(ctx, `UPDATE openapi_callbacks SET updated_ms=updated_ms+1`); e != nil {
					t.Fatal(e)
				}
			case "owner":
				if _, e = db.Exec(ctx, `UPDATE devices SET robot_id='different' WHERE device_id='log-device'`); e != nil {
					t.Fatal(e)
				}
			}
			w, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "local-secret"}, testLogger{t})
			if e != nil {
				t.Fatal(e)
			}
			w.QueryRetention = q
			if e = w.DeliverDue(ctx); e != nil {
				t.Fatal(e)
			}
			if r.attempts() != 0 {
				t.Fatal("forbidden log delivered")
			}
			if mode == "conflict" || mode == "opposite" {
				rows, e := db.QueryDump(ctx, `SELECT length(body) FROM query_retention_v1`)
				if e != nil || rows[0][0] != "0" {
					t.Fatal("conflict log retained", rows, e)
				}
			}
		})
	}
}
