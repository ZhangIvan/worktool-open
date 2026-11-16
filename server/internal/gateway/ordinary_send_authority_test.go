package gateway_test

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

func ordinarySendFixture(t *testing.T) (*testApp, *deviceMaterial, scheduler.SubmitRequest, time.Time) {
	t.Helper()
	ctx := context.Background()
	a := newTestApp(t)
	m := a.pairDevice(t)
	if err := a.db.EnableImmutableRobotOwnershipCandidate(ctx); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	const robot = "synthetic-send-owner"
	for _, row := range []struct {
		query string
		args  []any
	}{
		{`INSERT INTO robot_registry_candidate(robot_id,created_ms) VALUES(?,?)`, []any{robot, now.UnixMilli()}},
		{`UPDATE devices SET robot_id=? WHERE device_id=?`, []any{robot, m.deviceID}},
	} {
		if _, err := a.db.Exec(ctx, row.query, row.args...); err != nil {
			t.Fatal(err)
		}
	}
	if err := a.db.InsertAPIToken(ctx, "synthetic-authority-token", robot, "default", now); err != nil {
		t.Fatal(err)
	}
	const payload = `{"type":203,"targetRoom":"synthetic-room","receivedContent":"synthetic-body"}`
	req := scheduler.SubmitRequest{
		OwnerScope: sqlite.AuthenticatedCommandAdmissionScope(sqlite.APIToken{TokenHash: "synthetic-authority-token", RobotID: robot, Tenant: "default"}),
		Tenant:     "default", Actor: "isolated", Target: m.deviceID, CommandType: 203, Payload: payload,
	}
	return a, m, req, now
}

func TestOrdinarySendAuthorityNewOwnerDispatchAndOldHead(t *testing.T) {
	a, m, req, now := ordinarySendFixture(t)
	ctx := context.Background()
	payload := req.Payload
	for i := 0; i < 65; i++ {
		if err := a.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: wire.NewUUID(), CommandType: 203,
			Target: m.deviceID, CreatedAt: now.Add(-time.Minute), State: "queued", Payload: payload}); err != nil {
			t.Fatal(err)
		}
	}
	forged := req
	forged.Payload = `{"type":203,"targetRoom":"synthetic-room","receivedContent":"synthetic-body","sendAuthorityV1":{}}`
	if _, err := a.pipeline.Submit(ctx, forged); err == nil {
		t.Fatal("request supplied its own authority stamp")
	}
	result, err := a.pipeline.Submit(ctx, req)
	if err != nil || result.State != "queued" {
		t.Fatalf("submit=%+v %v", result, err)
	}

	// A real signed and encrypted ordinary loopback WebSocket, with a synthetic owner.
	url, pub, _, _ := a.createSession(t, m, nil)
	c := dialV2(t, url, m, pub, m.tokenHex, 1)
	sid := url[strings.LastIndex(url, "/")+1:]
	eventId, ts := wire.NewUUID(), time.Now().UnixMilli()
	nonce, _ := wire.RandomHex(16)
	mac, _ := wire.ComputeHMAC(c.tokenHex, "", eventId, 1, ts, nonce, wire.EmptyPayloadDigest)
	c.outSeq = 1
	c.send(testJSON(map[string]any{"type": "hello", "deviceId": m.deviceID, "tokenVersion": 1,
		"lastEpoch": 0, "lastReceivedSeq": 0,
		"capabilities": map[string]any{"clientVersion": "isolated-authority", "encryptTypeMax": 2, "commands": []int{203}, "sendAuthorityV1": true},
		"meta":         wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1, EventID: eventId, TokenVersion: 1}}))
	c.readHelloAck(sid, 1)
	frame := c.readFrame()
	meta, err := frame.V2Meta()
	if err != nil || frame.EncryptType != 2 || meta.CommandID != result.CommandID {
		t.Fatalf("dispatch id or encryption mismatch: %+v %v", meta, err)
	}
	var beans []map[string]json.RawMessage
	if err = json.Unmarshal(c.verifyServerFrame(frame, sid), &beans); err != nil || len(beans) != 1 {
		t.Fatalf("bad dispatch shape: %v", err)
	}
	var stamp wire.OrdinarySendAuthority
	if err = json.Unmarshal(beans[0][wire.OrdinarySendAuthorityField], &stamp); err != nil {
		t.Fatal(err)
	}
	want, err := wire.OrdinarySendPayloadDigest([]byte(payload))
	if err != nil || stamp.PayloadDigest != want || stamp.DeviceID != m.deviceID || stamp.Version != 1 || stamp.TokenVersion != 1 ||
		stamp.ExpiresAt-stamp.CreatedAt != wire.OrdinarySendAuthorityTTLMillis || len(stamp.OwnerDigest) != 64 {
		t.Fatalf("bad stamp: %+v", stamp)
	}
	waitFor(t, 3*time.Second, func() (bool, string) {
		return reliableCount(t, a, `SELECT count(*) FROM commands WHERE command_id=? AND state='dispatched'`, result.CommandID) == "1", ""
	})
	if queued := reliableCount(t, a, `SELECT count(*) FROM commands WHERE state='queued' AND command_type=203`); queued != "65" {
		t.Fatal("historical commands changed")
	}
	control := `[{"type":203,"errorCode":1,"errorReason":"NOT_ATTEMPTED: reviewed send provision unavailable","timeCost":1}]`
	c.send(c.buildFrame(wire.SocketRawConfirm, json.RawMessage(control), result.CommandID, nil))
	waitFor(t, 3*time.Second, func() (bool, string) {
		return reliableCount(t, a, `SELECT count(*) FROM commands WHERE command_id=? AND state='failed'`, result.CommandID) == "1", ""
	})
}

