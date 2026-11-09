package gateway_test

import (
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"testing"
	"time"
)

func TestHelloPersistsClientVersion(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	openV2Session(t, a, m, 0, 0, 0, 1)
	rows, err := a.db.QueryDump(context.Background(), `SELECT client_version FROM device_client_reports WHERE device_id=?`, m.deviceID)
	if err != nil || len(rows) != 1 || rows[0][0] != "test-0.1" {
		t.Fatalf("authenticated hello version missing: %v %v", rows, err)
	}
}

func TestPausedHelloPersistsClientVersion(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	if _, err := a.db.Exec(context.Background(), `UPDATE devices SET status='paused' WHERE device_id=?`, m.deviceID); err != nil {
		t.Fatal(err)
	}
	openV2Session(t, a, m, 0, 0, 0, 1)
	rows, err := a.db.QueryDump(context.Background(), `SELECT client_version FROM device_client_reports WHERE device_id=?`, m.deviceID)
	if err != nil || len(rows) != 1 || rows[0][0] != "test-0.1" {
		t.Fatalf("paused hello version missing: %v %v", rows, err)
	}
}

func TestClientVersionFailedHelloDoesNotReport(t *testing.T) {
	for _, brokenStore := range []bool{false, true} {
		t.Run(map[bool]string{false: "bad-hmac", true: "store-failure"}[brokenStore], func(t *testing.T) {
			a := newTestApp(t)
			m := a.pairDevice(t)
			url, pub, _, _ := a.createSession(t, m, nil)
			c := dialV2(t, url, m, pub, m.tokenHex, 1)
			if brokenStore {
				if _, err := a.db.Exec(context.Background(), `DROP TABLE device_client_reports`); err != nil {
					t.Fatal(err)
				}
			}
			ts := time.Now().UnixMilli()
			nonce, _ := wire.RandomHex(16)
			event := wire.NewUUID()
			mac, _ := wire.ComputeHMAC(m.tokenHex, "", event, 1, ts, nonce, wire.EmptyPayloadDigest)
			if !brokenStore {
				mac = "0000000000000000000000000000000000000000000000000000000000000000"
			}
			hello := map[string]any{"type": "hello", "deviceId": m.deviceID, "tokenVersion": 1, "lastEpoch": 0, "lastReceivedSeq": 0, "capabilities": map[string]any{"clientVersion": "test-version", "encryptTypeMax": 0, "commands": []int{502}}, "meta": wire.FrameMeta{Ver: 2, Ts: ts, Nonce: nonce, HMAC: mac, Seq: 1, EventID: event, TokenVersion: 1}}
			raw, _ := json.Marshal(hello)
			c.send(raw)
			if brokenStore {
				c.expectClose(1011)
			} else {
				c.expectClose(wire.CloseAuthFailure)
				rows, err := a.db.QueryDump(context.Background(), `SELECT count(*) FROM device_client_reports`)
				if err != nil || rows[0][0] != "0" {
					t.Fatalf("rejected hello persisted %v %v", rows, err)
				}
			}
		})
	}
}
