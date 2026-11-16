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
}
