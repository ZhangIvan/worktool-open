package wire

import (
	"encoding/json"
	"os"
	"testing"
)

func TestOrdinarySendAuthorityGolden(t *testing.T) {
	raw, err := os.ReadFile("../../../protocol/fixtures/ordinary-send-authority-v1.json")
	if err != nil {
		t.Fatal(err)
	}
	var v struct {
		Item          json.RawMessage
		PayloadDigest string
		Stamp         struct {
			Version       int    `json:"version"`
			DeviceID      string `json:"deviceId"`
			TokenVersion  int64  `json:"tokenVersion"`
			OwnerDigest   string `json:"ownerDigest"`
			CreatedAt     int64  `json:"createdAt"`
			ExpiresAt     int64  `json:"expiresAt"`
			PayloadDigest string `json:"payloadDigest"`
		} `json:"stamp"`
		OwnerScope []string `json:"ownerScope"`
	}
	if err = json.Unmarshal(raw, &v); err != nil {
		t.Fatal(err)
	}
	got, err := OrdinarySendPayloadDigest(v.Item)
	if err != nil || got != v.PayloadDigest {
		t.Fatalf("digest=%s err=%v", got, err)
	}
	for _, input := range []string{
		`{"type":203,"type":203}`, `{"type":203,"other":1.25}`, `{"type":203,"other":9007199254740992}`,
	} {
		if _, err := OrdinarySendPayloadDigest([]byte(input)); err == nil {
			t.Fatal("accepted ambiguous JSON")
		}
	}

	// WP-6 (2026-11-17): the full server-minted stamp is now a shared cross-end
	// vector. Field set is exact, TTL matches the contract constant, dispatch time
	// equals the persisted creation time, and the owner digest is recomputed from
	// the archived scope with the production minting function.
	if v.Stamp.Version != 1 {
		t.Fatalf("stamp.version = %d", v.Stamp.Version)
	}
	if len(v.OwnerScope) != 5 {
		t.Fatalf("ownerScope len = %d", len(v.OwnerScope))
	}
	if v.Stamp.ExpiresAt-v.Stamp.CreatedAt != OrdinarySendAuthorityTTLMillis {
		t.Fatalf("stamp TTL = %d", v.Stamp.ExpiresAt-v.Stamp.CreatedAt)
	}
	var item struct {
		Ts               int64 `json:"ts"`
		OriginalCreateAt int64 `json:"originalCreatedAt"`
		Epoch            int64 `json:"epoch"`
	}
	if err := json.Unmarshal(v.Item, &item); err != nil {
		t.Fatal(err)
	}
	if v.Stamp.CreatedAt != item.Ts || v.Stamp.CreatedAt != item.OriginalCreateAt || item.Epoch <= 0 {
		t.Fatalf("stamp time binding broken: createdAt=%d ts=%d originalCreatedAt=%d epoch=%d",
			v.Stamp.CreatedAt, item.Ts, item.OriginalCreateAt, item.Epoch)
	}
	owner, err := OrdinarySendOwnerDigest(v.OwnerScope[0], v.OwnerScope[1], v.OwnerScope[2], v.OwnerScope[3], v.OwnerScope[4])
	if err != nil || owner != v.Stamp.OwnerDigest {
		t.Fatalf("ownerDigest recomputed=%s archived=%s err=%v", owner, v.Stamp.OwnerDigest, err)
	}
	if v.Stamp.PayloadDigest != v.PayloadDigest {
		t.Fatalf("stamp.payloadDigest=%s item digest=%s", v.Stamp.PayloadDigest, v.PayloadDigest)
	}
}
