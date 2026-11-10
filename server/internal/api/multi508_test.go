package api

import (
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestMulti508ActualManifestSameNamesAndControlledHTTP(t *testing.T) {
	s, db := newEventsServer(t)
	q, e := db.OpenRuntimeQueryRetention(context.Background(), true, "", "", false, false, true)
	if e != nil {
		t.Fatal(e)
	}
	s.EnableQueryRetention(q)
	ctx := queryPairFixture(t, db, "multi-device", "multi-robot", time.Now())
	r := newReceiver(t, "local-secret", 0)
	bindRobotCallback(t, db, "multi-robot", 11, r.srv.URL+"/callback")
	if e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "multi-command", Target: "multi-device", CommandType: 508, Payload: `{"type":508}`, State: "running", CreatedAt: time.Now()}); e != nil {
		t.Fatal(e)
	}
	bodies := []string{`{"type":501,"queryResultVersion":1,"resultItemIndex":0,"groupName":"same private group","groupOwner":"owner","groupAnnouncement":"","nameList":["a"]}`, `{"type":501,"queryResultVersion":1,"resultItemIndex":1,"groupName":"same private group","groupOwner":"other","groupAnnouncement":"","nameList":[]}`}
	for _, b := range bodies {
		n, e := s.HandleEventFrameItems(ctx, "multi-device", "multi-command", json.RawMessage("["+b+"]"))
		if e != nil || n != 1 {
			t.Fatal(n, e)
		}
	}
	page, e := q.MultiItems(ctx, "multi-device", "multi-command", 0, 50, nil, time.Now())
	if e != nil || page.Expected != nil || page.Complete || len(page.Items) != 2 {
		t.Fatal(page, e)
	}
	for _, i := range page.Items {
		if len(i.Body) != 0 {
			t.Fatal("metadata leaked body")
		}
	}
	p := scheduler.New(db, statemachine.Default())
	p.QueryRetention = q
	raw := json.RawMessage(`{"type":508,"errorCode":0,"timeCost":55,"successList":["PRIVATE"],"errorReason":"PRIVATE","metaJson":"{\"dispatchId\":\"multi-command\",\"query508\":{\"version\":1,\"emittedItemCount\":2,\"coverage\":\"unverified\"}}"}`)
	if e = p.HandleMulti508Result(ctx, "multi-device", "multi-command", "multi-event", "digest", raw); e != nil {
		t.Fatal(e)
	}
	page, e = q.MultiItems(ctx, "multi-device", "multi-command", 0, 50, nil, time.Now())
	if e != nil || !page.Complete || page.Expected == nil || *page.Expected != 2 {
		t.Fatal(page, e)
	}
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "local-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.QueryRetention = q
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	// Generic execution metadata may be separate, but never the parent marker or private names there.
	if r.attempts() != 2 || r.badSignSeen {
		t.Fatal("item deliveries", r.attempts())
	}
	for _, b := range r.gotBodies {
		var obj map[string]any
		json.Unmarshal([]byte(b), &obj)
		if obj["type"] != float64(501) || obj["messageId"] != "multi-command" {
			t.Fatal("wrong item wire")
		}
	}
	ix := 1
	page, e = q.MultiItems(ctx, "multi-device", "multi-command", 0, 50, &ix, time.Now())
	if e != nil || len(page.Items) != 1 || len(page.Items[0].Body) == 0 || page.Items[0].Outcome != "observed" {
		t.Fatal(page, e)
	}
}
func multi508Fixture(t *testing.T) (*Server, *sqlite.DB, context.Context, *sqlite.QueryRetention, *scheduler.Service, *receiver, *OutboxWorker) {
	t.Helper()
	s, db := newEventsServer(t)
	q, e := db.OpenRuntimeQueryRetention(context.Background(), true, "", "", false, false, true)
	if e != nil {
		t.Fatal(e)
	}
	s.EnableQueryRetention(q)
	ctx := queryPairFixture(t, db, "multi-device", "multi-robot", time.Now())
	r := newReceiver(t, "local-secret", 0)
	bindRobotCallback(t, db, "multi-robot", 11, r.srv.URL+"/callback")
	if e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "multi-command", Target: "multi-device", CommandType: 508, Payload: `{"type":508}`, State: "running", CreatedAt: time.Now()}); e != nil {
		t.Fatal(e)
	}
	p := scheduler.New(db, statemachine.Default())
	p.QueryRetention = q
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "local-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.QueryRetention = q
	return s, db, ctx, q, p, r, w
}

const multi508Body = `{"type":501,"queryResultVersion":1,"resultItemIndex":0,"groupName":"private","groupOwner":"owner","groupAnnouncement":"","nameList":["a"]}`

