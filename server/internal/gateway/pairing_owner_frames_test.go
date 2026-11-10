package gateway_test

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"

	"cn.worktool.open/server/internal/gateway"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// Only synthetic keys, in-memory SQLite and the existing loopback HTTP/WS
// harness are used. These exercise actual pair/session/frame dispatch routes.
func pairingRetentionFixture(t *testing.T) (*testApp, *deviceMaterial) {
	t.Helper()
	a := newTestApp(t)
	m := a.pairDevice(t)
	bindPairingTestRobot(t, a, m.deviceID, "synthetic-owner-old")
	ctx := context.Background()
	q, err := a.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: time.Now().Add(-time.Minute), Digest: func(b []byte) (string, error) { return sha256Hex(string(b)), nil }})
	if err != nil {
		t.Fatal(err)
	}
	if err := a.apiSrv.EnableSyntheticQueryRetention(q); err != nil {
		t.Fatal(err)
	}
	return a, m
}

func bindPairingTestRobot(t *testing.T, a *testApp, device, robot string) {
	t.Helper()
	if _, err := a.db.Exec(context.Background(), `UPDATE devices SET robot_id=? WHERE device_id=?`, robot, device); err != nil {
		t.Fatal(err)
	}
}

func repairPairingTestDevice(t *testing.T, a *testApp, old *deviceMaterial, newKey bool) *deviceMaterial {
	t.Helper()
	m := *old
	if newKey {
		pub, priv, err := ed25519.GenerateKey(nil)
		if err != nil {
			t.Fatal(err)
		}
		m.edPubHex, m.edPriv = toHex(pub), priv
		m.xPrivHex, m.xPubHex, err = wire.GenerateX25519()
		if err != nil {
			t.Fatal(err)
		}
	}
	code, err := a.apiSrv.CreatePairingCode()
	if err != nil {
		t.Fatal(err)
	}
	resp := a.post(t, "/api/v2/pair", map[string]string{"pairingCode": code, "deviceId": m.deviceID, "deviceName": "synthetic-owner", "ed25519PublicKey": m.edPubHex, "x25519EphemeralPublicKey": m.xPubHex})
	if resp.code != http.StatusCreated {
		t.Fatalf("repair status=%d body=%s", resp.code, resp.body)
	}
	var result struct{ DeviceID, DeviceToken, SessionID string }
	if err := json.Unmarshal(resp.body, &result); err != nil {
		t.Fatal(err)
	}
	if result.DeviceID != m.deviceID || result.DeviceToken == old.tokenHex {
		t.Fatal("repair did not retain device ID and replace credentials")
	}
	m.tokenHex, m.sessionID = result.DeviceToken, result.SessionID
	bindPairingTestRobot(t, a, m.deviceID, "synthetic-owner-new")
	return &m
}

func pairingTestHello(t *testing.T, c *deviceClient) {
	t.Helper()
	id, ts := wire.NewUUID(), time.Now().UnixMilli()
	nonce, err := wire.RandomHex(16)
	if err != nil {
		t.Fatal(err)
	}
	mac, err := wire.ComputeHMAC(c.tokenHex, "", id, 1, ts, nonce, wire.EmptyPayloadDigest)
	if err != nil {
		t.Fatal(err)
	}
	c.outSeq = 1
	c.send(testJSON(map[string]any{"type": "hello", "deviceId": c.m.deviceID, "tokenVersion": c.tokenVer, "lastEpoch": 0, "lastReceivedSeq": 0,
		"capabilities": map[string]any{"clientVersion": "synthetic-owner", "encryptTypeMax": 2, "commands": []int{506}},
		"meta":         wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1, EventID: id, TokenVersion: c.tokenVer}}))
}

func openPairingTestSession(t *testing.T, a *testApp, m *deviceMaterial, tokenVersion int64) (*deviceClient, string) {
	t.Helper()
	url, pub, _, _ := a.createSession(t, m, nil)
	c := dialV2(t, url, m, pub, m.tokenHex, tokenVersion)
	pairingTestHello(t, c)
	sid := url[strings.LastIndex(url, "/")+1:]
	c.readHelloAck(sid, 1)
	waitFor(t, 3*time.Second, func() (bool, string) { return a.hub.HasActiveSession(m.deviceID), "" })
	// hello_ack and registry publication precede automatic flush/recovery.
	// A persisted authenticated heartbeat proves that startup is fully done.
	heartbeat := c.buildFrame(wire.SocketHeartbeat, nil, "", nil)
	env, err := wire.DecodeEnvelope(heartbeat)
	if err != nil {
		t.Fatal(err)
	}
	meta, err := env.V2Meta()
	if err != nil {
		t.Fatal(err)
	}
	c.send(heartbeat)
	waitFor(t, 3*time.Second, func() (bool, string) {
		return reliableCount(t, a, `SELECT count(*) FROM inbound_events WHERE device_id=? AND event_id=?`, m.deviceID, meta.EventID) == "1", ""
	})
	return c, sid
}

