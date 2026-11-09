package gateway_test

import (
	"context"
	"crypto/ed25519"
	"encoding/json"
	"net/http"
	"strconv"
	"testing"
	"time"

	"cn.worktool.open/server/internal/wire"
)

func TestExplicitRenewalWithActiveCredential(t *testing.T) {
	for _, valid := range []bool{true, false} {
		t.Run(strconv.FormatBool(valid), func(t *testing.T) {
			a := newTestApp(t)
			m := a.pairDevice(t)
			version := func() int64 {
				d, ok, err := a.db.GetDevice(context.Background(), m.deviceID)
				if err != nil || !ok {
					t.Fatal("missing device")
				}
				return d.TokenVersion
			}
			ts := time.Now().UTC().UnixMilli()
			nonce, _ := wire.RandomHex(16)
			sig := ed25519.Sign(m.edPriv, []byte(m.deviceID+"|"+strconv.FormatInt(ts, 10)+"|"+nonce))
			if !valid {
				sig[0] ^= 1
			}
			body := map[string]any{"deviceId": m.deviceID, "renegotiate": map[string]any{"ts": ts, "nonce": nonce, "signature": toHex(sig)}}
			got := a.post(t, "/api/v2/device-sessions", body)
			if !valid {
				if got.code != http.StatusUnauthorized {
					t.Fatalf("invalid proof status=%d", got.code)
				}
				if version() != 1 {
					t.Fatal("invalid proof rotated credential")
				}
				return
			}
			if got.code != http.StatusCreated {
				t.Fatalf("renew status=%d", got.code)
			}
			var r struct {
				CredentialRotated bool   `json:"credentialRotated"`
				TokenVersion      int64  `json:"tokenVersion"`
				DeviceToken       string `json:"deviceToken"`
			}
			if err := json.Unmarshal(got.body, &r); err != nil {
				t.Fatal(err)
			}
			if !r.CredentialRotated || r.TokenVersion != 2 || r.DeviceToken == "" || r.DeviceToken == m.tokenHex {
				t.Fatal("active credential renewal missing")
			}
			m.tokenHex = r.DeviceToken
			// A real signed hello proves the active cache now accepts the renewed token.
			client, _ := openV2Session(t, a, m, 0, 0, 0, 2)
			defer client.conn.Close()
			dev, ok, err := a.db.GetDevice(context.Background(), m.deviceID)
			if err != nil || !ok || dev.TokenVersion != 2 {
				t.Fatal("durable version not rotated")
			}
			replay := a.post(t, "/api/v2/device-sessions", body)
			if replay.code != http.StatusUnauthorized || version() != 2 {
				t.Fatal("proof replay accepted")
			}
		})
	}
}