func TestOrdinarySendAuthoritySnapshotRefusals(t *testing.T) {
	for _, scenario := range []string{"expired", "paused", "cancelled", "payload-change", "wrong-token-version", "re-pair", "future-schema", "temp-shadow"} {
		t.Run(scenario, func(t *testing.T) {
			a, m, req, now := ordinarySendFixture(t)
			ctx := context.Background()
			result, err := a.pipeline.Submit(ctx, req)
			if err != nil {
				t.Fatal(err)
			}
			owner, ok, err := a.db.CurrentPairingOwnerTx(ctx, nil, m.deviceID)
			if err != nil || !ok {
				t.Fatalf("owner unavailable: %v", err)
			}
			stamp, ok, err := a.db.OrdinarySendAuthority(ctx, result.CommandID, owner, 1, now.Add(time.Second))
			if err != nil || !ok {
				t.Fatalf("authority unavailable: %v", err)
			}
			now = now.Add(time.Second)
			token := int64(1)
			var mutate string
			switch scenario {
			case "expired":
				now = time.UnixMilli(stamp.ExpiresAt)
			case "paused":
				mutate = "UPDATE devices SET status='paused'"
			case "cancelled":
				mutate = "UPDATE commands SET state='cancelled'"
			case "payload-change":
				mutate = "UPDATE commands SET payload='{\"type\":203,\"receivedContent\":\"synthetic-changed\"}'"
			case "wrong-token-version":
				token = 2
			case "re-pair":
				repairPairingTestDevice(t, a, m, true)
			case "future-schema":
				mutate = "CREATE TABLE ORDINARY_SEND_AUTHORITY_future(dummy TEXT)"
			case "temp-shadow":
				mutate = "CREATE TEMP TABLE ORDINARY_SEND_AUTHORITY_V1(dummy TEXT)"
			}
			if mutate != "" {
				if _, err = a.db.Exec(ctx, mutate); err != nil {
					t.Fatal(err)
				}
			}
			_, ok, err = a.db.OrdinarySendAuthority(ctx, result.CommandID, owner, token, now)
			if ok {
				t.Fatal("stale or unavailable authority was minted")
			}
			schema := scenario == "future-schema" || scenario == "temp-shadow"
			if (err != nil) != schema {
				t.Fatalf("schema failure mismatch: %v", err)
			}
			if retained := reliableCount(t, a, "SELECT count(*) FROM main.ordinary_send_authority_v1"); retained != "1" {
				t.Fatal("authority witness was changed")
			}
		})
	}
}

