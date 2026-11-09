package main

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"time"
)

// Ordinary lifecycle only sweeps retained state. It never creates synthetic
// identities or consumes an artificial reliable-ingest queue.
func runQueryRetentionSweep(ctx context.Context, q *sqlite.QueryRetention, interval time.Duration) error {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		if err := q.Sweep(ctx, time.Now().UTC()); err != nil {
			return err
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-ticker.C:
		}
	}
}