func TestMulti508FailureConflictRevokeExpiryMissing(t *testing.T) {
	for _, mode := range []string{"failure", "conflict", "flag", "receiver", "expiry", "missing", "rollback", "duplicate"} {
		t.Run(mode, func(t *testing.T) {
			_, db, ctx, q, p, r, w := multi508Fixture(t)
			now := time.Now()
			if e := q.AdmitMultiItem(ctx, "multi-device", "multi-command", []byte(multi508Body), now); e != nil {
				t.Fatal(e)
			}
			if mode == "duplicate" {
				if e := q.AdmitMultiItem(ctx, "multi-device", "multi-command", []byte(multi508Body), now); e != nil {
					t.Fatal(e)
				}
			}
			if mode == "conflict" {
				bad := strings.Replace(multi508Body, `"private"`, `"changed"`, 1)
				if e := q.AdmitMultiItem(ctx, "multi-device", "multi-command", []byte(bad), now); e == nil {
					t.Fatal("accepted conflict")
				}
			}
			if mode == "flag" {
				q2, e := db.OpenRuntimeQueryRetention(ctx, true, "", "", false, false, false)
				if e != nil {
					t.Fatal(e)
				}
				_ = q2
				q2, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", false, false, true)
				if e != nil {
					t.Fatal(e)
				}
				q = q2
				p.QueryRetention = q
				w.QueryRetention = q
			}
			if mode == "receiver" {
				if _, e := db.Exec(ctx, `UPDATE openapi_callbacks SET updated_ms=updated_ms+1`); e != nil {
					t.Fatal(e)
				}
			}
			if mode == "rollback" {
				if _, e := db.Exec(ctx, `CREATE TRIGGER fail508 BEFORE INSERT ON inbound_events BEGIN SELECT RAISE(ABORT,'test rollback');END`); e != nil {
					t.Fatal(e)
				}
			}
			code, count := 0, 1
			if mode == "failure" {
				code = 201104
			}
			if mode == "missing" {
				count = 2
			}
			meta, _ := json.Marshal(map[string]any{"dispatchId": "multi-command", "query508": map[string]any{"version": 1, "emittedItemCount": count, "coverage": "unverified"}})
			raw, _ := json.Marshal(map[string]any{"type": 508, "errorCode": code, "timeCost": 22, "metaJson": string(meta)})
			e := p.HandleMulti508Result(ctx, "multi-device", "multi-command", "event", "digest", raw)
			if mode == "rollback" {
				if e == nil {
					t.Fatal("rollback ignored")
				}
			} else if e != nil && mode != "conflict" {
				t.Fatal(e)
			}
			if mode == "expiry" {
				now = now.Add(8 * 24 * time.Hour)
				w.now = func() time.Time { return now }
			}
			if e = w.DeliverDue(ctx); e != nil {
				t.Fatal(e)
			}
			want := 0
			if mode == "missing" || mode == "duplicate" {
				want = 1
			}
			if r.attempts() != want {
				t.Fatal("unexpected delivery", mode, r.attempts())
			}
			ix := 0
			page, e := q.MultiItems(ctx, "multi-device", "multi-command", 0, 50, &ix, now)
			if e != nil {
				t.Fatal(e)
			}
			if (mode == "failure" || mode == "conflict" || mode == "expiry") && len(page.Items[0].Body) != 0 {
				t.Fatal("forbidden body survived")
			}
			if mode != "duplicate" && page.Complete {
				t.Fatal("false complete", mode)
			}
			if mode == "rollback" {
				cmd, _, _ := db.GetCommand(ctx, "multi-command")
				if cmd.State != "running" || page.Expected != nil {
					t.Fatal("partial transaction survived")
				}
			}
		})
	}
}
func TestMulti508ActualFailureWithoutInventedManifest(t *testing.T) {
	_, _, ctx, q, p, _, _ := multi508Fixture(t)
	if e := p.HandleMulti508Result(ctx, "multi-device", "multi-command", "fail", "digest", []byte(`{"type":508,"errorCode":201010,"timeCost":0}`)); e != nil {
		t.Fatal(e)
	}
	page, e := q.MultiItems(ctx, "multi-device", "multi-command", 0, 50, nil, time.Now())
	if e != nil || page.Expected != nil || page.Complete || page.Received != 0 {
		t.Fatal(page, e)
	}
}
func TestMulti508ContradictorySuccessAndFailedItem(t *testing.T) {
	for _, late := range []bool{false, true} {
		t.Run(map[bool]string{false: "item-first", true: "result-first"}[late], func(t *testing.T) {
			_, _, ctx, q, p, r, w := multi508Fixture(t)
			body := []byte(`{"type":501,"queryResultVersion":1,"resultItemIndex":0,"groupName":"private","succeeded":false,"reason":"ambiguous"}`)
			raw := []byte(`{"type":508,"errorCode":0,"timeCost":10,"metaJson":"{\"dispatchId\":\"multi-command\",\"query508\":{\"version\":1,\"emittedItemCount\":1,\"coverage\":\"unverified\"}}"}`)
			if !late {
				if e := q.AdmitMultiItem(ctx, "multi-device", "multi-command", body, time.Now()); e != nil {
					t.Fatal(e)
				}
			}
			if e := p.HandleMulti508Result(ctx, "multi-device", "multi-command", "event", "digest", raw); e != nil {
				t.Fatal(e)
			}
			if late {
				if e := q.AdmitMultiItem(ctx, "multi-device", "multi-command", body, time.Now()); e == nil {
					t.Fatal("late contradiction accepted")
				}
			}
			if e := w.DeliverDue(ctx); e != nil {
				t.Fatal(e)
			}
			if r.attempts() != 0 {
				t.Fatal("contradictory body delivered")
			}
			rec, e := q.Record(ctx, "multi-device", "multi-command", time.Now(), true)
			if e != nil || rec.DataState != "conflict" || len(rec.Body) != 0 {
				t.Fatal(rec, e)
			}
		})
	}
}