func TestOrdinarySendAuthorityAdmissionRollbackCapacityAndIDReuse(t *testing.T) {
	for _, scenario := range []string{"rollback", "capacity", "reuse"} {
		t.Run(scenario, func(t *testing.T) {
			a, _, req, _ := ordinarySendFixture(t)
			ctx := context.Background()
			result, err := a.pipeline.Submit(ctx, req)
			if err != nil {
				t.Fatal(err)
			}
			if scenario == "reuse" {
				// All rows here belong to this in-memory synthetic fixture only.
				_, err := a.db.Exec(ctx, "DELETE FROM command_robot_owner_candidate WHERE command_id=?", result.CommandID)
				if err != nil {
					t.Fatal(err)
				}
				_, err = a.db.Exec(ctx, "DELETE FROM commands WHERE command_id=?", result.CommandID)
				if err != nil {
					t.Fatal(err)
				}
				tx, err := a.db.Tx(ctx)
				if err != nil {
					t.Fatal(err)
				}
				defer tx.Rollback()
				cmd := sqlite.Command{Target: req.Target, CommandID: result.CommandID, CommandType: 203, State: "created", Payload: req.Payload, CreatedAt: time.Now()}
				if err = a.db.InsertCommandWithRobotOwnerCandidate(ctx, tx, cmd, req.OwnerScope); err != nil {
					t.Fatal(err)
				}
				if err = a.db.InsertOrdinarySendAuthority(ctx, tx, cmd, scheduler.QueuedTTLDefault); err == nil {
					t.Fatal("reused command ID gained new authority")
				}
				if err = tx.Rollback(); err != nil {
					t.Fatal(err)
				}
				if reliableCount(t, a, "SELECT count(*) FROM ordinary_send_authority_v1") != "1" ||
					reliableCount(t, a, "SELECT count(*) FROM commands") != "0" {
					t.Fatal("reuse altered prior witness")
				}
				return
			}
			var ddl string
			want := "1"
			if scenario == "rollback" {
				ddl = "CREATE TRIGGER synthetic_abort_send_enqueue BEFORE UPDATE ON commands BEGIN SELECT RAISE(ABORT,'synthetic enqueue failure'); END"
			} else {
				ddl = "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<65535) " +
					"INSERT INTO ordinary_send_authority_v1 SELECT 'synthetic-'||i,'realm','incarnation','robot', " +
					"printf('%064d',i),printf('%064d',i),1,86400001 FROM n"
				want = "65536"
			}
			if _, err = a.db.Exec(ctx, ddl); err != nil {
				t.Fatal(err)
			}
			if _, err = a.pipeline.Submit(ctx, req); err == nil {
				t.Fatal("authority failure was silently admitted")
			}
			if reliableCount(t, a, "SELECT count(*) FROM ordinary_send_authority_v1") != want ||
				reliableCount(t, a, "SELECT count(*) FROM commands") != "1" {
				t.Fatal("failure left partial admission or lost witnesses")
			}
		})
	}
}

func TestOrdinarySendAuthorityMissingProvenanceRollsBack(t *testing.T) {
	a, m, req, now := ordinarySendFixture(t)
	ctx := context.Background()
	// In-memory fixture simulates a legacy device with a registered robot and
	// valid API token but without the fresh-pair durable provenance row.
	if _, err := a.db.Exec(ctx, "DELETE FROM pairing_owner_devices_v1 WHERE device_id=?", m.deviceID); err != nil {
		t.Fatal(err)
	}
	if _, found, err := a.db.CurrentPairingOwnerTx(ctx, nil, m.deviceID); err != nil || found {
		t.Fatalf("fixture retained pairing provenance or failed lookup: found=%t err=%v", found, err)
	}
	const rawToken = "synthetic-legacy-authority-openapi"
	const robot = "synthetic-send-owner"
	if err := a.db.InsertAPIToken(ctx, sha256Hex(rawToken), robot, "default", now); err != nil {
		t.Fatal(err)
	}
	request, err := http.NewRequest(http.MethodPost, a.httpSrv.URL+"/openapi/v1/robots/"+robot+"/commands", strings.NewReader(req.Payload))
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Authorization", "Bearer "+rawToken)
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Idempotency-Key", "synthetic-missing-owner")
	response, err := a.httpSrv.Client().Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	raw, err := io.ReadAll(response.Body)
	if err != nil {
		t.Fatal(err)
	}
	if response.StatusCode != http.StatusForbidden || !strings.Contains(string(raw), "immutable command ownership unavailable") {
		t.Errorf("status=%d response=%s", response.StatusCode, raw)
	}
	if n := reliableCount(t, a, "SELECT count(*) FROM commands"); n != "0" {
		t.Errorf("unproven ordinary send command committed: %s", n)
	}
	if n := reliableCount(t, a, "SELECT count(*) FROM command_robot_owner_candidate"); n != "0" {
		t.Errorf("unproven ordinary send owner committed: %s", n)
	}
	if n := reliableCount(t, a, "SELECT count(*) FROM sqlite_master WHERE name='ordinary_send_authority_v1'"); n != "0" {
		t.Errorf("unproven ordinary send initialized authority storage: %s", n)
	}
}
