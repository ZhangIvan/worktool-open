package gateway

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
	"runtime"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// Hold SQLite's only connection while renewal waits. The registry lock must
// remain available to unrelated Hub operations, with no socket or sleep timing.
func TestRenewSessionDoesNotHoldRegistryWhileWaitingForDB(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	db, err := sqlite.OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	h := New(db, nil, nil, log.New(io.Discard, "", 0))
	d := sqlite.Device{DeviceID: "synthetic-lock-01", Ed25519PublicKey: "synthetic-key", TokenHash: "synthetic-hash", TokenVersion: 1, Status: "active", PairedAt: time.Now()}
	if err := db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	tx, err := db.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	done := make(chan error, 1)
	go func() {
		done <- h.commitRenegotiatedSession(ctx, d, &LiveCred{DeviceID: d.DeviceID, TokenHex: "synthetic-new-token", TokenVersion: 2}, sqlite.Session{SessionID: "synthetic-lock-session", DeviceID: d.DeviceID, CreatedAt: time.Now()})
	}()
	for h.renewCommitMu.TryLock() {
		h.renewCommitMu.Unlock()
		select {
		case <-ctx.Done():
			t.Fatal("renewal did not acquire its commit lock")
		default:
			runtime.Gosched()
		}
	}
	registry := make(chan struct{})
	go func() { h.getCred("unrelated-synthetic-device"); close(registry) }()
	select {
	case <-registry:
	case <-ctx.Done():
		t.Fatal("registry blocked behind SQLite renewal")
	}
	if err := tx.Rollback(); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("renewal did not finish after SQLite release")
	}
	if got := h.getCred(d.DeviceID); got == nil || got.TokenVersion != 2 {
		t.Fatal("successful commit did not publish")
	}
}