func insertPairingTestQuery(t *testing.T, a *testApp, device, id, state string) {
	t.Helper()
	if err := a.db.InsertCommand(context.Background(), nil, sqlite.Command{CommandID: id, Target: device, CommandType: 506, Payload: `{"type":506,"messageId":"synthetic-request"}`, State: state, CreatedAt: time.Now().UTC()}); err != nil {
		t.Fatal(err)
	}
}

func sendPairingTestQuery(t *testing.T, a *testApp, c *deviceClient, id string) {
	t.Helper()
	// Query owner rejection is observed through a subsequent authenticated heartbeat,
	// not by mixing an unrelated passive report into the query frame.
	c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(`[{"type":506,"corpList":[],"messageId":"synthetic-request"}]`), id, nil))
	heartbeat := c.buildFrame(wire.SocketHeartbeat, nil, "", nil)
	env, err := wire.DecodeEnvelope(heartbeat)
	if err != nil {
		t.Fatal(err)
	}
	meta, err := env.V2Meta()
	if err != nil {
		t.Fatal(err)
	}
	c.send(heartbeat)
	waitFor(t, 3*time.Second, func() (bool, string) {
		return reliableCount(t, a, `SELECT count(*) FROM inbound_events WHERE event_id=?`, meta.EventID) == "1", ""
	})
}

func TestPairingOwnerActualSignedFrames(t *testing.T) {
	for _, key := range []string{"same-key", "new-key"} {
		for _, direction := range []string{"old-session-new-command", "new-session-old-command"} {
			t.Run(key+"/"+direction, func(t *testing.T) {
				a, old := pairingRetentionFixture(t)
				c, _ := openPairingTestSession(t, a, old, 1)
				oldID, newID := wire.NewUUID(), wire.NewUUID()
				insertPairingTestQuery(t, a, old.deviceID, oldID, "execution_unknown")
				current := repairPairingTestDevice(t, a, old, key == "new-key")
				if direction == "old-session-new-command" {
					insertPairingTestQuery(t, a, current.deviceID, newID, "queued")
					if n, err := a.hub.DispatchQueued(context.Background(), current.deviceID); n != 0 || err == nil {
						t.Fatalf("stale session outbound dispatch=%d err=%v", n, err)
					}
					c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(`[{"type":506,"corpList":[],"messageId":"synthetic-request"}]`), newID, nil))
					c.expectClose(wire.CloseAuthFailure)
				} else {
					c, _ = openPairingTestSession(t, a, current, 1)
					sendPairingTestQuery(t, a, c, oldID)
				}
				if got := reliableCount(t, a, `SELECT count(*) FROM query_retention_v1`); got != "0" {
					t.Fatal("cross-pair query body admitted", got)
				}
				if got := reliableCount(t, a, `SELECT count(*) FROM outbox WHERE kind='query_result'`); got != "0" {
					t.Fatal("cross-pair callback escaped", got)
				}
			})
		}
	}
}

func TestPairingOwnerActualSessionStartupAndHello(t *testing.T) {
	for _, when := range []string{"before-upgrade", "after-upgrade"} {
		t.Run(when, func(t *testing.T) {
			a := newTestApp(t)
			m := a.pairDevice(t)
			url, pub, _, _ := a.createSession(t, m, nil)
			var c *deviceClient
			if when == "after-upgrade" {
				c = dialV2(t, url, m, pub, m.tokenHex, 1)
			}
			repairPairingTestDevice(t, a, m, false)
			if c == nil {
				conn, response, err := websocket.DefaultDialer.Dial(url, nil)
				if conn != nil {
					conn.Close()
				}
				if response != nil {
					defer response.Body.Close()
				}
				if err == nil || response == nil || response.StatusCode != http.StatusUnauthorized {
					t.Fatalf("stale pending session upgrade err=%v response=%v", err, response)
				}
			} else {
				pairingTestHello(t, c) // valid old-token HMAC must still be fenced
				c.expectClose(wire.CloseAuthFailure)
			}
		})
	}
}

