//go:build reliable_loopback_test

// Test-only local interoperability fixture. Never built by the production main.
// Only fresh synthetic databases are accepted; no callback worker is started.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"cn.worktool.open/server/internal/api"
	"cn.worktool.open/server/internal/gateway"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

const deviceID = "synthetic-union-device-01"
const scope = "synthetic-union"
const incarnation = "synthetic-pairing-v1"

func main() {
	dir := flag.String("dir", "", "fresh synthetic evidence directory (required)")
	legacy := flag.Bool("legacy", false, "leave reliable candidate disabled for default-path regression")
	flag.Parse()
	if *dir == "" {
		log.Fatal("-dir required")
	}
	if err := run(*dir, *legacy); err != nil {
		log.Fatal(err)
	}
}

func run(dir string, legacy bool) error {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	dbPath := filepath.Join(dir, "synthetic-loopback.sqlite")
	f, err := os.OpenFile(dbPath, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return fmt.Errorf("refusing non-fresh database: %w", err)
	}
	if err = f.Close(); err != nil {
		return err
	}
	db, err := sqlite.Open(filepath.ToSlash(dbPath))
	if err != nil {
		return err
	}
	defer db.Close()
	machine := statemachine.Default()
	pipeline := scheduler.New(db, machine)
	hub := gateway.New(db, pipeline, machine, log.Default())
	apiServer := api.NewServer(db, hub, pipeline, machine, log.Default())
	apiServer.FileDir = filepath.Join(dir, "synthetic-uploads")
	if !legacy {
		if err = hub.EnableSyntheticReliableIngest(context.Background(), scope, map[string]string{deviceID: incarnation}, sqlite.DefaultReliableLimits(), apiServer.HandleEventFrameItemsTx); err != nil {
			return err
		}
	}
	mux := api.NewServeMux(api.Options{Server: apiServer})
	code, err := apiServer.CreatePairingCode()
	if err != nil {
		return err
	}
	controlKey, err := wire.RandomHex(24)
	if err != nil {
		return err
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return err
	}
	defer ln.Close()
	baseURL := "http://" + ln.Addr().String()
	done := make(chan struct{})
	var once sync.Once
	var operations sync.Mutex
	respond := func(w http.ResponseWriter, value any) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(value)
	}
	register := func(path string, handler http.HandlerFunc) {
		mux.HandleFunc(path, func(w http.ResponseWriter, r *http.Request) {
			if r.Header.Get("X-Synthetic-Control") != controlKey {
				http.Error(w, "synthetic control credential required", 403)
				return
			}
			operations.Lock()
			defer operations.Unlock()
			handler(w, r)
		})
	}
	register("GET /__test/state", func(w http.ResponseWriter, r *http.Request) {
		queries := map[string]string{
			"callbackBindings": "SELECT robot_id,type,callback_url FROM openapi_callbacks ORDER BY robot_id,type",
			"commands":         "SELECT command_id,state,command_type,epoch,payload FROM commands ORDER BY created_at,command_id",
			"outbox":           "SELECT id,command_id,kind,status,payload FROM outbox ORDER BY id",
			"audit":            "SELECT id,kind,subject,detail FROM audit_log ORDER BY id",
			"synchronous":      "PRAGMA synchronous", "journalMode": "PRAGMA journal_mode",
		}
		if !legacy {
			queries["inbox"] = "SELECT event_id,state,attempts,next_attempt,identity,payload,receipt,last_error FROM reliable_inbox_v1 ORDER BY created_at,event_id"
			queries["results"] = "SELECT command_id,identity,success,dry_run FROM reliable_result_v1 ORDER BY command_id"
			queries["dispatch"] = "SELECT command_id,namespace,target,payload,epoch,created_at FROM reliable_dispatch_v1 ORDER BY command_id"
		}
		out := map[string]any{"activeSession": hub.HasActiveSession(deviceID), "reliableEnabled": !legacy, "callbackWorkerPresent": apiServer.Outbox != nil, "globalCallbackURL": "", "listenAddress": ln.Addr().String()}
		for key, q := range queries {
			rows, e := db.QueryDump(r.Context(), q)
			if e != nil {
				http.Error(w, e.Error(), 500)
				return
			}
			if rows == nil {
				rows = [][]string{}
			}
			cols := map[string][]string{
				"inbox":    {"logical_event_id", "state", "attempts", "next_attempt", "identity", "payload", "receipt", "last_error"},
				"commands": {"commandId", "state", "type", "epoch", "payload"},
				"outbox":   {"id", "commandId", "kind", "status", "payload"},
				"results":  {"commandId", "identity", "success", "dryRun"},
				"dispatch": {"commandId", "namespace", "target", "payload", "epoch", "createdAt"},
				"audit":    {"id", "kind", "subject", "detail"},
			}
			if names, ok := cols[key]; ok {
				objects := []map[string]string{}
				for _, row := range rows {
					obj := map[string]string{}
					for i, v := range row {
						obj[names[i]] = v
					}
					objects = append(objects, obj)
				}
				out[key] = objects
			} else {
				out[key] = rows
			}
		}
		respond(w, out)
	})
	register("POST /__test/process", func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Limit int `json:"limit"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&req); err != nil {
			http.Error(w, err.Error(), 400)
			return
		}
		if req.Limit == 0 {
			req.Limit = 16
		}
		n, e := hub.ProcessSyntheticReliableBatch(r.Context(), req.Limit)
		message := ""
		if e != nil {
			message = e.Error()
		}
		respond(w, map[string]any{"processed": n, "error": message})
	})
	register("POST /__test/command", func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Type    int             `json:"type"`
			Payload json.RawMessage `json:"payload"`
		}
		if e := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); e != nil {
			http.Error(w, e.Error(), 400)
			return
		}
		result, e := pipeline.Submit(r.Context(), scheduler.SubmitRequest{Target: deviceID, CommandType: req.Type, Payload: string(req.Payload)})
		if e != nil {
			http.Error(w, e.Error(), 400)
			return
		}
		n, e := hub.DispatchQueued(r.Context(), deviceID)
		message := ""
		if e != nil {
			message = e.Error()
		}
		respond(w, map[string]any{"commandId": result.CommandID, "state": result.State, "dispatched": n, "error": message})
	})
	register("POST /__test/redeliver", func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			CommandID string `json:"commandId"`
		}
		if e := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&req); e != nil {
			respond(w, map[string]any{"error": e.Error()})
			return
		}
		e := hub.RedeliverSyntheticReliableCommand(r.Context(), deviceID, req.CommandID)
		message := ""
		if e != nil {
			message = e.Error()
		}
		respond(w, map[string]any{"error": message, "commandId": req.CommandID})
	})
	register("POST /__test/dispatch", func(w http.ResponseWriter, r *http.Request) {
		n, e := hub.DispatchQueued(r.Context(), deviceID)
		message := ""
		if e != nil {
			message = e.Error()
		}
		respond(w, map[string]any{"dispatched": n, "error": message})
	})
	register("POST /__test/fault", func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Enabled bool   `json:"enabled"`
			Kind    string `json:"kind"`
		}
		if e := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&req); e != nil {
			http.Error(w, e.Error(), 400)
			return
		}
		q := "DROP TRIGGER IF EXISTS synthetic_union_outbox_abort"
		if req.Enabled {
			q = "CREATE TRIGGER IF NOT EXISTS synthetic_union_outbox_abort BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT,'synthetic union outbox fault'); END"
		}
		if req.Kind != "" && req.Kind != "outbox" {
			http.Error(w, "unsupported fault", 400)
			return
		}
		if _, e := db.Exec(r.Context(), q); e != nil {
			http.Error(w, e.Error(), 500)
			return
		}
		respond(w, map[string]any{"enabled": req.Enabled, "kind": "outbox"})
	})
	register("POST /__test/shutdown", func(w http.ResponseWriter, r *http.Request) {
		respond(w, map[string]bool{"stopping": true})
		once.Do(func() { close(done) })
	})
	config := map[string]any{"baseUrl": baseURL, "pairingCode": code, "deviceId": deviceID, "scope": scope, "pairingIncarnation": incarnation, "controlKey": controlKey, "reliableEnabled": !legacy, "databasePath": dbPath}
	raw, err := json.MarshalIndent(config, "", "  ")
	if err != nil {
		return err
	}
	if err = os.WriteFile(filepath.Join(dir, "config.json"), raw, 0600); err != nil {
		return err
	}
	// Expose only the real pair/session paths plus fixture control. In particular,
	// callback registration/probing and uploads cannot be reached in this fixture.
	limited := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !strings.HasPrefix(r.URL.Path, "/__test/") && r.URL.Path != "/api/v2/pair" && !strings.HasPrefix(r.URL.Path, "/api/v2/device-sessions") {
			http.NotFound(w, r)
			return
		}
		mux.ServeHTTP(w, r)
	})
	server := &http.Server{Handler: limited, ReadHeaderTimeout: 5 * time.Second}
	serveErrors := make(chan error, 1)
	go func() { serveErrors <- server.Serve(ln) }()
	log.Printf("synthetic fixture ready at %s; reliable=%v; no callback worker", baseURL, !legacy)
	select {
	case <-done:
	case err = <-serveErrors:
		if !errors.Is(err, http.ErrServerClosed) {
			return err
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	return server.Shutdown(ctx)
}
