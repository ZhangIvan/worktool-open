//go:build reliable_loopback_test

package gateway

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strconv"

	"cn.worktool.open/server/internal/wire"
)

// RedeliverSyntheticReliableCommand is a test injection, not a production retry
// policy. It reads only an existing immutable dispatch reservation, preserves its
// payload/epoch/time, and uses the real session signer/encrypter/socket sender.
// It never submits a command or changes terminal state.
func (h *Hub) RedeliverSyntheticReliableCommand(ctx context.Context, device, id string) error {
	if h.reliable == nil {
		return errors.New("synthetic reliable fixture required")
	}
	h.mu.Lock()
	s := h.v2ByDev[device]
	h.mu.Unlock()
	if s == nil || !s.Reliable {
		return errors.New("active reliable session required")
	}
	rows, err := h.DB.QueryDump(ctx, "SELECT namespace,target,payload,epoch,created_at FROM reliable_dispatch_v1 WHERE command_id=?", id)
	if err != nil {
		return err
	}
	if len(rows) != 1 {
		return errors.New("existing immutable dispatch reservation required")
	}
	r := rows[0]
	if r[0] != fmt.Sprintf("%q|%q|%d", h.reliable.scope, s.ReliableIncarnation, s.TokenVersion) || r[1] != device {
		return errors.New("dispatch namespace mismatch")
	}
	epoch, err := strconv.ParseInt(r[3], 10, 64)
	if err != nil {
		return err
	}
	var obj map[string]json.RawMessage
	if err = json.Unmarshal(withEpoch(r[2], epoch), &obj); err != nil {
		return err
	}
	if obj == nil {
		return errors.New("gateway: reliable loopback bridge: frame payload is not a JSON object")
	}
	obj["ts"] = json.RawMessage(r[4])
	obj["originalCreatedAt"] = obj["ts"]
	raw, err := json.Marshal(obj)
	if err != nil {
		return err
	}
	canonical, err := wire.ReliableCanonical([]byte("[" + string(raw) + "]"))
	if err != nil {
		return err
	}
	_, err = s.sendSignedFrame(h, wire.SocketMessageList, canonical, id)
	return err
}
