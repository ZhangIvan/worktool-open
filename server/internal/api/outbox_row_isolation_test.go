package api

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// A receiver acknowledgement and a local write failure are distinct. The failed
// row must remain uncertain/retryable, but cannot stop healthy rows in this batch.
func TestOutboxRowUpdateFailureDoesNotStarveHealthyRow(t *testing.T) {
	db := newOutboxDB(t)
	ctx := context.Background()
	r := newReceiver(t, "synthetic-secret", 0)
	w, err := NewOutboxWorker(db, OutboxConfig{CallbackURL: r.srv.URL + "/callback", CallbackSecret: "synthetic-secret"}, testLogger{t})
	if err != nil {
		t.Fatal(err)
	}
	enqueueOutboxRow(t, db, "synthetic-poison")
	enqueueOutboxRow(t, db, "synthetic-healthy")
	w.now = func() time.Time { return time.Now().UTC().Add(time.Second) }
	if _, err = db.Exec(ctx, `CREATE TRIGGER fail_one_outbox_update BEFORE UPDATE ON outbox WHEN OLD.command_id='synthetic-poison' BEGIN SELECT RAISE(ABORT,'synthetic row update failure'); END`); err != nil {
		t.Fatal(err)
	}
	for tick := 0; tick < 2; tick++ {
		err = w.DeliverDue(ctx)
		if err == nil || !strings.Contains(err.Error(), "synthetic row update failure") {
			t.Fatalf("row failure hidden: %v", err)
		}
		got, e := db.OutboxByStatus(ctx, "delivered")
		if e != nil || len(got) != 1 || got[0].CommandID != "synthetic-healthy" {
			t.Fatalf("healthy callback starved: %v %v", got, e)
		}
	}
	pending, e := db.OutboxByStatus(ctx, "pending")
	if e != nil || len(pending) != 1 || pending[0].CommandID != "synthetic-poison" || pending[0].Attempts != 0 {
		t.Fatalf("uncertain row altered: %v %v", pending, e)
	}
	if r.attempts() != 3 {
		t.Fatalf("healthy row resent or failed row lost: hits=%d", r.attempts())
	}
	if _, err = db.Exec(ctx, `DROP TRIGGER fail_one_outbox_update`); err != nil {
		t.Fatal(err)
	}
	if err = w.DeliverDue(ctx); err != nil {
		t.Fatal(err)
	}
	got, e := db.OutboxByStatus(ctx, "delivered")
	if e != nil || len(got) != 2 || r.attempts() != 4 {
		t.Fatalf("recovery failed: %v %v hits=%d", got, e, r.attempts())
	}
}

func TestOutboxSkipUpdateFailureDoesNotStarveHealthyRow(t *testing.T) {
	db := newOutboxDB(t)
	ctx := context.Background()
	r := newReceiver(t, "synthetic-secret", 0)
	if e := seedRobotBinding(ctx, db, "robot-x", 11, r.srv.URL+"/callback"); e != nil {
		t.Fatal(e)
	}
	seedCommandWithTarget(ctx, t, db, "synthetic-query", "device-x", "robot-x")
	enqueueOutboxRow(t, db, "synthetic-no-receiver")
	if e := db.EnqueueOutbox(ctx, nil, "query_result", "synthetic-query", map[string]any{"type": 513}, time.Now().UTC()); e != nil {
		t.Fatal(e)
	}
	if _, e := db.Exec(ctx, `CREATE TRIGGER fail_skip BEFORE UPDATE ON outbox WHEN OLD.command_id='synthetic-no-receiver' BEGIN SELECT RAISE(ABORT,'synthetic skip failure');END`); e != nil {
		t.Fatal(e)
	}
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "synthetic-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.now = func() time.Time { return time.Now().UTC().Add(time.Second) }
	if e = w.DeliverDue(ctx); e == nil || !strings.Contains(e.Error(), "synthetic skip failure") {
		t.Fatalf("skip failure hidden: %v", e)
	}
	got, e := db.OutboxByStatus(ctx, "delivered")
	if e != nil || len(got) != 1 || got[0].CommandID != "synthetic-query" || r.attempts() != 1 {
		t.Fatalf("skip failure starved healthy row: %v %v", got, e)
	}
}

func TestOutboxCancelledBatchDoesNotAttemptFollowingRows(t *testing.T) {
	db := newOutboxDB(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	var hits atomic.Int32
	r := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { hits.Add(1); cancel(); w.WriteHeader(200) }))
	defer r.Close()
	enqueueOutboxRow(t, db, "synthetic-first")
	enqueueOutboxRow(t, db, "synthetic-second")
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackURL: r.URL, CallbackSecret: "synthetic-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.now = func() time.Time { return time.Now().UTC().Add(time.Second) }
	if e = w.DeliverDue(ctx); !errors.Is(e, context.Canceled) {
		t.Fatalf("cancellation hidden: %v", e)
	}
	if hits.Load() != 1 {
		t.Fatalf("attempted following row after cancellation: %d", hits.Load())
	}
}

