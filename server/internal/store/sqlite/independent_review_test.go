package sqlite

import (
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"testing"
	"time"
)

func TestIndependentReviewRejectNullList(t *testing.T) {
	for _, b := range []string{`{"type":506,"corpList":[null]}`, `{"type":507,"nameList":[null]}`} {
		if err := ValidateRetentionBody([]byte(b)); err == nil {
			t.Errorf("accepted invalid string-list body: %s", b)
		}
	}
}
func TestIndependentReviewRejectPartialMapping(t *testing.T) {
	ctx := context.Background()
	db, q, _ := queryRetentionFixture(t)
	in, e := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
	if e != nil {
		t.Fatal(e)
	}
	if _, e = db.Exec(ctx, `CREATE TABLE d2_inbox_disposition_v1(scope TEXT)`); e != nil {
		t.Fatal(e)
	}
	if e = in.EnableSyntheticQueryRetention(ctx, q); e == nil {
		t.Fatal("accepted partial existing disposition schema")
	}
}
func TestIndependentReviewExpiredNewEventNoRawBody(t *testing.T) {
	ctx := context.Background()
	db, q, now := queryRetentionFixture(t)
	in, e := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
	if e != nil {
		t.Fatal(e)
	}
	if e = in.EnableSyntheticQueryRetention(ctx, q); e != nil {
		t.Fatal(e)
	}
	queryRetentionCommand(t, db, "expired-new-event", now)
	identity, _ := json.Marshal(wire.ReliableBinding{CommandID: "expired-new-event", Purpose: "report"})
	r := ReliableRecord{Scope: "synthetic", DeviceID: "synthetic-device", EventID: "first", Identity: string(identity), Payload: `[{"type":506,"corpList":["synthetic"]}]`, Receipt: "receipt", LogicalBytes: 1024}
	if _, e = in.Admit(ctx, r, now, noValidation); e != nil {
		t.Fatal(e)
	}
	if e = in.SweepSyntheticQueryRetention(ctx, now.Add(48*time.Hour)); e != nil {
		t.Fatal(e)
	}
	r.EventID = "new-after-expiry"
	if ack, e := in.Admit(ctx, r, now.Add(49*time.Hour), noValidation); e != nil {
		t.Logf("rejected: %v", e)
		return
	} else {
		t.Logf("ACK=%s", ack)
	}
	rows, e := db.QueryDump(ctx, `SELECT payload,state FROM reliable_inbox_v1 WHERE event_id='new-after-expiry'`)
	if e != nil {
		t.Fatal(e)
	}
	if len(rows) > 0 && rows[0][0] != "{}" {
		t.Fatalf("expired body durably reinserted: %v", rows)
	}
}
