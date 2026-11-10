package gateway

import (
	"bytes"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"errors"
)

// Direct encrypted control exchange, never a command, inbox or replay record.
func (h *Hub) handleCaptureScopeFrame(ctx context.Context, s *v2Session, env *wire.Envelope, meta *wire.FrameMeta, raw []byte) (bool, bool) {
	var items []json.RawMessage
	if json.Unmarshal(raw, &items) != nil {
		return false, false
	}
	requested := bytes.Contains(raw, []byte(`"capture_scope_v1"`))
	for _, item := range items {
		var v struct {
			Request string `json:"request"`
		}
		_ = json.Unmarshal(item, &v)
		if v.Request == "capture_scope_v1" {
			requested = true
		}
	}
	if !requested {
		return false, false
	}
	reject := func() (bool, bool) {
		h.rejectV2(s, s.conn, &wire.FrameError{Code: wire.CloseFrameInvalid, Msg: "capture scope request rejected"})
		return true, true
	}
	if s.Reliable || env.EncryptType != 2 || s.EncryptMax != 2 || env.SocketType != wire.SocketMessageList || meta.CommandID != "" || len(items) != 1 {
		return reject()
	}
	nonce, e := sqlite.ParseCaptureScopeRequest(items[0])
	if e != nil {
		return reject()
	}
	h.mu.Lock()
	current := h.v2ByDev[s.DeviceID] == s
	h.mu.Unlock()
	if !current {
		return reject()
	}
	owner, trusted, e := h.currentSessionPairingOwner(ctx, s)
	if e != nil || !trusted {
		return reject()
	}
	ctx = sqlite.WithPairingOwner(ctx, owner)
	now := h.Now().UTC()
	status := "disabled"
	scopes := []sqlite.CaptureScope{}
	if h.queryRetention != nil {
		scopes, e = h.queryRetention.CaptureScopes(ctx, s.DeviceID, now)
		status = "ok"
		if e != nil {
			status = "unavailable"
			if errors.Is(e, sqlite.ErrCaptureDisabled) {
				status = "disabled"
			}
			scopes = []sqlite.CaptureScope{}
		}
	}
	expires := now.UnixMilli()
	if status == "ok" {
		expires += 10000
	}
	reply, _ := json.Marshal([]any{map[string]any{"type": 904, "request": "capture_scope_v1", "nonce": nonce, "status": status, "serverTime": now.UnixMilli(), "leaseExpiresAt": expires, "scopes": scopes}})
	h.mu.Lock()
	current = h.v2ByDev[s.DeviceID] == s
	h.mu.Unlock()
	if !current {
		return reject()
	}
	if _, e = s.sendSignedFrame(h, wire.SocketMessageList, reply, ""); e != nil {
		return reject()
	}
	return true, false
}