func TestOutboxFullFailingWindowRotatesWithoutDroppingOrAdoptingNewRows(t *testing.T) {
	db := newOutboxDB(t)
	ctx := context.Background()
	r := newReceiver(t, "synthetic-secret", 0)
	for i := 0; i < 33; i++ {
		enqueueOutboxRow(t, db, fmt.Sprintf("poison-%02d", i))
	}
	enqueueOutboxRow(t, db, "healthy-existing")
	if _, e := db.Exec(ctx, `CREATE TRIGGER fail_poison BEFORE UPDATE ON outbox WHEN OLD.command_id LIKE 'poison-%' BEGIN SELECT RAISE(ABORT,'poison write failure');END`); e != nil {
		t.Fatal(e)
	}
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackURL: r.srv.URL + "/callback", CallbackSecret: "synthetic-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.now = func() time.Time { return time.Now().UTC().Add(time.Second) }
	if e = w.DeliverDue(ctx); e == nil {
		t.Fatal("failure hidden")
	}
	if r.attempts() != 32 {
		t.Fatal("unbounded first batch", r.attempts())
	}
	enqueueOutboxRow(t, db, "healthy-arrived-mid-round")
	if e = w.DeliverDue(ctx); e == nil {
		t.Fatal("failure hidden")
	}
	got, e := db.OutboxByStatus(ctx, "delivered")
	if e != nil || len(got) != 1 || got[0].CommandID != "healthy-existing" || r.attempts() != 34 {
		t.Fatalf("tail starved or snapshot ceiling changed: %v %v hits=%d", got, e, r.attempts())
	}
	// A new cycle revisits failed rows; no terminalization or implicit discard.
	for i := 0; i < 2; i++ {
		if e = w.DeliverDue(ctx); e == nil {
			t.Fatal("failure hidden")
		}
	}
	got, e = db.OutboxByStatus(ctx, "delivered")
	if e != nil || len(got) != 2 {
		t.Fatalf("new row starved across cycle: %v %v", got, e)
	}
	pending, e := db.OutboxByStatus(ctx, "pending")
	if e != nil || len(pending) != 33 {
		t.Fatalf("failed rows lost: %v %v", pending, e)
	}
	for _, row := range pending {
		if row.Attempts != 0 {
			t.Fatal("failed row state changed", row)
		}
	}
}

func TestOutboxRotationRechecksDelayedLowID(t *testing.T) {
	db := newOutboxDB(t)
	ctx := context.Background()
	r := newReceiver(t, "synthetic-secret", 0)
	now := time.Now().UTC().Add(time.Second)
	enqueueOutboxRow(t, db, "delayed-low")
	if _, e := db.Exec(ctx, `UPDATE outbox SET next_attempt=? WHERE command_id='delayed-low'`, now.Add(time.Hour).UnixMilli()); e != nil {
		t.Fatal(e)
	}
	for i := 0; i < 33; i++ {
		enqueueOutboxRow(t, db, fmt.Sprintf("due-%02d", i))
	}
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackURL: r.srv.URL + "/callback", CallbackSecret: "synthetic-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.now = func() time.Time { return now }
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if r.attempts() != 32 {
		t.Fatal("first batch", r.attempts())
	}
	now = now.Add(2 * time.Hour)
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if r.attempts() != 33 {
		t.Fatal("round tail", r.attempts())
	}
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	got, e := db.OutboxByStatus(ctx, "delivered")
	if e != nil || len(got) != 34 || r.attempts() != 34 {
		t.Fatalf("delayed low ID lost: %v %v", got, e)
	}
}

func TestOutboxFullBatchCancellationResumesWithoutLosingRows(t *testing.T) {
	db := newOutboxDB(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	var hits atomic.Int32
	r := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { hits.Add(1); cancel(); w.WriteHeader(200) }))
	defer r.Close()
	for i := 0; i < 33; i++ {
		enqueueOutboxRow(t, db, fmt.Sprintf("cancel-%02d", i))
	}
	w, e := NewOutboxWorker(db, OutboxConfig{CallbackURL: r.URL, CallbackSecret: "synthetic-secret"}, testLogger{t})
	if e != nil {
		t.Fatal(e)
	}
	w.now = func() time.Time { return time.Now().UTC().Add(time.Second) }
	if e = w.DeliverDue(ctx); !errors.Is(e, context.Canceled) {
		t.Fatalf("cancellation hidden: %v", e)
	}
	if hits.Load() != 1 {
		t.Fatal("cancelled batch continued", hits.Load())
	}
	for i := 0; i < 3; i++ {
		if e = w.DeliverDue(context.Background()); e != nil {
			t.Fatal(e)
		}
	}
	got, e := db.OutboxByStatus(context.Background(), "delivered")
	if e != nil || len(got) != 33 || hits.Load() != 34 {
		t.Fatalf("resume lost rows or duplicated healthy deliveries: %v %v hits=%d", got, e, hits.Load())
	}
}
