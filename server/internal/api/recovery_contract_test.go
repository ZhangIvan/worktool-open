package api

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/gateway"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
)

// Direct HTTP handler calls only: no listener, WebSocket, scheduler, device or
// send loop. Fixed synthetic signing seed and disposable in-memory database.
func recoveryHTTPFixture(t *testing.T) (*Server, *sqlite.DB, ed25519.PrivateKey, time.Time) {
	t.Helper()
	db, err := sqlite.OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	now := time.Unix(1700000000, 0)
	machine := statemachine.Default()
	hub := gateway.New(db, nil, machine, log.New(io.Discard, "", 0))
	hub.SetNow(func() time.Time { return now })
	s := NewServer(db, hub, nil, machine, log.New(io.Discard, "", 0))
	s.Now = func() time.Time { return now }
	key := ed25519.NewKeyFromSeed(bytes.Repeat([]byte{37}, ed25519.SeedSize))
	return s, db, key, now
}

func recoveryPairRequest(t *testing.T, s *Server, key ed25519.PrivateKey, negotiated bool, code string) *httptest.ResponseRecorder {
	t.Helper()
	body, _ := json.Marshal(map[string]string{"pairingCode": code, "deviceId": "synthetic-http-device", "ed25519PublicKey": hex.EncodeToString(key.Public().(ed25519.PublicKey)), "x25519EphemeralPublicKey": strings.Repeat("cd", 32)})
	r := httptest.NewRequest(http.MethodPost, "https://synthetic.invalid/api/v2/pair", bytes.NewReader(body))
	if negotiated {
		r.Header.Set("X-WorkTool-Recovery-Binding", "1")
	}
	w := httptest.NewRecorder()
	s.HandlePair(w, r)
	return w
}

func recoveryRenewRequest(t *testing.T, hub *gateway.Hub, key ed25519.PrivateKey, now time.Time, negotiated bool, sign bool) *httptest.ResponseRecorder {
	t.Helper()
	deviceID := "synthetic-http-device"
	body := map[string]any{"deviceId": deviceID}
	if sign {
		nonce := "synthetic-recovery-nonce"
		proof := fmt.Sprintf("%s|%d|%s", deviceID, now.UnixMilli(), nonce)
		body["renegotiate"] = map[string]any{"ts": now.UnixMilli(), "nonce": nonce, "signature": hex.EncodeToString(ed25519.Sign(key, []byte(proof)))}
	}
	raw, _ := json.Marshal(body)
	r := httptest.NewRequest(http.MethodPost, "https://synthetic.invalid/api/v2/device-sessions", bytes.NewReader(raw))
	if negotiated {
		r.Header.Set("X-WorkTool-Recovery-Binding", "1")
	}
	w := httptest.NewRecorder()
	hub.HandleCreateSession(w, r)
	return w
}

