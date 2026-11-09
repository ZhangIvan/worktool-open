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

// Reviewer-only negative: actual pair handler and event/outbox production methods,
// disposable memory DB, synthetic keys/bodies, no listener or outgoing network.
func TestIndependentRePairCannotAdmitOldCommand(t *testing.T) {
	s, db, key, now := recoveryHTTPFixture(t)
	ctx := context.Background()
	pair := func(k ed25519.PrivateKey, code string) pairResponse {
		if e := db.CreatePairingCode(ctx, sha256Hex(code), now.Add(time.Minute)); e != nil {
			t.Fatal(e)
		}
		w := recoveryPairRequest(t, s, k, true, code)
		if w.Code != 201 {
			t.Fatalf("pair status %d: %s", w.Code, w.Body.String())
		}
		var out pairResponse
		if e := json.Unmarshal(w.Body.Bytes(), &out); e != nil {
			t.Fatal(e)
		}
		return out
	}
	old := pair(key, "123456")
	q, e := db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if e != nil {
		t.Fatal(e)
	}
	// Ordinary API candidate assembly; no synthetic reliable transport is enabled.
	s.QueryRetention = q
	if e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "old-query", Target: old.DeviceID, CommandType: 506, Payload: `{"messageId":"old-request"}`, State: "execution_unknown", CreatedAt: now}); e != nil {
		t.Fatal(e)
	}
	next := pair(ed25519.NewKeyFromSeed(bytes.Repeat([]byte{38}, ed25519.SeedSize)), "654321")
	if next.DeviceID != old.DeviceID || next.RecoveryBinding == nil || old.RecoveryBinding == nil || next.RecoveryBinding.PairingIncarnation == old.RecoveryBinding.PairingIncarnation {
		t.Fatal("re-pair premise not established")
	}
	current, valid, e := s.Hub.AuthenticateDeviceToken(ctx, next.DeviceID, next.DeviceToken)
	if e != nil || !valid {
		t.Fatal("new token invalid", e)
	}
	_, oldValid, e := s.Hub.AuthenticateDeviceToken(ctx, old.DeviceID, old.DeviceToken)
	if e != nil || oldValid {
		t.Fatal("old token unexpectedly current", e)
	}
	c, found, e := db.GetCommand(ctx, "old-query")
	if e != nil || !found {
		t.Fatal(e)
	}
	t.Logf("actual re-pair changed incarnation, invalidated old token; command remains %s target=%s", c.State, c.Target)
	// Same EventBypass callback called by authenticated ordinary V2 session dispatch.
	owner, foundOwner, ownerErr := db.CurrentPairingOwnerTx(ctx, nil, current.DeviceID)
	if ownerErr != nil || !foundOwner {
		t.Fatal(ownerErr)
	}
	ctx = sqlite.WithPairingOwner(ctx, owner)
	accepted, e := s.Hub.EventBypass(ctx, current.DeviceID, "old-query", json.RawMessage(`[{"type":506,"corpList":["new-pair-body"],"messageId":"old-request"}]`))
	r, readErr := q.Record(ctx, current.DeviceID, "old-query", now, true)
	if accepted != 0 || readErr == nil && len(r.Body) > 0 {
		t.Errorf("CROSS_PAIR_ADMISSION: new authenticated principal accepted=%d err=%v retainedBody=%s recordErr=%v", accepted, e, r.Body, readErr)
	}
}

func TestIndependentRePairCannotRouteOldBodyToNewRobot(t *testing.T) {
	s, db, key, now := recoveryHTTPFixture(t)
	ctx := context.Background()
	pair := func(k ed25519.PrivateKey, code string) pairResponse {
		if e := db.CreatePairingCode(ctx, sha256Hex(code), now.Add(time.Minute)); e != nil {
			t.Fatal(e)
		}
		w := recoveryPairRequest(t, s, k, true, code)
		if w.Code != 201 {
			t.Fatalf("pair %d", w.Code)
		}
		var out pairResponse
		json.Unmarshal(w.Body.Bytes(), &out)
		return out
	}
	old := pair(key, "123456")
	q, e := db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if e != nil {
		t.Fatal(e)
	}
	s.QueryRetention = q
	if _, e = db.Exec(ctx, `UPDATE devices SET robot_id='old-robot' WHERE device_id=?`, old.DeviceID); e != nil {
		t.Fatal(e)
	}
	if e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "old-body", Target: old.DeviceID, CommandType: 506, Payload: `{"messageId":"old-request"}`, State: "running", CreatedAt: now}); e != nil {
		t.Fatal(e)
	}
	owner, foundOwner, ownerErr := db.CurrentPairingOwnerTx(ctx, nil, old.DeviceID)
	if ownerErr != nil || !foundOwner {
		t.Fatal(ownerErr)
	}
	ctx = sqlite.WithPairingOwner(ctx, owner)
	if ok, e := s.HandleQueryResult(ctx, old.DeviceID, "old-body", json.RawMessage(`{"type":506,"corpList":["old-pair-private-body"],"messageId":"old-request"}`)); e != nil || !ok {
		t.Fatal(ok, e)
	}
	c, _, e := db.GetCommand(ctx, "old-body")
	if e != nil {
		t.Fatal(e)
	}
	c.State = "succeeded"
	c.TerminalAt = sql.NullTime{Time: now, Valid: true}
	c.TerminalState = sql.NullString{String: "succeeded", Valid: true}
	if e = db.UpdateCommandState(ctx, nil, c); e != nil {
		t.Fatal(e)
	}
	next := pair(ed25519.NewKeyFromSeed(bytes.Repeat([]byte{39}, ed25519.SeedSize)), "654321")
	d, valid, e := s.Hub.AuthenticateDeviceToken(ctx, next.DeviceID, next.DeviceToken)
	if e != nil || !valid || d.RobotID != "" {
		t.Fatal("new key should clear robot binding", e)
	}
	// Model a subsequent authorized admin rebind, not a claimed device-token ability.
	if _, e = db.Exec(ctx, `UPDATE devices SET robot_id='new-robot' WHERE device_id=?`, next.DeviceID); e != nil {
		t.Fatal(e)
	}
	if e = s.ensureOpenAPISchema(ctx); e != nil {
		t.Fatal(e)
	}
	bindRobotCallback(t, db, "new-robot", 11, "https://synthetic.invalid/new-owner")
	var sent string
	calls := 0
	client := &http.Client{Transport: queryRetentionTransport(func(r *http.Request) (*http.Response, error) {
		calls++
		b, _ := io.ReadAll(r.Body)
		sent = r.URL.String() + " " + string(b)
		return &http.Response{StatusCode: 204, Body: io.NopCloser(strings.NewReader("")), Header: http.Header{}}, nil
	})}
	w, e := NewOutboxWorker(db, OutboxConfig{Client: client, CallbackSecret: "synthetic-only"}, nil)
	if e != nil {
		t.Fatal(e)
	}
	w.QueryRetention = q
	w.now = func() time.Time { return now }
	if e = w.DeliverDue(ctx); e != nil {
		t.Fatal(e)
	}
	if calls != 0 {
		t.Errorf("CROSS_PAIR_DELIVERY: old retained body sent after changed-key re-pair and admin rebind: %s", sent)
	}
}
