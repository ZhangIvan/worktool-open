package wire

import (
	"encoding/hex"
	"encoding/json"
	"os"
	"testing"
)

func TestReliableSharedFixture(t *testing.T) {
	raw, err := os.ReadFile("testdata/reliable-v1.json")
	if err != nil {
		t.Fatal(err)
	}
	var f struct {
		CanonicalPayload string
		Event            json.RawMessage
		Ack              json.RawMessage
		Attempts         []struct {
			EventID       string `json:"eventId"`
			Seq, Ts       int64
			NonceHex, AAD string
		}
	}
	if err = json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	e, err := DecodeReliableEvent(append(append([]byte("["), f.Event...), ']'))
	if err != nil {
		t.Fatal(err)
	}
	if string(e.Payload) != f.CanonicalPayload {
		t.Fatal("payload mismatch")
	}
	receipt, err := e.Receipt()
	if err != nil {
		t.Fatal(err)
	}
	want, err := ReliableCanonical(append(append([]byte("["), f.Ack...), ']'))
	if err != nil || receipt != string(want) {
		t.Fatalf("ACK mismatch: %s %s %v", receipt, want, err)
	}
	for _, a := range f.Attempts {
		if hex.EncodeToString(GCMNonce(a.EventID)) != a.NonceHex || string(GCMAAD(a.Seq, a.EventID, a.Ts)) != a.AAD {
			t.Fatal("attempt fixture mismatch")
		}
	}
}
func TestReliableCanonicalRejectsAmbiguity(t *testing.T) {
	for _, raw := range []string{`{"a":1,"a":2}`, `["\ud800"]`, `["\ufffd"]`, `[1.0]`, `[1e0]`, `[9007199254740992]`, `[] []`} {
		if _, err := ReliableCanonical([]byte(raw)); err == nil {
			t.Fatalf("accepted %s", raw)
		}
	}
	if _, err := ReliableCanonical([]byte(`[{"emoji":"😀","中文":-9007199254740991}]`)); err != nil {
		t.Fatal(err)
	}
}

func TestReliableSharedCryptoVectors(t *testing.T) {
	raw, err := os.ReadFile("testdata/reliable-crypto-v1.json")
	if err != nil {
		t.Fatal(err)
	}
	var f struct {
		CanonicalPlaintext string
		Vectors            []struct {
			SyntheticKeyHex, EventID, CiphertextHex string
			Seq, Ts                                 int64
		}
	}
	if err = json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	if len(f.Vectors) != 4 {
		t.Fatal("four cross-session/attempt vectors required")
	}
	for _, v := range f.Vectors {
		key, err := hex.DecodeString(v.SyntheticKeyHex)
		if err != nil {
			t.Fatal(err)
		}
		nonce := GCMNonce(v.EventID)
		aad := GCMAAD(v.Seq, v.EventID, v.Ts)
		plain, err := OpenList(key, nonce, aad, v.CiphertextHex)
		if err != nil || string(plain) != f.CanonicalPlaintext {
			t.Fatal("decrypt", err)
		}
		if _, err = DecodeReliableEvent(plain); err != nil {
			t.Fatal(err)
		}
		encrypted, err := SealList(key, nonce, aad, plain)
		if err != nil || encrypted != v.CiphertextHex {
			t.Fatal("seal", err)
		}
		if _, err = OpenList(key, nonce, GCMAAD(v.Seq+1, v.EventID, v.Ts), encrypted); err == nil {
			t.Fatal("changed AAD accepted")
		}
		key[0] ^= 1
		if _, err = OpenList(key, nonce, aad, encrypted); err == nil {
			t.Fatal("changed key accepted")
		}
	}
}
