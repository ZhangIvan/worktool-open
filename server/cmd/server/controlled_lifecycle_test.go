package main

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"cn.worktool.open/server/internal/config"
)

func TestControlledLifecycleDispatchNoSocket(t *testing.T) {
	db := filepath.Join(t.TempDir(), "not-created.db")
	args := []string{"-controlled-admin-lifecycle", "-listen=127.0.0.1:0", "-db=" + db}
	calls := 0
	sentinel := errors.New("fake runner only")
	runner := func(_ context.Context, c config.ControlledAdminLifecycleConfig) error {
		calls++
		if c.DBPath != db || c.Listen != "127.0.0.1:0" {
			t.Fatal("config changed")
		}
		return sentinel
	}
	if handled, err := dispatchControlledLifecycle(context.Background(), args, nil, runner); !handled || !errors.Is(err, sentinel) || calls != 1 {
		t.Fatal("explicit dispatch failed")
	}
	for _, extra := range []string{"-controlled-admin-registry", "-issue-admin-token", "-controlled-admin-lifecycle=false", "--"} {
		bad := append(append([]string{}, args...), extra)
		if handled, err := dispatchControlledLifecycle(context.Background(), bad, nil, runner); !handled || err == nil {
			t.Fatal("invalid flags reached runner")
		}
	}
	if _, err := dispatchControlledLifecycle(context.Background(), args, []string{"WT_DB=other"}, runner); err == nil {
		t.Fatal("environment accepted")
	}
	if handled, err := dispatchControlledLifecycle(context.Background(), []string{"-controlled-admin-registry"}, nil, runner); handled || err != nil {
		t.Fatal("6002 adopted")
	}
	if calls != 1 {
		t.Fatal("invalid dispatch invoked runner")
	}
	if _, err := os.Stat(db); !os.IsNotExist(err) {
		t.Fatal("dispatch touched database")
	}
}

func TestControlledLifecycleEntryOrderStatic(t *testing.T) {
	data, err := os.ReadFile("main.go")
	if err != nil {
		t.Fatal(err)
	}
	source := string(data)
	start := strings.Index(source, "func run(")
	if start < 0 {
		t.Fatal("run missing")
	}
	source = source[start:]
	dispatch := strings.Index(source, "dispatchControlledLifecycle(")
	for _, needle := range []string{"config.ControlledAdminRequested(argv)", "config.Load(argv, environ)", "sqlite.Open(cfg.DBPath)"} {
		if at := strings.Index(source, needle); dispatch < 0 || at < dispatch {
			t.Fatalf("dispatch not before %s", needle)
		}
	}
	// Static assembly evidence only, not listener/main/real entry acceptance.
}
