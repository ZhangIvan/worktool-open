package sqlite

import (
	"cn.worktool.open/server/internal/wire"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestRecent505StrictBodyAndReceipt(t *testing.T) {
	for _, item := range []string{`{"type":505,"messageList":[]}`, `{"type":505,"messageList":["synthetic"]}`} {
		if err := ValidateRetentionBody([]byte(item)); err != nil {
			t.Fatal(err)
		}
	}
	for _, item := range []string{`{"type":505}`, `{"type":505,"messageList":null}`, `{"type":505,"messageList":[null]}`, `{"type":505,"messageList":[1]}`, `{"type":505,"messageList":{}}`, `{"type":505,"messageList":[],"errorCode":0}`, `{"type":505,"messageList":[],"messageId":null}`, `{"type":505,"messageList":[],"type":505}`} {
		if ValidateRetentionBody([]byte(item)) == nil {
			t.Fatal("accepted malformed body", item)
		}
	}
	for _, item := range []string{`{"type":505,"errorCode":0}`, `{"type":505,"errorCode":1,"rawMsg":null,"failList":["recent"],"metaJson":"{\"dispatchId\":\"cmd\"}","epoch":1}`} {
		if err := ValidateRecentQueryReceipt([]byte(item), "cmd"); err != nil {
			t.Fatal("legal receipt", err)
		}
	}
	for _, item := range []string{`{"type":505,"errorCode":0,"messageList":["secret"]}`, `{"type":505,"errorCode":0,"rawMsg":"secret"}`, `{"type":505,"errorCode":0,"unknown":"secret"}`, `{"type":505,"errorCode":0,"errorCode":1}`, `{"type":505,"errorCode":0,"metaJson":"{\"messageList\":[\"secret\"]}"}`, `{"type":505,"errorCode":0,"metaJson":"{\"dispatchId\":\"foreign\"}"}`} {
		if ValidateRecentQueryReceipt([]byte(item), "cmd") == nil {
			t.Fatal("accepted body-bearing receipt", item)
		}
	}
}

func TestRecent505FailedBodyAndLateWindows(t *testing.T) {
	for _, mode := range []string{"A", "B"} {
		for _, firstBody := range []bool{true, false} {
			t.Run(mode+map[bool]string{true: "-before", false: "-after"}[firstBody], func(t *testing.T) {
				ctx := context.Background()
				db, q, now := recentRetentionFixture(t)
				recentRetentionConfig(t, q, mode, true, now)
				recentRetentionCommand(t, db, "failed", now)
				body := json.RawMessage(`{"type":505,"messageList":["synthetic"]}`)
				if firstBody {
					if _, err := q.Admit(ctx, "synthetic-device", "failed", body, now); err != nil {
						t.Fatal(err)
					}
				}
				recentRetentionTerminal(t, db, "failed", "failed", now)
				if !firstBody {
					if _, err := q.Admit(ctx, "synthetic-device", "failed", body, now); err != nil {
						t.Fatal(err)
					}
				}
				row, err := q.Record(ctx, "synthetic-device", "failed", now, true)
				if err != nil || len(row.Body) == 0 || row.DataState != "rejected-terminal" || row.DeliveryState != "suppressed" {
					t.Fatal(row, err)
				}
				ttl := 48 * time.Hour
				late := 24 * time.Hour
				dedup := 30 * 24 * time.Hour
				if mode == "A" {
					ttl = 24 * time.Hour
					late = time.Hour
					dedup = 7 * 24 * time.Hour
				}
				if row.BodyExpires != now.Add(ttl).UnixMilli() || row.DedupExpires != now.Add(dedup).UnixMilli() {
					t.Fatal(row)
				}
				for _, id := range []string{"just-before", "at-boundary"} {
					recentRetentionCommand(t, db, id, now)
					recentRetentionTerminal(t, db, id, "succeeded", now)
				}
				if _, err = q.Admit(ctx, "synthetic-device", "just-before", body, now.Add(late-time.Millisecond)); err != nil {
					t.Fatal(err)
				}
				if _, err = q.Admit(ctx, "synthetic-device", "at-boundary", body, now.Add(late)); err == nil {
					t.Fatal("late boundary admitted")
				}
				row, err = q.Record(ctx, "synthetic-device", "failed", now.Add(ttl), true)
				if err != nil || len(row.Body) > 0 {
					t.Fatal(row, err)
				}
			})
		}
	}
}

func TestRecent505OldSchemaFailsClosed(t *testing.T) {
	ctx := context.Background()
	db := openTestDB(t)
	old := strings.Replace(querySchema, "(503,505,506,507)", "(503,506,507)", 1)
	if _, err := db.Exec(ctx, old); err != nil {
		t.Fatal(err)
	}
	for _, ddl := range queryEnrollmentGuards {
		if _, err := db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	before, err := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_master WHERE name LIKE 'query_retention_%' ORDER BY name`)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = db.OpenSyntheticQueryRetention(ctx, QueryRetentionOptions{CohortStart: time.Now(), Digest: func([]byte) (string, error) { return "synthetic", nil }}); err == nil {
		t.Fatal("old schema silently migrated")
	}
	after, err := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_master WHERE name LIKE 'query_retention_%' ORDER BY name`)
	if err != nil {
		t.Fatal(err)
	}
	b, _ := json.Marshal(before)
	a, _ := json.Marshal(after)
	if string(a) != string(b) {
		t.Fatal("old schema changed")
	}
}

func TestRecent505OriginalRobotCannotDrift(t *testing.T) {
	ctx := context.Background()
	db, q, now := recentRetentionFixture(t)
	recentRetentionCommand(t, db, "original", now)
	body := json.RawMessage(`{"type":505,"messageList":["synthetic"]}`)
	if _, err := q.Admit(ctx, "synthetic-device", "original", body, now); err != nil {
		t.Fatal(err)
	}
	recentRetentionTerminal(t, db, "original", "succeeded", now)
	permit, ok, err := q.AcquireRecipientPermit(ctx, "original", now, func(_ *sql.Tx, robot string) (string, error) {
		if robot != "synthetic" {
			t.Fatal(robot)
		}
		return "http://localhost/original", nil
	})
	if err != nil || !ok {
		t.Fatal(ok, err)
	}
	if _, err = db.Exec(ctx, `UPDATE devices SET robot_id='rebound' WHERE device_id='synthetic-device'`); err != nil {
		t.Fatal(err)
	}
	if permit.RobotID != "synthetic" || permit.RecipientURL != "http://localhost/original" {
		t.Fatal("inflight target drift", permit)
	}
	if err = q.CompletePermit(ctx, permit, 500, true, now); err != nil {
		t.Fatal(err)
	}
	called := false
	if _, ok, err = q.AcquireRecipientPermit(ctx, "original", now.Add(time.Hour), func(_ *sql.Tx, _ string) (string, error) { called = true; return "http://localhost/rebound", nil }); err != nil || ok || called {
		t.Fatal("rebound recipient", ok, called, err)
	}
	if _, err = q.Admit(ctx, "synthetic-device", "original", body, now); err == nil {
		t.Fatal("rebound event admitted")
	}
}

func TestRecent505InboxAdmissionAndExpiry(t *testing.T) {
	ctx := context.Background()
	db, in := reliableStore(t)
	now := time.Unix(1800000000, 0)
	q, err := db.OpenSyntheticQueryRetention(ctx, QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if err != nil {
		t.Fatal(err)
	}
	if err = in.EnableSyntheticQueryRetention(ctx, q); err != nil {
		t.Fatal(err)
	}
	recentRetentionCommand(t, db, "inbox", now)
	identity, _ := json.Marshal(wire.ReliableBinding{CommandID: "inbox", Purpose: "report"})
	rec := ReliableRecord{Scope: "synthetic", DeviceID: "synthetic-device", EventID: "event", Identity: string(identity), Payload: `[{"type":505,"messageList":["synthetic"]}]`, Receipt: "synthetic-receipt", LogicalBytes: 1024}
	for i := 0; i < 2; i++ {
		ack, err := in.Admit(ctx, rec, now, noValidation)
		if err != nil || ack != rec.Receipt {
			t.Fatal(ack, err)
		}
	}
	if err = in.SweepSyntheticQueryRetention(ctx, now.Add(48*time.Hour)); err != nil {
		t.Fatal(err)
	}
	rows, err := db.QueryDump(ctx, `SELECT payload,state FROM reliable_inbox_v1`)
	if err != nil || len(rows) != 1 || rows[0][0] != "{}" || rows[0][1] != "DONE" {
		t.Fatal(rows, err)
	}
	rec.EventID = "expired-new-event"
	if ack, err := in.Admit(ctx, rec, now.Add(48*time.Hour), noValidation); err == nil || ack != "" {
		t.Fatal("expired new body acknowledged", ack, err)
	}
}
