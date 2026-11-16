package gateway

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"errors"
)

var errOrdinarySendAuthorityUnavailable = errors.New("ordinary send authority unavailable")

func (h *Hub) attachOrdinarySendAuthority(ctx context.Context, s *v2Session, owner sqlite.PairingOwner, list json.RawMessage, id string) (json.RawMessage, error) {
	var items []json.RawMessage
	if err := json.Unmarshal(list, &items); err != nil || len(items) != 1 || wire.ListItemType(items[0]) != 203 {
		return list, nil
	}
	if !s.OrdinarySendAuthority || s.EncryptMax != 2 {
		return nil, errOrdinarySendAuthorityUnavailable
	}
	stamp, found, err := h.DB.OrdinarySendAuthority(ctx, id, owner, s.TokenVersion, h.Pipeline.Now().UTC())
	if err != nil {
		return nil, err
	}
	if !found {
		return nil, errOrdinarySendAuthorityUnavailable
	}
	digest, err := wire.OrdinarySendPayloadDigest(items[0])
	if err != nil || digest != stamp.PayloadDigest {
		return nil, errOrdinarySendAuthorityUnavailable
	}
	var item map[string]json.RawMessage
	if err := json.Unmarshal(items[0], &item); err != nil {
		return nil, errOrdinarySendAuthorityUnavailable
	}
	raw, err := json.Marshal(stamp)
	if err != nil {
		return nil, err
	}
	item[wire.OrdinarySendAuthorityField] = raw
	return json.Marshal([]map[string]json.RawMessage{item})
}
