package wire

import (
	"bytes"
	"encoding/json"
	"errors"
)

const ReliableProtocol = "wt.reliable-ingest.v1"
const ReliableMaxEventBytes = 256 << 10

type ReliableBinding struct {
	Protocol           string `json:"protocol"`
	Scope              string `json:"scope"`
	PairingIncarnation string `json:"pairingIncarnation"`
	DeviceID           string `json:"deviceId"`
	TokenVersion       int64  `json:"tokenVersion"`
	LogicalEventID     string `json:"logicalEventId"`
	CommandID          string `json:"commandId"`
	Purpose            string `json:"purpose"`
	SocketType         int    `json:"socketType"`
	APISend            int    `json:"apiSend"`
	EncryptType        int    `json:"encryptType"`
	CreatedAt          int64  `json:"createdAt"`
	PayloadDigest      string `json:"payloadDigest"`
}
type ReliableEvent struct {
	Kind string `json:"kind"`
	ReliableBinding
	Payload json.RawMessage `json:"payload"`
}
type ReliableAck struct {
	Kind string `json:"kind"`
	ReliableBinding
	Disposition string `json:"disposition"`
}
type ReliableReady struct {
	Kind               string `json:"kind"`
	Protocol           string `json:"protocol"`
	Scope              string `json:"scope"`
	PairingIncarnation string `json:"pairingIncarnation"`
	DeviceID           string `json:"deviceId"`
	TokenVersion       int64  `json:"tokenVersion"`
	HelloEventID       string `json:"helloEventId"`
}

func DecodeReliableEvent(list []byte) (*ReliableEvent, error) {
	if _, err := ReliableCanonical(list); err != nil {
		return nil, err
	}
	var items []json.RawMessage
	if err := json.Unmarshal(list, &items); err != nil || len(items) != 1 {
		return nil, errors.New("reliable requires exactly one wrapper")
	}
	canonicalObject, err := ReliableCanonical(items[0])
	if err != nil {
		return nil, err
	}
	if len(canonicalObject) > ReliableMaxEventBytes {
		return nil, errors.New("reliable logical object exceeds 256 KiB")
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(items[0], &fields); err != nil {
		return nil, err
	}
	for _, key := range []string{"kind", "protocol", "scope", "pairingIncarnation", "deviceId", "tokenVersion", "logicalEventId", "commandId", "purpose", "socketType", "apiSend", "encryptType", "createdAt", "payloadDigest", "payload"} {
		if value, ok := fields[key]; !ok || bytes.Equal(bytes.TrimSpace(value), []byte("null")) {
			return nil, errors.New("missing reliable field: " + key)
		}
	}
	var e ReliableEvent
	d := json.NewDecoder(bytes.NewReader(items[0]))
	d.DisallowUnknownFields()
	if err := d.Decode(&e); err != nil {
		return nil, err
	}
	if e.Kind != "reliable_event" || e.Protocol != ReliableProtocol || e.Scope == "" || e.PairingIncarnation == "" || !deviceIDPattern.MatchString(e.DeviceID) || !uuidPattern.MatchString(e.LogicalEventID) || e.TokenVersion < 1 || e.CreatedAt <= 0 || len(e.Scope) > 128 || len(e.PairingIncarnation) > 128 {
		return nil, errors.New("invalid reliable binding")
	}
	if e.EncryptType != 2 {
		return nil, errors.New("candidate reliable business requires encryption type 2")
	}
	if e.APISend != 0 && e.APISend != 1 {
		return nil, errors.New("invalid reliable apiSend")
	}
	if (e.Purpose == "result" && (e.SocketType != SocketRawConfirm || e.CommandID == "")) || (e.Purpose == "report" && e.SocketType != SocketMessageList) || (e.Purpose != "report" && e.Purpose != "result") {
		return nil, errors.New("invalid reliable purpose")
	}
	var payload []json.RawMessage
	if err := json.Unmarshal(e.Payload, &payload); err != nil || len(payload) == 0 || len(payload) > 64 {
		return nil, errors.New("invalid reliable payload array")
	}
	for _, item := range payload {
		var obj map[string]json.RawMessage
		if err := json.Unmarshal(item, &obj); err != nil || obj == nil {
			return nil, errors.New("reliable payload item must be object")
		}
	}
	canonical, err := ReliableCanonical(e.Payload)
	if err != nil {
		return nil, err
	}
	digest, err := PayloadDigest(0, canonical, "")
	if err != nil || digest != e.PayloadDigest {
		return nil, errors.New("reliable logical digest mismatch")
	}
	e.Payload = canonical
	return &e, nil
}
func (e *ReliableEvent) Identity() (string, error) {
	b, err := json.Marshal(e.ReliableBinding)
	if err != nil {
		return "", err
	}
	b, err = ReliableCanonical(b)
	return string(b), err
}
func (e *ReliableEvent) Receipt() (string, error) {
	b, err := json.Marshal([]ReliableAck{{Kind: "reliable_ack", ReliableBinding: e.ReliableBinding, Disposition: "DURABLE_INGESTED"}})
	if err != nil {
		return "", err
	}
	b, err = ReliableCanonical(b)
	return string(b), err
}

// CanonicalObject measures the negotiated logical byte budget without the
// transport array, ciphertext, or receiver-side duplicated receipt metadata.
func (e *ReliableEvent) CanonicalObject() ([]byte, error) {
	raw, err := json.Marshal(e)
	if err != nil {
		return nil, err
	}
	return ReliableCanonical(raw)
}
