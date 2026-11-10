package gateway

import (
	"context"
	"encoding/json"
	"errors"
)

var errEncryptionPolicy = errors.New("encryption policy unavailable or unmet")

func (h *Hub) enforceEncryption(ctx context.Context, max int, encrypted int, business bool) error {
	required, err := h.DB.EncryptionRequired(ctx)
	if err != nil {
		return errEncryptionPolicy
	}
	if required && (max < 2 || (business && encrypted != 2)) {
		return errEncryptionPolicy
	}
	return nil
}
func hasBusinessList(list json.RawMessage) bool {
	if len(list) == 0 {
		return false
	}
	var items []json.RawMessage
	return json.Unmarshal(list, &items) != nil || len(items) > 0
}
func (h *Hub) allowV1(ctx context.Context) bool {
	required, err := h.DB.EncryptionRequired(ctx)
	return err == nil && !required
}
