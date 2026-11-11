package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestFrozenQueryRouteNoLateBindingOrRedirect(t *testing.T) {
	for _, typ := range []int{503, 505} {
		for _, mode := range []string{"typed", "none", "changed", "aba", "legacy", "global"} {
			if mode == "global" && typ != 505 {
				continue
			}
			t.Run(fmt.Sprintf("%d/%s", typ, mode), func(t *testing.T) {
				s, db := newEventsServer(t)
				now := time.Unix(1800000000, 0)
				s.Now = func() time.Time { return now }
				var first, second atomic.Int64
				a := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { first.Add(1); w.WriteHeader(204) }))
				defer a.Close()
				b := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { second.Add(1); w.WriteHeader(204) }))
				defer b.Close()
				global := ""
				if mode == "global" {
					global = a.URL
				}
				q, e := db.OpenSyntheticQueryRetention(context.Background(), sqlite.QueryRetentionOptions{GlobalCallbackURL: global, CohortStart: now, Digest: func(v []byte) (string, error) { h := sha256.Sum256(v); return hex.EncodeToString(h[:]), nil }})
				if e != nil {
					t.Fatal(e)
				}
				if e = s.EnableSyntheticQueryRetention(q); e != nil {
					t.Fatal(e)
				}
				ctx := queryPairFixture(t, db, "frozen-device", "frozen-robot", now)
				if mode != "none" && mode != "global" {
					bindRobotCallback(t, db, "frozen-robot", 11, a.URL)
				}
				if e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "frozen", Target: "frozen-device", CommandType: typ, Payload: `{}`, State: "running", CreatedAt: now}); e != nil {
					t.Fatal(e)
				}
				if mode == "legacy" {
					if _, e = db.Exec(ctx, `DELETE FROM query_retention_route_v1 WHERE command_id='frozen'`); e != nil {
						t.Fatal(e)
					}
				}
				switch mode {
				case "none", "global":
					bindRobotCallback(t, db, "frozen-robot", 11, b.URL)
				case "changed", "aba":
					if _, e = db.Exec(ctx, `UPDATE openapi_callbacks SET callback_url=?,updated_ms=updated_ms+1 WHERE robot_id='frozen-robot'`, b.URL); e != nil {
						t.Fatal(e)
					}
					if mode == "aba" {
						if _, e = db.Exec(ctx, `UPDATE openapi_callbacks SET callback_url=?,updated_ms=updated_ms+1 WHERE robot_id='frozen-robot'`, a.URL); e != nil {
							t.Fatal(e)
						}
					}
				}
				c, _, e := db.GetCommand(ctx, "frozen")
				if e != nil {
					t.Fatal(e)
				}
				c.State = "succeeded"
				c.TerminalAt = sql.NullTime{Time: now, Valid: true}
				c.TerminalState = sql.NullString{String: "succeeded", Valid: true}
				if e = db.UpdateCommandState(ctx, nil, c); e != nil {
					t.Fatal(e)
				}
				body := json.RawMessage(`{"type":505,"messageList":["synthetic"]}`)
				if typ == 503 {
					body = json.RawMessage(`{"type":503,"name":"synthetic","corporation":"","alias":"","gender":"","job":"","phone":"","showName":"","sumInfo":"","workSign":""}`)
				}
				if ok, e := s.HandleQueryResult(ctx, "frozen-device", "frozen", body); e != nil || !ok {
					t.Fatal(ok, e)
				}
				worker, e := NewOutboxWorker(db, OutboxConfig{CallbackURL: b.URL, CallbackSecret: "synthetic-frozen", Now: func() time.Time { return now }}, nil)
				if e != nil {
					t.Fatal(e)
				}
				worker.QueryRetention = q
				for i := 0; i < 3; i++ {
					if e = worker.DeliverDue(context.Background()); e != nil {
						t.Fatal(e)
					}
				}
				want := int64(0)
				if mode == "typed" || mode == "global" {
					want = 1
				}
				if first.Load() != want || second.Load() != 0 {
					t.Fatalf("route redirected/adopted: A=%d B=%d want A=%d", first.Load(), second.Load(), want)
				}
				if mode == "none" {
					rows, e := db.QueryDump(ctx, `SELECT mode,recipient FROM query_retention_route_v1 WHERE command_id='frozen'`)
					if e != nil || rows[0][0] != "none" || rows[0][1] != "" {
						t.Fatal("none decision missing", rows, e)
					}
				}
			})
		}
	}
}

func TestFrozenQueryHistoricalUnbound503RequiresOriginalGrant(t *testing.T) {
	for _, scenario := range []string{"allowed", "owner_change", "receiver_change", "revoke_grant"} {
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

			q, err := db.OpenRuntimeQueryRetention(ctx, true, allowed, receiver.URL)
			if err != nil {
				t.Fatal(err)
			}
			if err = s.EnableQueryRetention(q); err != nil {
				t.Fatal(err)
			}
			device := sqlite.Runtime503LabDevice

			now := time.Now().UTC()
			ownerCtx := queryPairFixture(t, db, device, "", now)
			typ := 503
			body := json.RawMessage(`{"type":503,"name":"Local fixture","corporation":"","alias":"","gender":"","job":"","phone":"","showName":"","sumInfo":"","workSign":""}`)

			c := sqlite.Command{CommandID: "local-command", Target: device, CommandType: typ, Payload: `{}`, State: "running", CreatedAt: now}
			if err = db.InsertCommand(ctx, nil, c); err != nil {
				t.Fatal(err)
			}
			// Emulate an enrolled pre-F2 request: only its original runtime grant survives.
			if _, err = db.Exec(ctx, `DELETE FROM query_retention_route_v1 WHERE command_id=?`, c.CommandID); err != nil {
				t.Fatal(err)
			}
			if scenario == "revoke_grant" {
				if _, err = db.Exec(ctx, `DELETE FROM d2_runtime_503_grants_v1 WHERE command_id=?`, c.CommandID); err != nil {
					t.Fatal(err)
				}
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

			if scenario == "receiver_change" {
				q, err = db.OpenRuntimeQueryRetention(ctx, true, allowed, receiver.URL+"/changed")
				if err != nil {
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

		})
	}
}