// All requests use ordinary valid Ed25519 proofs. Recorder calls open no sockets.
func TestRenegotiateBindingSnapshot(t *testing.T) {
	for _, scenario := range []string{"normal", "unbind", "rebind", "delete", "key", "version", "hash", "x25519", "paired_at", "status", "ignore_update", "update_failure", "session_failure", "commit_failure", "invalid_session_key", "competing_renew", "same_hub_renew"} {
		t.Run(scenario, func(t *testing.T) {
			ctx := context.Background()
			db, err := sqlite.OpenMem()
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = db.Close() })
			h := New(db, nil, nil, log.New(io.Discard, "", 0))
			now := time.Now().UTC()
			pub, priv, err := ed25519.GenerateKey(nil)
			if err != nil {
				t.Fatal(err)
			}
			_, xpub, err := wire.GenerateX25519()
			if err != nil {
				t.Fatal(err)
			}
			d := sqlite.Device{DeviceID: "synthetic-renew-01", RobotID: "synthetic-old", DeviceName: "synthetic", Ed25519PublicKey: hex.EncodeToString(pub), DeviceX25519Public: xpub, TokenHash: sha256Hex("synthetic-old-token"), TokenVersion: 7, Status: "active", Epoch: 4, PairedAt: now}
			if err := db.UpsertDevice(ctx, d); err != nil {
				t.Fatal(err)
			}
			exec := func(q string, args ...any) {
				t.Helper()
				if _, err := db.Exec(ctx, q, args...); err != nil {
					t.Fatal(err)
				}
			}
			request := func(nonce string) *http.Request {
				p := &renegotiateProof{Ts: now.UnixMilli(), Nonce: nonce}
				p.Signature = hex.EncodeToString(ed25519.Sign(priv, []byte(fmt.Sprintf("%s|%d|%s", d.DeviceID, p.Ts, p.Nonce))))
				req := createSessionRequest{DeviceID: d.DeviceID, Renegotiate: p}
				if scenario == "invalid_session_key" {
					req.X25519EphemeralPublicKey = "invalid"
				}
				body, err := json.Marshal(req)
				if err != nil {
					t.Fatal(err)
				}
				return httptest.NewRequest(http.MethodPost, "/api/v2/device-sessions", bytes.NewReader(body))
			}
			wantRobot, wantCode, wantSessions := d.RobotID, http.StatusCreated, "1"
			switch scenario {
			case "delete", "key", "version", "hash", "x25519", "paired_at", "status", "ignore_update", "competing_renew", "same_hub_renew":
				wantCode, wantSessions = http.StatusUnauthorized, "0"
			case "update_failure", "session_failure", "commit_failure":
				wantCode, wantSessions = http.StatusInternalServerError, "0"
			case "invalid_session_key":
				wantCode, wantSessions = http.StatusBadRequest, "0"
			}
			fired := false
			winnerHash := ""
			// The first Now call is after GetDevice and getCred, before the write.
			h.SetNow(func() time.Time {
				if fired {
					return now
				}
				fired = true
				switch scenario {
				case "unbind":
					exec("UPDATE devices SET robot_id=NULL WHERE device_id=?", d.DeviceID)
					wantRobot = ""
				case "rebind":
					exec("UPDATE devices SET robot_id=? WHERE device_id=?", "synthetic-new", d.DeviceID)
					wantRobot = "synthetic-new"
				case "delete":
					if _, err := db.DeleteDevice(ctx, d.DeviceID); err != nil {
						t.Fatal(err)
					}
				case "key":
					exec("UPDATE devices SET ed25519_public_key=? WHERE device_id=?", "replacement-synthetic-key", d.DeviceID)
				case "version":
					exec("UPDATE devices SET token_version=token_version+1 WHERE device_id=?", d.DeviceID)
				case "hash":
					exec("UPDATE devices SET token_hash=? WHERE device_id=?", "replacement-synthetic-hash", d.DeviceID)
				case "status":
					exec("UPDATE devices SET status='revoked' WHERE device_id=?", d.DeviceID)
				case "x25519":
					exec("UPDATE devices SET device_x25519_public='replacement-synthetic-x25519' WHERE device_id=?", d.DeviceID)
				case "paired_at":
					exec("UPDATE devices SET paired_at=paired_at+1 WHERE device_id=?", d.DeviceID)
				case "ignore_update":
					exec("CREATE TEMP TRIGGER reject_rotation BEFORE UPDATE OF token_hash ON devices BEGIN SELECT RAISE(IGNORE); END")
				case "update_failure":
					exec("CREATE TEMP TRIGGER reject_rotation BEFORE UPDATE OF token_hash ON devices BEGIN SELECT RAISE(ABORT, 'synthetic update failure'); END")
				case "session_failure":
					exec("CREATE TEMP TRIGGER reject_session BEFORE INSERT ON device_sessions BEGIN SELECT RAISE(ABORT, 'synthetic session failure'); END")
				case "commit_failure":
					exec("PRAGMA foreign_keys=ON")
					rows, err := db.QueryDump(ctx, "PRAGMA foreign_keys")
					if err != nil || len(rows) != 1 || rows[0][0] != "1" {
						t.Fatalf("synthetic FK injection unavailable: %v %v", rows, err)
					}
					exec("CREATE TABLE synthetic_parent(id INTEGER PRIMARY KEY)")
					exec("CREATE TABLE synthetic_child(id INTEGER REFERENCES synthetic_parent(id) DEFERRABLE INITIALLY DEFERRED)")
					exec("CREATE TEMP TRIGGER reject_commit AFTER INSERT ON device_sessions BEGIN INSERT INTO synthetic_child VALUES(42); END")
				case "competing_renew", "same_hub_renew":
					other := New(db, nil, nil, log.New(io.Discard, "", 0))
					other.SetNow(func() time.Time { return now })
					if scenario == "same_hub_renew" {
						other = h
					}
					w := httptest.NewRecorder()
					other.HandleCreateSession(w, request("synthetic-winner"))
					if w.Code != http.StatusCreated {
						t.Fatalf("competitor status=%d", w.Code)
					}
					wantSessions = "1"
					winnerHash = sha256Hex(other.getCred(d.DeviceID).TokenHex)
				}
				return now
			})
			w := httptest.NewRecorder()
			h.HandleCreateSession(w, request("synthetic-outer"))
			if w.Code != wantCode {
				t.Errorf("status=%d want=%d", w.Code, wantCode)
			}
			got, exists, err := db.GetDevice(ctx, d.DeviceID)
			if err != nil {
				t.Fatal(err)
			}
			if scenario == "delete" {
				if exists {
					t.Error("deleted device resurrected")
				}
			} else {
				if !exists {
					t.Fatal("device missing")
				}
				if got.RobotID != wantRobot {
					t.Errorf("robot=%q want=%q", got.RobotID, wantRobot)
				}
				wantVersion, wantHash := d.TokenVersion, d.TokenHash
				if wantCode == http.StatusCreated || scenario == "version" || winnerHash != "" {
					wantVersion++
				}
				if got.TokenVersion != wantVersion {
					t.Errorf("version=%d want=%d", got.TokenVersion, wantVersion)
				}
				if scenario == "hash" {
					wantHash = "replacement-synthetic-hash"
				}
				if winnerHash != "" {
					wantHash = winnerHash
				}
				if wantCode != http.StatusCreated && got.TokenHash != wantHash {
					t.Error("failed request changed credential hash")
				}
				if scenario == "key" && got.Ed25519PublicKey != "replacement-synthetic-key" {
					t.Error("old identity resurrected")
				}
				if scenario == "status" && got.Status != "revoked" {
					t.Error("status resurrected")
				}
				wantX := d.DeviceX25519Public
				if scenario == "x25519" {
					wantX = "replacement-synthetic-x25519"
				}
				if got.DeviceName != d.DeviceName || got.DeviceX25519Public != wantX || got.Epoch != d.Epoch {
					t.Error("unrelated fields changed")
				}
			}
			rows, err := db.QueryDump(ctx, "SELECT COUNT(*) FROM device_sessions")
			if err != nil {
				t.Fatal(err)
			}
			if rows[0][0] != wantSessions {
				t.Errorf("sessions=%s want=%s", rows[0][0], wantSessions)
			}
			if wantCode != http.StatusCreated && scenario != "same_hub_renew" && h.getCred(d.DeviceID) != nil {
				t.Error("failed request published credential")
			}
			if scenario == "same_hub_renew" && sha256Hex(h.getCred(d.DeviceID).TokenHex) != winnerHash {
				t.Error("loser overwrote winning live credential")
			}
			if wantCode == http.StatusCreated {
				var resp createSessionResponse
				if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
					t.Fatal(err)
				}
				if !resp.CredentialRotated || resp.TokenVersion != 8 || sha256Hex(resp.DeviceToken) != got.TokenHash {
					t.Error("invalid legacy renewal response")
				}
				// Old clients omit X25519 override and use the registered public key.
				s, ok, err := db.GetSession(ctx, resp.SessionID)
				if err != nil || !ok || s.DeviceX25519Public != xpub {
					t.Error("registered session key fallback failed")
				}
				body, _ := json.Marshal(createSessionRequest{DeviceID: d.DeviceID})
				w2 := httptest.NewRecorder()
				h.HandleCreateSession(w2, httptest.NewRequest(http.MethodPost, "/api/v2/device-sessions", bytes.NewReader(body)))
				if w2.Code != http.StatusCreated {
					t.Errorf("existing credential session=%d", w2.Code)
				}
			}
		})
	}
}
