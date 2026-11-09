package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

func TestRunRobotRegistryCompleteAssembly(t *testing.T) {
	for _, enabled := range []bool{false, true} {
		t.Run(map[bool]string{false: "default_off", true: "enabled"}[enabled], func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "runtime.db")
			output := &strings.Builder{}
			if err := run(context.Background(), []string{"-db", path, "-issue-admin-token"}, nil, output, io.Discard, nil); err != nil {
				t.Fatal(err)
			}
			raw := strings.TrimSpace(strings.Split(strings.Split(output.String(), "ADMIN_TOKEN=")[1], "\n")[0])
			db, err := sqlite.Open(path)
			if err != nil {
				t.Fatal(err)
			}
			err = db.UpsertDevice(context.Background(), sqlite.Device{DeviceID: "synthetic-lab", Status: "active", PairedAt: time.Now()})
			db.Close()
			if err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			ready := make(chan net.Addr, 1)
			done := make(chan error, 1)
			args := []string{"-db", path, "-listen", "127.0.0.1:0"}
			if enabled {
				args = append(args, "-enable-robot-registry")
			}
			go func() { done <- run(ctx, args, nil, io.Discard, io.Discard, func(a net.Addr) { ready <- a }) }()
			var addr net.Addr
			select {
			case addr = <-ready:
			case err := <-done:
				t.Fatalf("startup: %v", err)
			case <-time.After(5 * time.Second):
				t.Fatal("startup timeout")
			}
			client := &http.Client{Timeout: 3 * time.Second}
			request := func(method, path, body string, want int) string {
				t.Helper()
				req, _ := http.NewRequest(method, "http://"+addr.String()+path, strings.NewReader(body))
				req.Header.Set("Authorization", "Bearer "+raw)
				req.Header.Set("Content-Type", "application/json")
				resp, err := client.Do(req)
				if err != nil {
					t.Fatal(err)
				}
				defer resp.Body.Close()
				b, _ := io.ReadAll(resp.Body)
				if resp.StatusCode != want {
					t.Fatalf("%s %s status=%d body=%s", method, path, resp.StatusCode, b)
				}
				return string(b)
			}
			if !enabled {
				request("GET", "/api/v1/admin/robots", "", 409)
			} else {
				request("POST", "/api/v1/admin/robots", `{"robotId":"synthetic-robot"}`, 201)
				request("POST", "/api/v1/admin/robots/synthetic-robot/binding", `{"deviceId":"synthetic-lab"}`, 200)
				body := request("GET", "/api/v1/admin/devices", "", 200)
				if !strings.Contains(body, `"robotId":"synthetic-robot"`) {
					t.Fatal("binding not projected")
				}
				request("POST", "/api/v1/admin/robots/synthetic-robot/openapi-tokens", `{}`, 201)
			}
			cancel()
			select {
			case err := <-done:
				if err != nil {
					t.Fatal(err)
				}
			case <-time.After(5 * time.Second):
				t.Fatal("shutdown timeout")
			}
			if enabled {
				called := false
				err := run(context.Background(), []string{"-db", path, "-listen", "127.0.0.1:0"}, nil, io.Discard, io.Discard, func(net.Addr) { called = true })
				if err == nil || called || !strings.Contains(err.Error(), "requires -enable-robot-registry") {
					t.Fatalf("silent downgrade: %v ready=%v", err, called)
				}
			}
		})
	}
}

func TestRunRobotRegistryRejectsUnownedWorkBeforeRecovery(t *testing.T) {
	path := filepath.Join(t.TempDir(), "legacy.db")
	db, err := sqlite.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	_, err = db.Exec(context.Background(), `INSERT INTO commands(command_id,target,command_type,payload,state,created_at) VALUES('legacy','synthetic-device',502,'{}','dispatched',1)`)
	db.Close()
	if err != nil {
		t.Fatal(err)
	}
	ready := false
	err = run(context.Background(), []string{"-db", path, "-enable-robot-registry"}, nil, io.Discard, io.Discard, func(net.Addr) { ready = true })
	if err == nil || ready || !strings.Contains(err.Error(), "unresolved legacy commands") {
		t.Fatalf("err=%v ready=%v", err, ready)
	}
	db, err = sqlite.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	rows, err := db.QueryDump(context.Background(), `SELECT state FROM commands WHERE command_id='legacy'`)
	if err != nil || len(rows) != 1 || rows[0][0] != "dispatched" {
		t.Fatalf("recovery ran before preflight: %v %v", rows, err)
	}
}
