package wire

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
)

const OrdinarySendAuthorityField = "sendAuthorityV1"
const OrdinarySendAuthorityTTLMillis int64 = 86400000

type OrdinarySendAuthority struct {
	Version       int    `json:"version"`
	DeviceID      string `json:"deviceId"`
	TokenVersion  int64  `json:"tokenVersion"`
	OwnerDigest   string `json:"ownerDigest"`
	CreatedAt     int64  `json:"createdAt"`
	ExpiresAt     int64  `json:"expiresAt"`
	PayloadDigest string `json:"payloadDigest"`
}

func OrdinarySendPayloadDigest(raw []byte) (string, error) {
	canonical, err := ReliableCanonical(raw)
	if err != nil {
		return "", err
	}
	var item map[string]json.RawMessage
	if err := json.Unmarshal(canonical, &item); err != nil || string(item["type"]) != "203" {
		return "", errors.New("ordinary send authority requires one type 203 object")
	}
	for _, key := range []string{OrdinarySendAuthorityField, "epoch", "ts", "originalCreatedAt"} {
		delete(item, key)
	}
	body, err := json.Marshal(item)
	if err != nil {
		return "", err
	}
	return ordinarySendDigest(body)
}

func OrdinarySendOwnerDigest(realm, device, incarnation, robot, tenant string) (string, error) {
	scope, err := json.Marshal([]string{realm, device, incarnation, robot, tenant})
	if err != nil {
		return "", err
	}
	return ordinarySendDigest(scope)
}

func ordinarySendDigest(raw []byte) (string, error) {
	b, err := ReliableCanonical(raw)
	if err != nil {
		return "", err
	}
	h := sha256.Sum256(b)
	return hex.EncodeToString(h[:]), nil
}
