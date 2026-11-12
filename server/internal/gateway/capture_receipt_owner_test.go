package gateway_test

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestCaptureReceiptProbeDoesNotCrossOriginalPairingOwner(t *testing.T) {
	for _, change := range []string{"robot", "pairing"} {
		t.Run(change, func(t *testing.T) {
			env := newCaptureReceiptEnv(t)
			ctx := context.Background()
			c, sid := openPairingTestSession(t, env.a, env.m, 1)
			event := wire.NewUUID()
			body := w2CaptureReceiptBody(t)
			sendEncryptedCaptureReceiptFrame(t, c, sid, wire.SocketMessageList, json.RawMessage("["+string(body)+"]"), func(m *wire.FrameMeta) { m.EventID = event })
			ack := readCaptureMarker(t, c, sid)
			if found, receipt, e := env.q.CaptureReceiptProbe(ctx, env.m.deviceID, event, ack.PayloadDigest); e != nil || found || receipt != nil {
				t.Fatal("probe accepted missing authenticated owner", e)
			}
			old, ok, e := env.a.db.CurrentPairingOwnerTx(ctx, nil, env.m.deviceID)
			if e != nil || !ok {
				t.Fatal("missing original owner", e)
			}
			if found, _, e := env.q.CaptureReceiptProbe(sqlite.WithPairingOwner(ctx, old), env.m.deviceID, event, ack.PayloadDigest); e != nil || !found {
				t.Fatal("original owner cannot reconcile", e)
			}
			currentMaterial := env.m
			if change == "robot" {
				bindPairingTestRobot(t, env.a, env.m.deviceID, "synthetic-replacement")
			} else {
				currentMaterial = repairPairingTestDevice(t, env.a, env.m, false)
			}
			current, ok, e := env.a.db.CurrentPairingOwnerTx(ctx, nil, env.m.deviceID)
			if e != nil || !ok {
				t.Fatal("missing replacement owner", e)
			}
			c.conn.Close()
			replacement, replacementSID := openPairingTestSession(t, env.a, currentMaterial, 1)
			for _, clear := range []bool{false, true} {
				if clear {
					if e = env.q.Sweep(ctx, time.Now().UTC()); e != nil {
						t.Fatal(e)
					}
				}
				// Real authenticated replacement session: a following scope reply
				// is a positive processing barrier, not a timeout-as-proof.
				probe, _ := json.Marshal([]map[string]any{{"type": 904, "request": "capture_receipt_v1", "eventId": event, "payloadDigest": ack.PayloadDigest}})
				sendEncryptedCaptureReceiptFrame(t, replacement, replacementSID, wire.SocketMessageList, probe, nil)
				barrier, _ := json.Marshal([]map[string]any{{"type": 904, "request": "capture_scope_v1", "nonce": strings.Repeat("a1", 16)}})
				sendEncryptedCaptureReceiptFrame(t, replacement, replacementSID, wire.SocketMessageList, barrier, nil)
				reply := replacement.readFrame()
				plain := replacement.verifyServerFrame(reply, replacementSID)
				var items []map[string]json.RawMessage
				if json.Unmarshal(plain, &items) != nil || len(items) != 1 || string(items[0]["request"]) != `"capture_scope_v1"` {
					t.Fatal("replacement session received old admission before scope barrier")
				}
				for _, owner := range []sqlite.PairingOwner{old, current} {
					found, receipt, e := env.q.CaptureReceiptProbe(sqlite.WithPairingOwner(ctx, owner), env.m.deviceID, event, ack.PayloadDigest)
					if e != nil {
						t.Fatal(e)
					}
					if found || receipt != nil {
						t.Fatalf("receipt crossed original owner after %s clear=%v", change, clear)
					}
				}
			}
		})
	}
}
