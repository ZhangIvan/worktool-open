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

// dispatchControlledLifecycle is also the no-socket entry assembly test seam.
// The production caller supplies the strict6003 runner, never a legacy opener.
func dispatchControlledLifecycle(ctx context.Context, argv, environ []string, runProfile func(context.Context, config.ControlledAdminLifecycleConfig) error) (bool, error) {
	if !config.ControlledAdminLifecycleRequested(argv) {
		return false, nil
	}
	cfg, err := config.LoadControlledAdminLifecycle(argv, environ)
	if err != nil {
		return true, err
	}
	if runProfile == nil {
		return true, errors.New("controlled lifecycle unavailable")
	}
	return true, runProfile(ctx, cfg)
}

func runControlledAdminLifecycle(ctx context.Context, cfg config.ControlledAdminLifecycleConfig, stdout io.Writer, ready func(net.Addr)) error {
	db, err := sqlite.OpenControlledAdminLifecycle(ctx, cfg.DBPath)
	if err != nil {
		return errors.New("controlled lifecycle requires an existing strict6003 profile; no migration or bootstrap attempted")
	}
	defer db.Close()
	if err = db.CheckAdminConfigured(ctx); err != nil {
		return errors.New("controlled lifecycle credentials unavailable; listener not started")
	}
	ln, err := net.Listen("tcp", cfg.Listen)
	if err != nil {
		return errors.New("controlled lifecycle loopback listener unavailable")
	}
	defer ln.Close()
	srv := &http.Server{Handler: admin.NewControlledLifecycleHandler(db), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 10 * time.Second, IdleTimeout: 30 * time.Second, MaxHeaderBytes: 16 << 10}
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
	fmt.Fprintf(stdout, "controlled admin lifecycle listening on %s; strict6003; no bootstrap or pairing\n", ln.Addr())
	if ready != nil {
		ready(ln.Addr())
	}
	if err = srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
		return errors.New("controlled lifecycle listener stopped unexpectedly")
	}
	return nil
}
