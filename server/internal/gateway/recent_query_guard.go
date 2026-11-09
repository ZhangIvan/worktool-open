package gateway

import (
	"context"
	"encoding/json"
	"errors"

	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// Run after authentication/decryption, before any body callback, execution
// mutation or legacy whole-list receipt copy. Rejection emits no success ACK.
func (h *Hub) validateRecentQueryFrame(ctx context.Context, target, commandID string, items []json.RawMessage) error {
	recent := false
	for _, item := range items {
		if wire.ListItemType(item) == 505 {
			recent = true
		}
	}
	var cmd sqlite.Command
	var found bool
	if commandID != "" {
		var err error
		cmd, found, err = h.DB.GetCommand(ctx, commandID)
		if err != nil {
			return err
		}
		if found && cmd.CommandType == 505 {
			recent = true
		}
	}
	if !recent {
		return nil
	}
	if commandID == "" || len(items) != 1 || wire.ListItemType(items[0]) != 505 {
		return errors.New("recent query requires a single bound body or receipt")
	}
	if err := sqlite.ValidateQuerySource(target, commandID, items[0], cmd, found); err != nil {
		return err
	}
	if h.queryRetention != nil {
		if err := h.queryRetention.ValidateDispatchOwner(ctx, commandID, target); err != nil {
			return err
		}
	}
	if wire.IsExecResult(items[0]) {
		return sqlite.ValidateRecentQueryReceipt(items[0], commandID)
	}
	if h.queryRetention == nil {
		return errors.New("recent query retention is not enabled")
	}
	return sqlite.ValidateRetentionBody(items[0])
}
