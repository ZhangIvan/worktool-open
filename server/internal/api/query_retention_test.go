package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"reflect"
	"strconv"
	"strings"
	"testing"
	"time"
)

type queryRetentionTransport func(*http.Request) (*http.Response, error)

func (f queryRetentionTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }
func TestQueryRetentionOrdinaryTxAndActualSender(t *testing.T) {
	ctx := context.Background()
	s, db := newEventsServer(t)
	now := time.Unix(1800000000, 0).UTC()
	s.Now = func() time.Time { return now }
	q, e := db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if e != nil {
		t.Fatal(e)
	}
	if e = s.EnableSyntheticQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	ctx = queryPairFixture(t, db, "synthetic-device", "synthetic", now)
	e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "retained", Target: "synthetic-device", CommandType: 506, Payload: `{}`, State: "running", CreatedAt: now})
	if e == nil {
		c, _, err := db.GetCommand(ctx, "retained")
		if err != nil {
			t.Fatal(err)
		}
		c.State = "succeeded"
		c.TerminalAt = sql.NullTime{Time: now, Valid: true}
		c.TerminalState = sql.NullString{String: "succeeded", Valid: true}
		e = db.UpdateCommandState(ctx, nil, c)
	}
	if e != nil {
		t.Fatal(e)
	}
	item := json.RawMessage(`{"type":506,"corpList":["synthetic"]}`)
	if ok, e := s.HandleQueryResult(ctx, "synthetic-device", "retained", item); e != nil || !ok {
		t.Fatal(ok, e)
	}
	tx, e := db.Tx(ctx)
	if e != nil {
		t.Fatal(e)
	}
	if ok, e := s.HandleQueryResultTx(ctx, tx, "synthetic-device", "retained", item); e != nil || !ok {
		tx.Rollback()
		t.Fatal(ok, e)
	}
	if e = tx.Commit(); e != nil {
		t.Fatal(e)
	}
	bindRobotCallback(t, db, "synthetic", 11, "http://localhost/authorized")
	calls := 0
	client := &http.Client{Transport: queryRetentionTransport(func(r *http.Request) (*http.Response, error) {
		calls++
		if r.URL.String() != "http://localhost/authorized" {
			t.Fatalf("wrong receiver %s", r.URL)
		}
		b, _ := io.ReadAll(r.Body)
		var got, want any
		if err := json.Unmarshal(b, &got); err != nil {
			t.Fatal(err)
		}
		if err := json.Unmarshal(item, &want); err != nil {
			t.Fatal(err)
		}
		if !reflect.DeepEqual(got, want) {
			t.Fatalf("body fields changed: %s", b)
		}
		ts, err := strconv.ParseInt(r.Header.Get("X-WT-Timestamp"), 10, 64)
		if err != nil || r.Header.Get("X-WT-Signature") != Sign("synthetic-only", ts, b) {
			t.Fatal("signature does not match actual transmitted body", err)
		}
		return &http.Response{StatusCode: 204, Body: io.NopCloser(strings.NewReader("")), Header: http.Header{}}, nil
	})}
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "synthetic-only", Client: client}, nil)
	if e != nil {
		t.Fatal(e)
	}
	w.QueryRetention = q
	w.now = s.Now
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if calls != 1 {
		t.Fatal("duplicate send", calls)
	}
	r, e := q.Record(ctx, "synthetic-device", "retained", now, true)
	if e != nil || r.DeliveryState != "delivered" {
		t.Fatal(r, e)
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM outbox WHERE kind='query_result'`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal("legacy body copy", rows, e)
	}
}
func TestQueryRetentionRouteShapeAndBinding(t *testing.T) {
	ctx := context.Background()
	s, db := newEventsServer(t)
	now := time.Unix(1800000000, 0)
	s.Now = func() time.Time { return now }
	q, e := db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { return "synthetic", nil }})
	if e != nil {
		t.Fatal(e)
	}
	s.QueryRetention = q
	ctx = queryPairFixture(t, db, "device", "synthetic", now)
	e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "owned", Target: "device", CommandType: 507, Payload: `{}`, State: "execution_unknown", CreatedAt: now})
	if e != nil {
		t.Fatal(e)
	}
	for _, c := range []struct{ target, id, body string }{{"other", "owned", `{"type":507,"nameList":[]}`}, {"device", "", `{"type":507,"nameList":[]}`}, {"device", "owned", `{"type":507,"nameList":[],"private":"x"}`}, {"device", "owned", `{"type":507,"nameList":null}`}, {"device", "owned", `{"type":507,"type":507,"nameList":[]}`}, {"device", "owned", `{"type":506,"corpList":[]}`}} {
		if ok, e := s.HandleQueryResult(ctx, c.target, c.id, json.RawMessage(c.body)); e == nil || ok {
			t.Fatalf("accepted invalid %#v", c)
		}
	}
	if ok, e := s.HandleQueryResult(ctx, "device", "owned", json.RawMessage(`{"type":507,"nameList":[]}`)); e != nil || !ok {
		t.Fatal(ok, e)
	}
	r, e := q.Record(ctx, "device", "owned", now, true)
	if e != nil || r.DataState != "provisional" || r.DeliveryState != "waiting" {
		t.Fatal(r, e)
	}
}