func TestPairingOwnerEstablishedSessionSurvivesAuthenticatedRenewal(t *testing.T) {
	a, m := pairingRetentionFixture(t)
	c, sid := openPairingTestSession(t, a, m, 1)
	ctx := context.Background()
	before, ok, err := a.db.SessionPairingOwner(ctx, sid, m.deviceID)
	if err != nil || !ok {
		t.Fatal(before, ok, err)
	}
	// A restarted credential registry forces the real Ed25519 renewal handler.
	// The established session remains on the original hub and its old token.
	renewal := gateway.New(a.db, a.pipeline, nil, testLogger{t})
	ts, nonce := time.Now().UnixMilli(), "synthetic-renew-owner"
	signature := toHex(ed25519.Sign(m.edPriv, []byte(fmt.Sprintf("%s|%d|%s", m.deviceID, ts, nonce))))
	body := testJSON(map[string]any{"deviceId": m.deviceID, "renegotiate": map[string]any{"ts": ts, "nonce": nonce, "signature": signature}})
	w := httptest.NewRecorder()
	renewal.HandleCreateSession(w, httptest.NewRequest(http.MethodPost, "/api/v2/device-sessions", bytes.NewReader(body)))
	if w.Code != http.StatusCreated {
		t.Fatalf("renewal status=%d body=%s", w.Code, w.Body.String())
	}
	var result struct {
		DeviceToken  string
		TokenVersion int64
	}
	if err := json.Unmarshal(w.Body.Bytes(), &result); err != nil || result.TokenVersion != 2 {
		t.Fatal(result, err)
	}
	a.hub.PutCred(&gateway.LiveCred{DeviceID: m.deviceID, TokenHex: result.DeviceToken, TokenVersion: result.TokenVersion})
	after, ok, err := a.db.SessionPairingOwner(ctx, sid, m.deviceID)
	if err != nil || !ok || before.Realm != after.Realm || before.Incarnation != after.Incarnation {
		t.Fatal("renewal changed pairing", before, after, ok, err)
	}
	id := wire.NewUUID()
	insertPairingTestQuery(t, a, m.deviceID, id, "execution_unknown")
	sendPairingTestQuery(t, a, c, id)
	if got := reliableCount(t, a, `SELECT count(*) FROM query_retention_v1 WHERE command_id=?`, id); got != "1" {
		t.Fatal("same-pair established session lost D2 authority after renewal", got)
	}
}

