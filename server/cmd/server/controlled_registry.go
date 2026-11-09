package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"time"

	"cn.worktool.open/server/internal/admin"
	"cn.worktool.open/server/internal/config"
	"cn.worktool.open/server/internal/store/sqlite"
)

// This assembly never constructs legacy DB, gateway, scheduler, session recovery,
// Admin server, credentials or callbacks. Opening cannot migrate a 6001 database.
func runControlledAdminRegistry(ctx context.Context, cfg config.ControlledAdminConfig, stdout io.Writer, ready func(net.Addr)) error {
	db, err := sqlite.OpenControlledAdminRegistry(ctx, cfg.DBPath)
	if err != nil {
		return errors.New("controlled admin profile unavailable; no migration or bootstrap attempted")
	}
	defer db.Close()
	if err = db.CheckAdminConfigured(ctx); err != nil {
		return errors.New("controlled admin credentials are not configured; bootstrap is unavailable and listener was not started")
	}
	ln, err := net.Listen("tcp", cfg.Listen)
	if err != nil {
		return errors.New("controlled admin loopback listener unavailable")
	}
	defer ln.Close()
	srv := &http.Server{Handler: admin.NewControlledRegistryHandler(db), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 10 * time.Second, IdleTimeout: 30 * time.Second, MaxHeaderBytes: 16 << 10}
	stop := make(chan struct{})
	defer close(stop)
	go func() {
		select {
		case <-ctx.Done():
			shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			_ = srv.Shutdown(shutdown)
		case <-stop:
		}
	}()
	fmt.Fprintf(stdout, "controlled admin registry listening on %s; credential bootstrap and pairing unavailable\n", ln.Addr())
	if ready != nil {
		ready(ln.Addr())
	}
	if err = srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
		return errors.New("controlled admin listener stopped unexpectedly")
	}
	return nil
}
