package config

import (
	"path/filepath"
	"testing"
)

func TestControlledAdminLifecycleDefaultOff(t *testing.T) {
	for _, args := range [][]string{nil, {"-listen=127.0.0.1:0"}, {"-controlled-query-retention-synthetic"}} {
		if ControlledAdminLifecycleRequested(args) {
			t.Fatal("unexpected enablement")
		}
	}
	for _, args := range [][]string{{"-controlled-admin-lifecycle"}, {"-controlled-admin-lifecycle=false"}, {"--", "--controlled-admin-lifecycle"}} {
		if !ControlledAdminLifecycleRequested(args) {
			t.Fatal("ambiguous option fell through")
		}
	}
}

func TestControlledAdminLifecycleStrictConfig(t *testing.T) {
	db := filepath.Join(t.TempDir(), "synthetic.db")
	base := []string{"-controlled-admin-lifecycle", "-listen=127.0.0.1:0", "-db=" + db}
	if _, err := LoadControlledAdminLifecycle(base, nil); err != nil {
		t.Fatal(err)
	}
	for _, extra := range []string{"-issue-admin-token", "-issue-approver-token", "-enable-v1-compat", "-controlled-query-retention-synthetic", "-callback-url=http://127.0.0.1", "-callback-secret=synthetic", "-admin-ui=admin", "-sweeper-interval=9", "-cron=true", "-tls-cert=x", "-controlled-admin-lifecycle=false", "--", "positional"} {
		args := append(append([]string{}, base...), extra)
		if _, err := LoadControlledAdminLifecycle(args, nil); err == nil {
			t.Errorf("accepted %s", extra)
		}
	}
	for _, env := range []string{"WT_CALLBACK_URL=http://127.0.0.1", "WT_ENABLE_V1_COMPAT=true", "WT_DB=other.db", "WT_CONTROLLED_ADMIN_REGISTRY=true"} {
		if _, err := LoadControlledAdminLifecycle(base, []string{env}); err == nil {
			t.Errorf("accepted environment %s", env)
		}
	}
	for _, listen := range []string{"0.0.0.0:0", ":0", "localhost:0", "192.0.2.1:8080", "127.0.0.1:http", "127.0.0.1:65536"} {
		if _, err := LoadControlledAdminLifecycle([]string{base[0], "-listen=" + listen, base[2]}, nil); err == nil {
			t.Errorf("accepted listen %s", listen)
		}
	}
	for _, args := range [][]string{{base[0], base[2]}, {base[0], base[1]}, {"-controlled-admin-lifecycle=false", base[1], base[2]}, {base[0], base[1], "-db=relative.db"}} {
		if _, err := LoadControlledAdminLifecycle(args, nil); err == nil {
			t.Errorf("accepted incomplete config")
		}
	}
}