func TestPairingOwnerReliableAdmissionAndDurableProcessing(t *testing.T) {
	for _, purpose := range []string{"report", "result"} {
		payload := `[{"type":506,"corpList":[],"messageId":"synthetic-request"}]`
		if purpose == "result" {
			payload = `[{"type":506,"errorCode":0,"errorReason":"","timeCost":1}]`
		}
		for _, scenario := range []string{"same-pair", "old-session-new-command", "new-session-old-command", "committed-then-repair"} {
			t.Run(purpose+"/"+scenario, func(t *testing.T) {
				a, old := pairingRetentionFixture(t)
				// Reverse assembly order: ordinary D2 is already enabled above.
				if err := a.hub.EnableSyntheticReliableIngest(context.Background(), "synthetic-gateway", map[string]string{old.deviceID: "synthetic-pairing-v1"}, sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err != nil {
					t.Fatal(err)
				}
				c, sid := openReliableSession(t, a, old, 2, 0, 0, 1)
				id := wire.NewUUID()
				insertPairingTestQuery(t, a, old.deviceID, id, "execution_unknown")
				e := reliableEvent(t, old, id, purpose, payload)
				if scenario == "same-pair" || scenario == "committed-then-repair" {
					sendReliable(t, c, sid, e, true)
					if got := reliableCount(t, a, `SELECT state FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID); got != "PENDING" {
						t.Fatal("ACK unexpectedly processed record", got)
					}
					if got := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, id); got != "execution_unknown" {
						t.Fatal("ACK changed execution state", got)
					}
					if scenario == "committed-then-repair" {
						repairPairingTestDevice(t, a, old, true)
					}
					n, err := a.hub.ProcessSyntheticReliableBatch(context.Background(), 1)
					if n != 1 || ((err == nil) != (scenario == "same-pair")) {
						t.Fatalf("process n=%d err=%v", n, err)
					}
					want := "DONE"
					if scenario != "same-pair" {
						want = "PENDING"
					}
					if got := reliableCount(t, a, `SELECT state FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID); got != want {
						t.Fatalf("inbox state=%s want=%s", got, want)
					}
					wantState := "execution_unknown"
					if purpose == "result" && scenario == "same-pair" {
						wantState = "succeeded"
					}
					if got := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, id); got != wantState {
						t.Fatalf("command state=%s want=%s", got, wantState)
					}
					return
				}
				current := repairPairingTestDevice(t, a, old, false)
				closeCode := wire.CloseFrameInvalid
				if scenario == "old-session-new-command" {
					id = wire.NewUUID()
					insertPairingTestQuery(t, a, current.deviceID, id, "execution_unknown")
					e = reliableEvent(t, old, id, purpose, payload)
					closeCode = wire.CloseAuthFailure
				} else {
					c, sid = openReliableSession(t, a, current, 2, 0, 0, 1)
					e = reliableEvent(t, current, id, purpose, payload)
				}
				sendReliable(t, c, sid, e, false)
				// A durable ACK is a data frame, so expectClose also proves none
				// was sent before rejecting the mismatched pairing authority.
				c.expectClose(closeCode)
				if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1`); got != "0" {
					t.Fatal("cross-pair event acknowledged/persisted", got)
				}
				if got := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, id); got != "execution_unknown" {
					t.Fatal("cross-pair event changed execution state", got)
				}
				if got := reliableCount(t, a, `SELECT count(*) FROM reliable_result_v1 WHERE command_id=?`, id); got != "0" {
					t.Fatal("cross-pair terminal evidence was recorded", got)
				}
			})
		}
	}
}

func TestPairingOwnerReliableResultWithoutRetentionRemainsLegacy(t *testing.T) {
	a, m, c, sid := reliableFixture(t)
	id := wire.NewUUID()
	insertPairingTestQuery(t, a, m.deviceID, id, "execution_unknown")
	e := reliableEvent(t, m, id, "result", `[{"type":506,"errorCode":0,"errorReason":"","timeCost":1}]`)
	sendReliable(t, c, sid, e, true)
	if n, err := a.hub.ProcessSyntheticReliableBatch(context.Background(), 1); n != 1 || err != nil {
		t.Fatalf("legacy result processing n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, id); got != "succeeded" {
		t.Fatal("disabled D2 changed legacy terminal processing", got)
	}
}

func TestPairingOwnerLegacyNoEnrollmentAndMissingSessionOwner(t *testing.T) {
	for _, ownedDevice := range []bool{false, true} {
		t.Run(fmt.Sprint(ownedDevice), func(t *testing.T) {
			a, m := pairingRetentionFixture(t)
			if !ownedDevice {
				// Legacy devices come from the old registration API, not HandlePair.
				m.deviceID = "synthetic-legacy-ownerless"
				if err := a.db.UpsertDevice(context.Background(), sqlite.Device{DeviceID: m.deviceID, RobotID: "synthetic-legacy", Ed25519PublicKey: m.edPubHex, DeviceX25519Public: m.xPubHex, TokenHash: sha256Hex(m.tokenHex), TokenVersion: 1, Status: "active", PairedAt: time.Now()}); err != nil {
					t.Fatal(err)
				}
				a.hub.PutCred(&gateway.LiveCred{DeviceID: m.deviceID, TokenHex: m.tokenHex, TokenVersion: 1})
			}
			priv, pub, err := wire.GenerateX25519()
			if err != nil {
				t.Fatal(err)
			}
			sid := wire.NewUUID()
			if err := a.db.CreateSession(context.Background(), sqlite.Session{SessionID: sid, DeviceID: m.deviceID, ServerX25519Private: priv, ServerX25519Public: pub, DeviceX25519Public: m.xPubHex, CreatedAt: time.Now()}); err != nil {
				t.Fatal(err)
			}
			url := "ws" + strings.TrimPrefix(a.httpSrv.URL, "http") + "/api/v2/device-sessions/" + sid
			if ownedDevice {
				conn, response, err := websocket.DefaultDialer.Dial(url, nil)
				if conn != nil {
					conn.Close()
				}
				if response != nil {
					defer response.Body.Close()
				}
				if err == nil || response == nil || response.StatusCode != http.StatusUnauthorized {
					t.Fatalf("ownerless session joined owned device err=%v response=%v", err, response)
				}
				return
			}
			c := dialV2(t, url, m, pub, m.tokenHex, 1)
			pairingTestHello(t, c)
			c.readHelloAck(sid, 1)
			id := wire.NewUUID()
			err = a.db.InsertCommand(context.Background(), nil, sqlite.Command{CommandID: id, Target: m.deviceID, CommandType: 506, Payload: `{"type":506,"messageId":"synthetic-request"}`, State: "execution_unknown", CreatedAt: time.Now().UTC()})
			if !errors.Is(err, sqlite.ErrQueryOwnerMissing) {
				t.Fatal("legacy D2 creation did not fail visibly", err)
			}
			if got := reliableCount(t, a, `SELECT count(*) FROM commands WHERE command_id=?`, id); got != "0" {
				t.Fatal("failed legacy D2 creation left a command", got)
			}
			// Legacy communication remains possible, but passive collection needs explicit owner provenance.
			c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(`[{"type":101,"list":[]}]`), "", nil))
			c.expectClose(wire.CloseFrameInvalid)
			if reliableCount(t, a, `SELECT count(*) FROM outbox WHERE kind='report'`) != "0" {
				t.Fatal("ownerless report admitted")
			}
			if got := reliableCount(t, a, `SELECT count(*) FROM query_retention_enrollment_v1 WHERE command_id=?`, id); got != "0" {
				t.Fatal("legacy command silently enrolled", got)
			}
			if got := reliableCount(t, a, `SELECT count(*) FROM query_retention_v1 WHERE command_id=?`, id); got != "0" {
				t.Fatal("legacy ownerless report acquired D2 authority", got)
			}
		})
	}
}

func TestPairingOwnerQueuedCommandCannotCrossRePair(t *testing.T) {
	a, old := pairingRetentionFixture(t)
	id := wire.NewUUID()
	insertPairingTestQuery(t, a, old.deviceID, id, "queued")
	current := repairPairingTestDevice(t, a, old, false)
	c, _ := openPairingTestSession(t, a, current, 1)
	// The report marker is processed after the new hello's automatic flush.
	sendPairingTestQuery(t, a, c, id)
	if n, err := a.hub.DispatchQueued(context.Background(), current.deviceID); n != 0 || err == nil {
		t.Fatalf("old-pair command reached current session: n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, id); got != "queued" {
		t.Fatal("old-pair command dispatched or mutated", got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM query_retention_v1 WHERE command_id=?`, id); got != "0" {
		t.Fatal("old-pair query admitted", got)
	}
}

func TestPairingOwnerRetentionDoesNotBlockOrdinaryDurableReports(t *testing.T) {
	a, m := pairingRetentionFixture(t)
	ctx := context.Background()
	if err := a.hub.EnableSyntheticReliableIngest(ctx, "synthetic-gateway", map[string]string{m.deviceID: "synthetic-pairing-v1"}, sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err != nil {
		t.Fatal(err)
	}
	c, sid := openReliableSession(t, a, m, 2, 0, 0, 1)
	for _, payload := range []string{
		`[{"type":101,"list":[]}]`,
		`[{"type":301,"message":"synthetic-log"}]`,
		`[{"type":302,"message":"synthetic-log"}]`,
		`[{"type":904,"request":"synthetic-observation"}]`,
	} {
		e := reliableEvent(t, m, "", "report", payload)
		sendReliable(t, c, sid, e, true)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1 WHERE state='PENDING'`); got != "4" {
		t.Fatal("ordinary events were not committed before processing", got)
	}
	if n, err := a.hub.ProcessSyntheticReliableBatch(ctx, 8); n != 4 || err != nil {
		t.Fatalf("ordinary durable drain n=%d err=%v", n, err)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1 WHERE state='DONE'`); got != "4" {
		t.Fatal("ordinary durable reports were blocked by D2", got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM outbox WHERE kind IN ('report','device_log')`); got != "3" {
		t.Fatal("ordinary report/log effects missing", got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM audit_log WHERE kind='reliable_recovery_observation'`); got != "1" {
		t.Fatal("ordinary recovery observation missing", got)
	}
	if got := reliableCount(t, a, `SELECT count(*) FROM query_retention_v1`); got != "0" {
		t.Fatal("ordinary reports unexpectedly created D2 rows", got)
	}
}
