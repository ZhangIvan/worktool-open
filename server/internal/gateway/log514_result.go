package gateway

import (
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
)

func (h *Hub) handleLog514Frame(ctx context.Context, s *v2Session, env *wire.Envelope, meta *wire.FrameMeta, list json.RawMessage, digest string) bool {
	items, e := (&wire.Envelope{List: list}).ListItems()
	if e != nil {
		return false
	}
	found := false
	for _, i := range items {
		if wire.ListItemType(i) == 514 || wire.ListItemType(i) == 508 {
			found = true
		}
	}
	if !found {
		return false
	}
	if env.SocketType != wire.SocketRawConfirm || len(items) != 1 || h.Pipeline == nil {
		h.Log.Printf("gateway: rejected extended query receipt shape")
		return true
	}
	if wire.ListItemType(items[0]) == 508 {
		e = h.Pipeline.HandleMulti508Result(ctx, s.DeviceID, meta.CommandID, meta.EventID, digest, items[0])
	} else {
		e = h.Pipeline.HandleLog514Result(ctx, s.DeviceID, meta.CommandID, meta.EventID, digest, items[0])
	}
	if e != nil {
		h.Log.Printf("gateway: controlled extended query receipt not admitted")
	} else {
		h.Log.Printf("gateway: controlled extended query receipt committed (not callback delivery)")
	}
	return true
}
