package api

import (
	"bytes"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

func pairingQueryTestSetup(t *testing.T) (*Server, *sqlite.DB, *sqlite.QueryRetention, ed25519.PrivateKey, pairResponse, time.Time, context.Context) {
	t.Helper()
	s, db, key, now := recoveryHTTPFixture(t)
	ctx := context.Background()
	if e := db.CreatePairingCode(ctx, sha256Hex("123456"), now.Add(time.Minute)); e != nil {
		t.Fatal(e)
	}
	res := recoveryPairRequest(t, s, key, false, "123456")
	if res.Code != 201 {
		t.Fatal(res.Code, res.Body.String())
	}
	var pair pairResponse
	if e := json.Unmarshal(res.Body.Bytes(), &pair); e != nil {
		t.Fatal(e)
	}
	if pair.RecoveryBinding != nil {
		t.Fatal("unnegotiated recovery authority granted")
	}
	if _, e := db.Exec(ctx, `UPDATE devices SET robot_id='old-robot' WHERE device_id=?`, pair.DeviceID); e != nil {
		t.Fatal(e)
	}
	owner, found, e := db.CurrentPairingOwnerTx(ctx, nil, pair.DeviceID)
	if e != nil || !found {
		t.Fatal(owner, e)
	}
	ctx = sqlite.WithPairingOwner(ctx, owner)
	q, e := db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if e != nil {
		t.Fatal(e)
	}
	if e = s.EnableSyntheticQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	if e = s.ensureOpenAPISchema(ctx); e != nil {
		t.Fatal(e)
	}
	return s, db, q, key, pair, now, ctx
}
func pairingQueryCommand(t *testing.T, db *sqlite.DB, id, target string, now time.Time) {
	t.Helper()
	if e := db.InsertCommand(context.Background(), nil, sqlite.Command{CommandID: id, Target: target, CommandType: 506, Payload: `{}`, State: "running", CreatedAt: now}); e != nil {
		t.Fatal(e)
	}
}
func pairingQueryConfirm(t *testing.T, db *sqlite.DB, id string, now time.Time) {
	t.Helper()
	c, ok, e := db.GetCommand(context.Background(), id)
	if e != nil || !ok {
		t.Fatal(e)
	}
	c.State = "succeeded"
	c.TerminalState = sql.NullString{String: "succeeded", Valid: true}
	c.TerminalAt = sql.NullTime{Time: now, Valid: true}
	if e = db.UpdateCommandState(context.Background(), nil, c); e != nil {
		t.Fatal(e)
	}
}
func TestQueryPairingBothDirectionsAndLegacy(t *testing.T) {
	for _, sameKey := range []bool{false, true} {
		t.Run(map[bool]string{false: "new-key", true: "same-key"}[sameKey], func(t *testing.T) {
			s, db, q, key, old, now, oldctx := pairingQueryTestSetup(t)
			pairingQueryCommand(t, db, "old-command", old.DeviceID, now)
			nextKey := key
			if !sameKey {
				nextKey = ed25519.NewKeyFromSeed(bytes.Repeat([]byte{71}, ed25519.SeedSize))
			}
			if e := db.CreatePairingCode(oldctx, sha256Hex("654321"), now.Add(time.Minute)); e != nil {
				t.Fatal(e)
			}
			res := recoveryPairRequest(t, s, nextKey, false, "654321")
			if res.Code != 201 {
				t.Fatal(res.Code, res.Body.String())
			}
			var next pairResponse
			json.Unmarshal(res.Body.Bytes(), &next)
			if next.RecoveryBinding != nil {
				t.Fatal("legacy client received recovery binding")
			}
			d, valid, e := s.Hub.AuthenticateDeviceToken(oldctx, next.DeviceID, next.DeviceToken)
			if e != nil || !valid {
				t.Fatal(e)
			}
			owner, found, e := db.CurrentPairingOwnerTx(oldctx, nil, d.DeviceID)
			if e != nil || !found {
				t.Fatal(e)
			}
			newctx := sqlite.WithPairingOwner(context.Background(), owner)
			body := json.RawMessage(`{"type":506,"corpList":["synthetic"]}`)
			if ok, e := s.HandleQueryResult(newctx, d.DeviceID, "old-command", body); e == nil || ok {
				t.Fatal("new pair admitted old command", ok, e)
			}
			pairingQueryCommand(t, db, "new-command", d.DeviceID, now)
			if ok, e := s.HandleQueryResult(oldctx, d.DeviceID, "new-command", body); e == nil || ok {
				t.Fatal("old session context admitted new command", ok, e)
			}
			if ok, e := s.HandleQueryResult(newctx, d.DeviceID, "new-command", body); e != nil || !ok {
				t.Fatal("new owner denied", ok, e)
			}
			if ok, e := s.HandleQueryResult(context.Background(), d.DeviceID, "new-command", body); e == nil || ok {
				t.Fatal("unproved event context accepted")
			}
			rows, e := db.QueryDump(newctx, `SELECT command_id FROM query_retention_v1 WHERE command_id='old-command'`)
			if e != nil || len(rows) > 0 {
				t.Fatal(rows, e)
			}
			_ = q
		})
	}
}
func TestQueryPairingSenderRecipientFence(t *testing.T) {
	for _, when := range []string{"before-permit", "after-permit", "missing-receiver"} {
		t.Run(when, func(t *testing.T) {
			s, db, q, _, pair, now, ctx := pairingQueryTestSetup(t)
			pairingQueryCommand(t, db, "body", pair.DeviceID, now)
			if ok, e := s.HandleQueryResult(ctx, pair.DeviceID, "body", json.RawMessage(`{"type":506,"corpList":["old-private-body"]}`)); e != nil || !ok {
				t.Fatal(ok, e)
			}
			pairingQueryConfirm(t, db, "body", now)
			if when != "missing-receiver" {
				bindRobotCallback(t, db, "old-robot", 11, "http://localhost/original")
			}
			bindRobotCallback(t, db, "new-robot", 11, "http://localhost/new")
			if when == "before-permit" {
				if _, e := db.Exec(ctx, `UPDATE devices SET robot_id='new-robot' WHERE device_id=?`, pair.DeviceID); e != nil {
					t.Fatal(e)
				}
			}
			calls := 0
			client := &http.Client{Transport: queryRetentionTransport(func(r *http.Request) (*http.Response, error) {
				calls++
				if r.URL.String() != "http://localhost/original" {
					t.Fatal("rerouted", r.URL)
				}
				b, _ := io.ReadAll(r.Body)
				if !strings.Contains(string(b), "old-private-body") {
					t.Fatal("wrong body")
				}
				if r.Header.Get("X-WT-Signature") == "" {
					t.Fatal("missing signature")
				}
				if _, e := db.Exec(ctx, `UPDATE devices SET robot_id='new-robot' WHERE device_id=?`, pair.DeviceID); e != nil {
					t.Fatal(e)
				}
				return &http.Response{StatusCode: 500, Body: io.NopCloser(strings.NewReader("")), Header: http.Header{}}, nil
			})}
			worker, e := NewOutboxWorker(db, OutboxConfig{Client: client, CallbackURL: "http://localhost/global-must-not-receive", CallbackSecret: "synthetic-only"}, nil)
			if e != nil {
				t.Fatal(e)
			}
			worker.QueryRetention = q
			worker.now = func() time.Time { return now }
			if e = worker.DeliverDue(ctx); e != nil {
				t.Fatal(e)
			}
			want := 0
			if when == "after-permit" {
				want = 1
			}
			if calls != want {
				t.Fatalf("calls=%d want=%d", calls, want)
			}
			now = now.Add(time.Minute)
			if e = worker.DeliverDue(ctx); e != nil {
				t.Fatal(e)
			}
			if calls != want {
				t.Fatal("new recipient received retry")
			}
		})
	}
}
func TestQueryPairingMissingLegacyOwnerVisibleError(t *testing.T) {
	_, db, q, _, _, now, ctx := pairingQueryTestSetup(t)
	if e := db.UpsertDevice(ctx, sqlite.Device{DeviceID: "legacy-unowned", Status: "active", TokenHash: "synthetic", TokenVersion: 1, PairedAt: now}); e != nil {
		t.Fatal(e)
	}
	e := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "legacy-query", Target: "legacy-unowned", CommandType: 506, Payload: `{}`, State: "running", CreatedAt: now})
	if e == nil || !strings.Contains(e.Error(), "fresh trusted device pairing") {
		t.Fatal("missing visible pairing error", e)
	}
	if _, found, e := db.GetCommand(ctx, "legacy-query"); e != nil || found {
		t.Fatal("failed admission left command", e)
	}
	_, _ = q, now
}
