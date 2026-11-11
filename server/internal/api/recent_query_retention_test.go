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

type recentRetentionTransport func(*http.Request) (*http.Response, error)

func (f recentRetentionTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }
func TestRecent505RetentionOrdinaryTxAndActualSender(t *testing.T) {
	for _, route := range []string{"robot", "global", "missing", "frozen-url", "legacy-global"} {
		t.Run(route, func(t *testing.T) { testRecent505Sender(t, route) })
	}
}
func testRecent505Sender(t *testing.T, route string) {
	ctx := context.Background()
	typ := 505
	if route == "legacy-global" {
		typ = 506
	}
	s, db := newEventsServer(t)
	now := time.Unix(1800000000, 0).UTC()
	s.Now = func() time.Time { return now }
	globalAtInsert := ""
	if route == "global" {
		globalAtInsert = "http://localhost/authorized"
	}
	q, e := db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{GlobalCallbackURL: globalAtInsert, CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if e != nil {
		t.Fatal(e)
	}
	if e = s.EnableSyntheticQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	ctx = queryPairFixture(t, db, "synthetic-device", "synthetic", now)
	if route == "robot" || route == "frozen-url" {
		bindRobotCallback(t, db, "synthetic", 11, "http://localhost/authorized")
	}
	e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "retained", Target: "synthetic-device", CommandType: typ, Payload: `{}`, State: "running", CreatedAt: now})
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
	item := json.RawMessage(`{"type":505,"messageList":["synthetic"]}`)
	if typ == 506 {
		item = json.RawMessage(`{"type":506,"corpList":["synthetic"]}`)
	}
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
	calls := 0
	client := &http.Client{Transport: recentRetentionTransport(func(r *http.Request) (*http.Response, error) {
		calls++
		if route == "frozen-url" {
			bindRobotCallback(t, db, "synthetic", 11, "http://localhost/changed")
		}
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
	global := "http://localhost/authorized"
	if route == "missing" {
		global = ""
	}
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackURL: global, CallbackSecret: "synthetic-only", Client: client}, nil)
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
	wantCalls := 1
	wantState := "delivered"
	if route == "missing" || route == "legacy-global" {
		wantCalls = 0
		wantState = "pending"
	}
	if calls != wantCalls {
		t.Fatal("duplicate send", calls)
	}
	r, e := q.Record(ctx, "synthetic-device", "retained", now, true)
	if e != nil || r.DeliveryState != wantState {
		t.Fatal(r, e)
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM outbox WHERE kind='query_result'`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal("legacy body copy", rows, e)
	}
}
