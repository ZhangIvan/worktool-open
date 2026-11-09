package gateway_test

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"github.com/gorilla/websocket"
	"testing"
	"time"
)

// Real synthetic pair/re-pair and authenticated reliable WebSocket terminal.
func TestIndependentNewPairMustNotAckOldQueryTerminal(t *testing.T) {
	for _, duplicate := range []bool{false, true} {
		name := "first-admission"
		if duplicate {
			name = "existing-inbox"
		}
		t.Run(name, func(t *testing.T) {
			a, old := pairingRetentionFixture(t)
			if err := a.hub.EnableSyntheticReliableIngest(context.Background(), "synthetic-gateway", map[string]string{old.deviceID: "synthetic-pairing-v1"}, sqlite.DefaultReliableLimits(), a.apiSrv.HandleEventFrameItemsTx); err != nil {
				t.Fatal(err)
			}
			id := wire.NewUUID()
			insertPairingTestQuery(t, a, old.deviceID, id, "execution_unknown")
			e := reliableEvent(t, old, id, "result", `[{"type":506,"errorCode":0}]`)
			if duplicate {
				c, sid := openReliableSession(t, a, old, 2, 0, 0, 1)
				sendReliable(t, c, sid, e, true)
			}
			before := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID)
			current := repairPairingTestDevice(t, a, old, false)
			c, sid := openReliableSession(t, a, current, 2, 0, 0, 1)
			sendReliable(t, c, sid, e, false)
			_ = c.conn.SetReadDeadline(time.Now().Add(5 * time.Second))
			_, data, err := c.conn.ReadMessage()
			if err == nil {
				env, decodeErr := wire.DecodeEnvelope(data)
				if decodeErr != nil {
					t.Fatal(decodeErr)
				}
				actual := c.verifyServerFrame(env, sid)
				want, e2 := e.Receipt()
				canon, e3 := wire.ReliableCanonical(actual)
				t.Logf("received socket=%d encrypted=%d exact_durable_receipt=%v receipt_errors=%v/%v", env.SocketType, env.EncryptType, string(canon) == want, e2, e3)
				t.Errorf("CROSS_PAIR_TERMINAL_ACK: new pair received response instead of owner rejection")
			} else if ce, ok := err.(*websocket.CloseError); !ok || ce.Code != wire.CloseFrameInvalid {
				t.Errorf("unexpected rejection: %v", err)
			}
			after := reliableCount(t, a, `SELECT count(*) FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID)
			state := reliableCount(t, a, `SELECT state FROM commands WHERE command_id=?`, id)
			t.Logf("persistent rows before=%s after=%s command_state=%s", before, after, state)
			if after != before {
				t.Errorf("CROSS_PAIR_TERMINAL_PERSIST: unauthorized event inserted")
			}
			if state != "execution_unknown" {
				t.Errorf("unexpected command mutation: %s", state)
			}
		})
	}
}
