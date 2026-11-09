package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

func TestControlledAdminEntrypointPrecedesLegacy(t *testing.T) {
	source, err := os.ReadFile("main.go")
	if err != nil {
		t.Fatal(err)
	}
	text := string(source)
	start := strings.Index(text, "func run(")
	if start < 0 {
		t.Fatal("run missing")
	}
	text = text[start:]
	branch := strings.Index(text, "if config.ControlledAdminRequested(argv)")
	for _, needle := range []string{"config.Load(argv, environ)", "sqlite.Open(cfg.DBPath)", "ScrubClosedSessionKeys", "RecoverInflight", "gateway.New", "api.NewServer", "admin.New", "NewOutboxWorker"} {
		at := strings.Index(text, needle)
		if branch < 0 || at < branch {
			t.Fatalf("controlled dispatch does not precede %s", needle)
		}
	}
	db := filepath.Join(t.TempDir(), "must-not-create.db")
	err = run(context.Background(), []string{"-controlled-admin-registry", "-listen=127.0.0.1:0", "-db=" + db, "-issue-admin-token"}, nil, io.Discard, io.Discard, nil)
	if err == nil {
		t.Fatal("unsupported mode accepted")
	}
	if _, err = os.Stat(db); !os.IsNotExist(err) {
		t.Fatal("legacy opener touched database")
	}
}

func TestControlledAdminEntrypointFreshFailsBeforeListen(t *testing.T) {
	path := filepath.Join(t.TempDir(), "fresh.db")
	s, err := sqlite.CreateControlledAdminRegistry(context.Background(), path)
	if err != nil {
		t.Fatal(err)
	}
	s.Close()
	ready := false
	err = run(context.Background(), []string{"-controlled-admin-registry", "-listen=127.0.0.1:0", "-db=" + path}, nil, io.Discard, io.Discard, func(net.Addr) { ready = true })
	if err == nil || ready {
		t.Fatal("fresh credential-free profile became ready")
	}
}

// Real entrypoint + real loopback HTTP; selected separately from no-socket tests.
// Uses only a fresh private synthetic profile, never legacy assembly or credentials.
func TestControlledAdminEntrypointLoopback(t *testing.T) {
	path := filepath.Join(t.TempDir(), "synthetic-run.db")
	s, err := sqlite.CreateControlledAdminRegistry(context.Background(), path)
	if err != nil {
		t.Fatal(err)
	}
	s.Close()
	raw, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatal(err)
	}
	const bearer = "synthetic-entrypoint-admin-not-user-credential"
	var ddl string
	if err = raw.QueryRow(`SELECT sql FROM sqlite_master WHERE name='fence_api_tokens_insert'`).Scan(&ddl); err != nil {
		t.Fatal(err)
	}
	tx, err := raw.Begin()
	if err != nil {
		t.Fatal(err)
	}
	if _, err = tx.Exec(`DROP TRIGGER fence_api_tokens_insert`); err != nil {
		t.Fatal(err)
	}
	if _, err = tx.Exec(`INSERT INTO api_tokens(token_hash,robot_id,created_ms) VALUES(?,'admin',1)`, fmt.Sprintf("%x", sha256.Sum256([]byte(bearer)))); err != nil {
		t.Fatal(err)
	}
	if _, err = tx.Exec(ddl); err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(); err != nil {
		t.Fatal(err)
	}
	raw.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	ready := make(chan net.Addr, 1)
	done := make(chan error, 1)
	var output bytes.Buffer
	go func() {
		done <- run(ctx, []string{"-controlled-admin-registry", "-listen=127.0.0.1:0", "-db=" + path}, nil, &output, io.Discard, func(addr net.Addr) { ready <- addr })
	}()
	var addr net.Addr
	select {
	case addr = <-ready:
	case err = <-done:
		t.Fatalf("run failed: %v", err)
	case <-time.After(5 * time.Second):
		t.Fatal("readiness timeout")
	}
	t.Logf("synthetic controlled entrypoint listening at %s", addr.String())
	client := &http.Client{Timeout: 3 * time.Second, Transport: &http.Transport{Proxy: nil}}
	defer client.CloseIdleConnections()
	for _, tc := range []struct {
		method, path, body, auth string
		status                   int
	}{
		{"GET", "/healthz", "", "", 200},
		{"GET", "/api/v1/admin/devices", "", "Bearer " + bearer, 200},
		{"POST", "/api/v1/admin/robots", `{"robotId":"SYNTHETIC-A"}`, "Bearer " + bearer, 201},
		{"GET", "/api/v1/admin/robots", "", "", 401},
		{"POST", "/api/v2/pair", `{}`, "Bearer " + bearer, 404},
		{"GET", "/api/v1/admin/commands", "", "Bearer " + bearer, 404},
	} {
		req, e := http.NewRequest(tc.method, "http://"+addr.String()+tc.path, strings.NewReader(tc.body))
		if e != nil {
			t.Fatal(e)
		}
		if tc.auth != "" {
			req.Header.Set("Authorization", tc.auth)
		}
		resp, e := client.Do(req)
		if e != nil {
			t.Fatal(e)
		}
		body, e := io.ReadAll(resp.Body)
		resp.Body.Close()
		if e != nil {
			t.Fatal(e)
		}
		if resp.StatusCode != tc.status {
			t.Errorf("%s %s status=%d body=%s", tc.method, tc.path, resp.StatusCode, body)
		}
		if strings.Contains(string(body), bearer) {
			t.Error("credential reflected")
		}
	}
	cancel()
	select {
	case err = <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("shutdown timeout")
	}
	if strings.Contains(output.String(), bearer) {
		t.Fatal("credential logged")
	}
	if conn, e := net.DialTimeout("tcp", addr.String(), 250*time.Millisecond); e == nil {
		conn.Close()
		t.Fatal("listener remained open after run returned")
	}
	t.Log("entrypoint returned after cancellation; loopback listener closure verified")
}
