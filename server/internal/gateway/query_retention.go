package gateway

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"errors"
)

// EnableSyntheticQueryRetention preserves fixture compatibility; no identity is created here.
func (h *Hub) EnableSyntheticQueryRetention(q *sqlite.QueryRetention) error {
	return h.EnableQueryRetention(q)
}
func (h *Hub) EnableQueryRetention(q *sqlite.QueryRetention) error {
	if q == nil || h.queryRetention != nil {
		return errors.New("invalid query retention assembly")
	}
	if err := q.ValidateAssembly(h.DB); err != nil {
		return err
	}
	if h.reliable != nil {
		if err := h.reliable.inbox.EnableSyntheticQueryRetention(context.Background(), q); err != nil {
			return err
		}
	}
	h.queryRetention = q
	return nil
}
func (h *Hub) SweepSyntheticQueryRetention(ctx context.Context) error {
	if h.queryRetention == nil {
		return errors.New("query retention disabled")
	}
	if h.reliable != nil {
		return h.reliable.inbox.SweepSyntheticQueryRetention(ctx, h.Now().UTC())
	}
	return h.queryRetention.Sweep(ctx, h.Now().UTC())
}
