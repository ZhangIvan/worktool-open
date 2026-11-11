package api

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strconv"
	"sync"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

// A full first page of ineligible retained queries must not starve an eligible
// later query. This uses real SQL enrollment/admission and loopback HTTP, not a
// mocked PendingCommands return value or direct retention table insertion.
func TestQueryRetentionFairnessUnroutablePrefixDoesNotStarve(t *testing.T) {
	for _, tc := range []struct {
		typ, blockedCount, ticks int
		advance                  bool
	}{
		{503, 32, 3, false}, {505, 32, 3, false}, {503, 96, 5, true}, {505, 96, 5, true},
	} {
		typ := tc.typ
		t.Run(fmt.Sprintf("%d/blocked-%d/advance-%t", typ, tc.blockedCount, tc.advance), func(t *testing.T) {
			s, db := newEventsServer(t)
			now := time.Unix(1800000000, 0).UTC()
			s.Now = func() time.Time { return now }
			q, e := db.OpenSyntheticQueryRetention(context.Background(), sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { sum := sha256.Sum256(b); return hex.EncodeToString(sum[:]), nil }})
			if e != nil {
				t.Fatal(e)
			}
			if e = s.EnableSyntheticQueryRetention(q); e != nil {
				t.Fatal(e)
			}
			blocked := queryPairFixture(t, db, "fairness-blocked-device", "fairness-blocked-robot", now)
			allowed := queryPairFixture(t, db, "fairness-allowed-device", "fairness-allowed-robot", now)
			var mu sync.Mutex
			var bodies []string
			receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				body, e := io.ReadAll(r.Body)
				if e != nil {
					t.Error(e)
				}
				ts, e := strconv.ParseInt(r.Header.Get("X-WT-Timestamp"), 10, 64)
				if e != nil || r.Header.Get("X-WT-Signature") != Sign("synthetic-fairness-only", ts, body) {
					t.Error("invalid real callback signature")
				}
				mu.Lock()
				bodies = append(bodies, string(body))
				mu.Unlock()
				w.WriteHeader(http.StatusNoContent)
			}))
			defer receiver.Close()
			bindRobotCallback(t, db, "fairness-allowed-robot", 11, receiver.URL)
			body := func(label string) json.RawMessage {
				if typ == 503 {
					return json.RawMessage(fmt.Sprintf(`{"type":503,"name":%q,"corporation":"","alias":"","gender":"","job":"","phone":"","showName":"","sumInfo":"","workSign":""}`, label))
				}
				return json.RawMessage(fmt.Sprintf(`{"type":505,"messageList":[%q]}`, label))
			}
			admit := func(ctx context.Context, target, id, label string) {
				t.Helper()
				e := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: target, CommandType: typ, Payload: `{}`, State: "running", CreatedAt: now})
				if e != nil {
					t.Fatal(e)
				}
				c, ok, e := db.GetCommand(ctx, id)
				if e != nil || !ok {
					t.Fatal(ok, e)
				}
				c.State = "succeeded"
				c.TerminalAt = sql.NullTime{Time: now, Valid: true}
				c.TerminalState = sql.NullString{String: "succeeded", Valid: true}
				if e = db.UpdateCommandState(ctx, nil, c); e != nil {
					t.Fatal(e)
				}
				if ok, e := s.HandleQueryResult(ctx, target, id, body(label)); e != nil || !ok {
					t.Fatal(ok, e)
				}
			}
			for i := 0; i < tc.blockedCount; i++ {
				admit(blocked, "fairness-blocked-device", fmt.Sprintf("fairness-%03d", i), "synthetic-unroutable")
			}
			allowedID := fmt.Sprintf("fairness-%03d", tc.blockedCount)
			admit(allowed, "fairness-allowed-device", allowedID, "synthetic-deliverable")
			rows, e := db.QueryDump(context.Background(), `SELECT count(*) FROM query_retention_v1 WHERE delivery_state='pending'`)
			if e != nil || rows[0][0] != strconv.Itoa(tc.blockedCount+1) {
				t.Fatal("fixture must contain all genuinely pending retained results", rows, e)
			}
			const protectedSQL = `SELECT r.command_id,r.body,r.digest,r.first_admit,r.body_expires,r.policy_version,r.data_state,r.delivery_state,r.permit,e.owner_realm,e.owner_incarnation,e.owner_robot FROM query_retention_v1 r JOIN query_retention_enrollment_v1 e ON e.command_id=r.command_id WHERE r.target='fairness-blocked-device' ORDER BY r.command_id`
			beforeProtected, e := db.QueryDump(context.Background(), protectedSQL)
			if e != nil {
				t.Fatal(e)
			}
			worker, e := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "synthetic-fairness-only", Now: func() time.Time { return now }}, nil)
			if e != nil {
				t.Fatal(e)
			}
			worker.QueryRetention = q
			// Repeated ordinary bounded drain ticks must make progress, with no time
			// advancement in the first cases. Advancing beyond the deferral in the larger
			// cases verifies scheduling order, not merely temporarily hiding the first page.
			for i := 0; i < tc.ticks; i++ {
				if tc.advance {
					now = now.Add(2 * time.Second)
				}
				if e = worker.DeliverDue(context.Background()); e != nil {
					t.Fatal(e)
				}
			}
			afterProtected, e := db.QueryDump(context.Background(), protectedSQL)
			if e != nil || !reflect.DeepEqual(beforeProtected, afterProtected) {
				t.Fatal("deferral changed protected body/TTL/ownership/permit state", e)
			}
			mu.Lock()
			received := append([]string(nil), bodies...)
			mu.Unlock()
			if len(received) != 1 {
				t.Fatalf("eligible query behind unroutable pending type%d rows starved: got %d callbacks, want 1", typ, len(received))
			}
			var actual, want any
			if json.Unmarshal([]byte(received[0]), &actual) != nil || json.Unmarshal(body("synthetic-deliverable"), &want) != nil {
				t.Fatal("invalid callback JSON")
			}
			a, _ := json.Marshal(actual)
			b, _ := json.Marshal(want)
			if string(a) != string(b) {
				t.Fatal("unroutable body was delivered")
			}
			record, e := q.Record(allowed, "fairness-allowed-device", allowedID, now, false)
			if e != nil || record.DeliveryState != "delivered" {
				t.Fatal("delivery not durable", record, e)
			}
			rows, e = db.QueryDump(context.Background(), `SELECT count(*) FROM query_retention_v1 WHERE target='fairness-blocked-device' AND (delivery_state<>'pending' OR permit<>0 OR next_attempt=0)`)
			if e != nil || rows[0][0] != "0" {
				t.Fatal("blocked callback leaked", rows, e)
			}
		})
	}
}
