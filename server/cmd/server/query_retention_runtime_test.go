package main

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestRuntimeRetentionRealStartupAndAdmission(t *testing.T) {
	path := filepath.Join(t.TempDir(), "runtime.db")
	ctx := context.Background()
	var output strings.Builder
	if err := run(ctx, []string{"-db", path, "-issue-admin-token"}, nil, &output, io.Discard, nil); err != nil {
		t.Fatal(err)
	}
	token := strings.TrimSpace(strings.Split(strings.Split(output.String(), "ADMIN_TOKEN=")[1], "\n")[0])
	db, err := sqlite.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	id := "local-runtime-device"
	err = db.RegisterDevicePair(ctx, sqlite.Device{DeviceID: id, Status: "active", TokenVersion: 1, TokenHash: "local-test-hash", Ed25519PublicKey: "local-test-key", DeviceX25519Public: "local-test-x", PairedAt: now}, sqlite.Session{SessionID: "local-test-session", DeviceID: id, CreatedAt: now})
	db.Close()
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	ready := make(chan net.Addr, 1)
	done := make(chan error, 1)
	var logs strings.Builder
	go func() {
		done <- run(ctx, []string{"-db", path, "-listen=127.0.0.1:0", "-enable-query-retention"}, nil, &logs, io.Discard, func(a net.Addr) { ready <- a })
	}()
	var addr net.Addr
	select {
	case addr = <-ready:
	case err := <-done:
		t.Fatal(err)
	case <-time.After(8 * time.Second):
		t.Fatal("startup timeout")
	}
	defer func() {
		cancel()
		select {
		case err := <-done:
			if err != nil {
				t.Error(err)
			}
		case <-time.After(8 * time.Second):
			t.Error("shutdown timeout")
		}
	}()
	call := func(method, path, body string) (int, map[string]any) {
		t.Helper()
		req, _ := http.NewRequest(method, "http://"+addr.String()+path, strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("Content-Type", "application/json")
		client := &http.Client{Timeout: 3 * time.Second}
		res, err := client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		var result map[string]any
		json.NewDecoder(res.Body).Decode(&result)
		return res.StatusCode, result
	}
	status, policy := call("GET", "/api/v1/admin/settings/query-retention", "")
	if status != 200 {
		t.Fatalf("retention admin unavailable: %d %v", status, policy)
	}
	status, _ = call("GET", "/healthz", "")
	if status != 200 {
		t.Fatal("ordinary routes suppressed", status)
	}
	status, result := call("POST", "/api/v1/admin/commands", `{"target":"local-runtime-device","type":503,"payload":{"type":503},"actor":"local-admin","idempotencyKey":"8dd65b2e-7523-47c4-9d39-7fbefbdbe8bd","dryRun":false}`)
	if status < 200 || status >= 300 {
		t.Fatalf("command rejected: %d %v", status, result)
	}
	command, ok := result["commandId"].(string)
	if !ok || command == "" {
		t.Fatal("missing commandId", result)
	}
	db, err = sqlite.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	rows, err := db.QueryDump(context.Background(), `SELECT target,type,mode FROM query_retention_enrollment_v1 WHERE command_id=?`, command)
	if err != nil || len(rows) != 1 || rows[0][0] != id || rows[0][1] != "503" || rows[0][2] != "B" {
		t.Fatalf("actual submission not enrolled: %v %v", rows, err)
	}
	if strings.Contains(logs.String(), "SYNTHETIC_") {
		t.Fatal("synthetic bootstrap ran")
	}
}
