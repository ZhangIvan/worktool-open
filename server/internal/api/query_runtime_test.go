package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"database/sql"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

// Uses real loopback HTTP and SQL with local fixture identities only. No real
// device, remote receiver or production credentials are accessed.
func TestRuntime503ScopedLoopbackDelivery(t *testing.T) {
	for _, scenario := range []string{"allowed", "other_device", "no_opt_in", "other_type", "owner_change", "disable_enable", "receiver_change", "inflight_restart", "late_opt_in"} {
		t.Run(scenario, func(t *testing.T) {
			var calls atomic.Int32
			receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				calls.Add(1)
				b, _ := io.ReadAll(r.Body)
				if !json.Valid(b) || r.Header.Get("X-WT-Signature") == "" {
					t.Error("invalid callback")
				}
				w.WriteHeader(204)
			}))
			defer receiver.Close()
			s, db := newEventsServer(t)
			ctx := context.Background()
			allowed := sqlite.Runtime503LabDevice
			if scenario == "no_opt_in" || scenario == "late_opt_in" {
				allowed = ""
			}
			q, err := db.OpenRuntimeQueryRetention(ctx, true, allowed, receiver.URL)
			if err != nil {
				t.Fatal(err)
			}
			if err = s.EnableQueryRetention(q); err != nil {
				t.Fatal(err)
			}
			device := sqlite.Runtime503LabDevice
			if scenario == "other_device" {
				device = "test-other-device"
			}
			now := time.Now().UTC()
			ownerCtx := queryPairFixture(t, db, device, "", now)
			typ := 503
			body := json.RawMessage(`{"type":503,"name":"Local fixture","corporation":"","alias":"","gender":"","job":"","phone":"","showName":"","sumInfo":"","workSign":""}`)
			if scenario == "other_type" {
				typ = 506
				body = json.RawMessage(`{"type":506,"corpList":[]}`)
			}
			c := sqlite.Command{CommandID: "local-command", Target: device, CommandType: typ, Payload: `{}`, State: "running", CreatedAt: now}
			if err = db.InsertCommand(ctx, nil, c); err != nil {
				t.Fatal(err)
			}
			c.State = "succeeded"
			c.TerminalState = sql.NullString{String: "succeeded", Valid: true}
			c.TerminalAt = sql.NullTime{Time: now, Valid: true}
			if err = db.UpdateCommandState(ctx, nil, c); err != nil {
				t.Fatal(err)
			}
			if ok, err := s.HandleQueryResult(ownerCtx, device, c.CommandID, body); err != nil || !ok {
				t.Fatalf("admit=%v err=%v", ok, err)
			}
			if scenario == "owner_change" {
				if _, err = db.Exec(ctx, `UPDATE devices SET robot_id='replacement' WHERE device_id=?`, device); err != nil {
					t.Fatal(err)
				}
			}
			if scenario == "disable_enable" {
				for _, enabled := range []bool{false, true} {
					cfg, err := q.Config(ctx)
					if err != nil {
						t.Fatal(err)
					}
					tx, err := db.Tx(ctx)
					if err != nil {
						t.Fatal(err)
					}
					err = q.SetConfigTx(ctx, tx, cfg.Version, cfg.Mode, enabled, "test-admin", now)
					if err != nil {
						tx.Rollback()
						t.Fatal(err)
					}
					if err = tx.Commit(); err != nil {
						t.Fatal(err)
					}
				}
			}
			if scenario == "late_opt_in" {
				q, err = db.OpenRuntimeQueryRetention(ctx, true, sqlite.Runtime503LabDevice, receiver.URL)
				if err != nil {
					t.Fatal(err)
				}
			}
			if scenario == "receiver_change" {
				q, err = db.OpenRuntimeQueryRetention(ctx, true, allowed, receiver.URL+"/changed")
				if err != nil {
					t.Fatal(err)
				}
			}
			if scenario == "inflight_restart" {
				if _, err = db.Exec(ctx, `UPDATE query_retention_v1 SET delivery_state='inflight' WHERE command_id=?`, c.CommandID); err != nil {
					t.Fatal(err)
				}
				if err = q.RecoverInflight(ctx, now); err != nil {
					t.Fatal(err)
				}
			}
			worker, err := NewOutboxWorker(db, OutboxConfig{CallbackURL: receiver.URL, CallbackSecret: "local-fixture-key"}, nil)
			if err != nil {
				t.Fatal(err)
			}
			worker.QueryRetention = q
			for i := 0; i < 2; i++ {
				if err = worker.DeliverDue(ctx); err != nil {
					t.Fatal(err)
				}
			}
			want := int32(0)
			if scenario == "allowed" {
				want = 1
			}
			if calls.Load() != want {
				t.Fatalf("callback count=%d want=%d", calls.Load(), want)
			}
			rec, err := q.Record(ctx, device, c.CommandID, time.Now().UTC(), true)
			if err != nil {
				t.Fatal(err)
			}
			if rec.Mode != "B" || len(rec.Body) == 0 {
				t.Fatal("default B/body missing")
			}
			if scenario == "allowed" && rec.DeliveryState != "delivered" {
				t.Fatal(rec.DeliveryState)
			}
			if scenario == "disable_enable" && rec.DeliveryState != "suppressed" {
				t.Fatal("disable resurrected delivery", rec.DeliveryState)
			}
		})
	}
}