func TestRecoveryHTTPPairNegotiationAndAuthenticatedRenewal(t *testing.T) {
	s, db, key, now := recoveryHTTPFixture(t)
	if err := db.CreatePairingCode(context.Background(), sha256Hex("123456"), now.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	w := recoveryPairRequest(t, s, key, true, "123456")
	if w.Code != http.StatusCreated {
		t.Fatalf("pair status %d", w.Code)
	}
	var paired pairResponse
	if err := json.Unmarshal(w.Body.Bytes(), &paired); err != nil {
		t.Fatal(err)
	}
	if paired.RecoveryBinding == nil || paired.RecoveryBinding.DeviceID != paired.DeviceID || paired.RecoveryBinding.TokenVersion != paired.TokenVersion {
		t.Fatal("pair identity absent or inconsistent")
	}
	stored, err := db.RecoveryIdentityFor(context.Background(), paired.DeviceID, sha256Hex(paired.DeviceToken), 1)
	if err != nil || stored == nil || *stored != *paired.RecoveryBinding {
		t.Fatal("response differs from durable identity")
	}
	// A live credential in memory is not proof that the HTTP requester owns it.
	unproved := recoveryRenewRequest(t, s.Hub, key, now, true, false)
	if unproved.Code != http.StatusCreated {
		t.Fatalf("legacy session status %d", unproved.Code)
	}
	var ordinary map[string]json.RawMessage
	json.Unmarshal(unproved.Body.Bytes(), &ordinary)
	if _, ok := ordinary["recoveryBinding"]; ok {
		t.Fatal("unproved session issued identity")
	}
	// New Hub models restart with no active in-memory token. Signed renewal is
	// the real existing authentication route, not a store-only shortcut.
	hub := gateway.New(db, nil, statemachine.Default(), log.New(io.Discard, "", 0))
	hub.SetNow(func() time.Time { return now })
	renew := recoveryRenewRequest(t, hub, key, now, true, true)
	if renew.Code != http.StatusCreated {
		t.Fatalf("renew status %d", renew.Code)
	}
	var out struct {
		RecoveryBinding *sqlite.RecoveryIdentity `json:"recoveryBinding"`
		TokenVersion    int64                    `json:"tokenVersion"`
		DeviceToken     string                   `json:"deviceToken"`
	}
	if err := json.Unmarshal(renew.Body.Bytes(), &out); err != nil {
		t.Fatal(err)
	}
	if out.RecoveryBinding == nil || out.RecoveryBinding.Realm != stored.Realm || out.RecoveryBinding.PairingIncarnation != stored.PairingIncarnation || out.RecoveryBinding.PreviousTokenVersion != 1 || out.TokenVersion != 2 {
		t.Fatal("authenticated continuity absent")
	}
	current, err := db.RecoveryIdentityFor(context.Background(), paired.DeviceID, sha256Hex(out.DeviceToken), 2)
	if err != nil || current == nil || *current != *out.RecoveryBinding {
		t.Fatal("renew assertion not durable")
	}
	if exportDir := os.Getenv("WT_RECOVERY_HTTP_FIXTURES"); exportDir != "" {
		exportRecoveryHTTPFixture(t, exportDir, "pair.json", w.Body.Bytes())
		exportRecoveryHTTPFixture(t, exportDir, "renew.json", renew.Body.Bytes())
	}
}

func exportRecoveryHTTPFixture(t *testing.T, dir, name string, body []byte) {
	t.Helper()
	f, err := os.OpenFile(filepath.Join(dir, name), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		t.Fatal(err)
	}
	_, writeErr := f.Write(body)
	closeErr := f.Close()
	if writeErr != nil || closeErr != nil {
		t.Fatalf("export response: write=%v close=%v", writeErr, closeErr)
	}
}

func TestRecoveryHTTPLegacyCompatibilityAndMissingProof(t *testing.T) {
	s, db, key, now := recoveryHTTPFixture(t)
	if err := db.CreatePairingCode(context.Background(), sha256Hex("123456"), now.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	w := recoveryPairRequest(t, s, key, false, "123456")
	if w.Code != http.StatusCreated {
		t.Fatalf("legacy pair status %d", w.Code)
	}
	var out map[string]json.RawMessage
	json.Unmarshal(w.Body.Bytes(), &out)
	if _, ok := out["recoveryBinding"]; ok {
		t.Fatal("old client response shape changed")
	}
	hub := gateway.New(db, nil, statemachine.Default(), log.New(io.Discard, "", 0))
	hub.SetNow(func() time.Time { return now })
	if w := recoveryRenewRequest(t, hub, key, now, true, false); w.Code != http.StatusUnauthorized {
		t.Fatal("missing proof accepted")
	}
	w = recoveryRenewRequest(t, hub, key, now, true, true)
	if w.Code != http.StatusCreated {
		t.Fatalf("legacy renew status %d", w.Code)
	}
	out = nil
	json.Unmarshal(w.Body.Bytes(), &out)
	if _, ok := out["recoveryBinding"]; ok {
		t.Fatal("legacy device automatically enrolled")
	}
}

func TestRecoveryHTTPRejectedPairAndAtomicFailure(t *testing.T) {
	s, db, key, now := recoveryHTTPFixture(t)
	if w := recoveryPairRequest(t, s, key, true, "000000"); w.Code != http.StatusForbidden {
		t.Fatal("invalid pairing code accepted")
	}
	if err := db.CreatePairingCode(context.Background(), sha256Hex("123456"), now.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(context.Background(), `CREATE TEMP TRIGGER reject_recovery_session BEFORE INSERT ON device_sessions BEGIN SELECT RAISE(ABORT,'synthetic session failure'); END`); err != nil {
		t.Fatal(err)
	}
	w := recoveryPairRequest(t, s, key, true, "123456")
	if w.Code != http.StatusInternalServerError {
		t.Fatalf("failed pair status %d", w.Code)
	}
	if strings.Contains(w.Body.String(), "recoveryBinding") || strings.Contains(w.Body.String(), "deviceToken") {
		t.Fatal("failure returned credential assertion")
	}
	if _, exists, err := db.GetDevice(context.Background(), "synthetic-http-device"); err != nil || exists {
		t.Fatal("failed pair partially installed device")
	}
}
