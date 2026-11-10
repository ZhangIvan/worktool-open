package gateway_test

import (
	"cn.worktool.open/server/internal/wire"
	"context"
	"crypto/ed25519"
	"encoding/json"
	"sync"
	"testing"
	"time"
)

func TestSessionEventHookDelayedOnlineSerializedAndOtherDeviceIndependent(t *testing.T) {
	a := newTestApp(t)
	m := a.pairDevice(t)
	rec := &sessionEventRecorder{}
	entered := make(chan struct{})
	release := make(chan struct{})
	var once sync.Once
	defer once.Do(func() { close(release) })
	first := true
	a.hub.SessionEventHook = func(ctx context.Context, id string, online bool) {
		if id == m.deviceID && online && first {
			first = false
			close(entered)
			<-release
		}
		if id == m.deviceID {
			rec.hook(ctx, id, online)
		}
	}
	ca, _ := openV2SessionEvt(t, a, m, wire.NewUUID())
	defer ca.conn.Close()
	<-entered
	go func() {
		for {
			if _, _, e := ca.conn.ReadMessage(); e != nil {
				return
			}
		}
	}()
	cb, _ := openV2SessionEvt(t, a, m, wire.NewUUID())
	defer cb.conn.Close()
	// Pair an independent device through the real API using fresh pairing authority.
	other := *m
	other.deviceID = "device-independent"
	pub, priv, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	other.edPriv = priv
	other.edPubHex = toHex(pub)
	other.xPrivHex, other.xPubHex, err = wire.GenerateX25519()
	if err != nil {
		t.Fatal(err)
	}
	code, e := a.apiSrv.CreatePairingCode()
	if e != nil {
		t.Fatal(e)
	}
	r := a.post(t, "/api/v2/pair", map[string]string{"pairingCode": code, "deviceId": other.deviceID, "deviceName": "independent", "ed25519PublicKey": other.edPubHex, "x25519EphemeralPublicKey": other.xPubHex})
	if r.code != 201 {
		t.Fatalf("pair other %d", r.code)
	}
	var pr struct {
		DeviceToken string `json:"deviceToken"`
	}
	if e := json.Unmarshal(r.body, &pr); e != nil {
		t.Fatal(e)
	}
	other.tokenHex = pr.DeviceToken
	cc, _ := openV2SessionEvt(t, a, &other, wire.NewUUID())
	defer cc.conn.Close()
	waitFor(t, time.Second, func() (bool, string) { return a.hub.HasActiveSession(other.deviceID), "other device blocked" })
	if len(rec.snapshot()) != 0 {
		t.Fatal("successor hook passed old pending online")
	}
	once.Do(func() { close(release) })
	waitFor(t, 3*time.Second, func() (bool, string) { on, _ := countOnline(rec.snapshot()); return on == 2, "" })
	cb.conn.Close()
	waitFor(t, 3*time.Second, func() (bool, string) { _, off := countOnline(rec.snapshot()); return off == 1, "" })
	time.Sleep(50 * time.Millisecond)
	if seq := rec.snapshot(); len(seq) != 3 || !seq[0] || !seq[1] || seq[2] {
		t.Fatalf("out of order/duplicate %v", seq)
	}
}
