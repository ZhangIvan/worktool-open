package main

import (
	"bytes"
	"cn.worktool.open/server/internal/admin"
	"cn.worktool.open/server/internal/api"
	"cn.worktool.open/server/internal/config"
	"cn.worktool.open/server/internal/gateway"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestControlledRetentionConfig(t *testing.T) {
	c, e := config.Load(nil, nil)
	if e != nil || c.ControlledQueryRetentionSynthetic {
		t.Fatal(c, e)
	}
	args := []string{"-controlled-query-retention-synthetic", "-db=:memory:", "-listen=127.0.0.1:0", "-admin-ui=../../../admin"}
	c, e = config.Load(args, []string{"WT_DB=DO-NOT-OPEN.db", "WT_CALLBACK_URL=https://DO-NOT-CONTACT.invalid", "WT_CALLBACK_SECRET=DO-NOT-USE", "WT_TLS_KEY=DO-NOT-READ"})
	if e != nil || c.DBPath != ":memory:" || c.CallbackSecret != "" || c.TLSKeyFile != "" {
		t.Fatal(c, e)
	}
	for _, bad := range []string{"-db=existing.db", "-listen=localhost:8080", "-listen=0.0.0.0:8080", "-callback-url=http://127.0.0.1:1", "-enable-v1-compat", "-issue-admin-token", "-issue-approver-token", "-allow-nonloopback-callback", "-admin-ui=", "-tls-cert=DO-NOT-READ", "-callback-secret=DO-NOT-USE", "-controlled-query-retention-synthetic=false", "unexpected-positional"} {
		if _, e := config.Load(append(append([]string{}, args...), bad), nil); e == nil {
			t.Fatalf("accepted %s", bad)
		}
	}
}
func TestControlledRetentionRealStartup(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	var output bytes.Buffer
	ready := make(chan net.Addr, 1)
	done := make(chan error, 1)
	ui, e := filepath.Abs("../../../admin")
	if e != nil {
		t.Fatal(e)
	}
	go func() {
		done <- run(ctx, []string{"-controlled-query-retention-synthetic", "-db=:memory:", "-listen=127.0.0.1:0", "-admin-ui=" + ui}, nil, &output, io.Discard, func(a net.Addr) { ready <- a })
	}()
	var addr net.Addr
	select {
	case addr = <-ready:
	case e := <-done:
		t.Fatalf("startup: %v", e)
	case <-time.After(15 * time.Second):
		t.Fatal("startup timeout")
	}
	defer func() {
		cancel()
		select {
		case e := <-done:
			if e != nil {
				t.Error(e)
			}
		case <-time.After(8 * time.Second):
			t.Error("shutdown timeout")
		}
	}()
	token := strings.Split(strings.Split(output.String(), "SYNTHETIC_ADMIN_TOKEN=")[1], "\n")[0]
	client := &http.Client{Timeout: 5 * time.Second}
	call := func(method, path, body, auth string) (int, map[string]any, http.Header) {
		t.Helper()
		req, e := http.NewRequest(method, "http://"+addr.String()+path, strings.NewReader(body))
		if e != nil {
			t.Fatal(e)
		}
		if auth != "" {
			req.Header.Set("Authorization", "Bearer "+auth)
		}
		res, e := client.Do(req)
		if e != nil {
			t.Fatal(e)
		}
		defer res.Body.Close()
		raw, e := io.ReadAll(res.Body)
		if e != nil {
			t.Fatal(e)
		}
		var obj map[string]any
		_ = json.Unmarshal(raw, &obj)
		return res.StatusCode, obj, res.Header
	}
	path := "/api/v1/admin/settings/query-retention"
	approver := strings.Split(strings.Split(output.String(), "SYNTHETIC_APPROVER_TOKEN=")[1], "\n")[0]
	if code, _, _ := call("GET", path, "", approver); code != 401 {
		t.Fatal("approver was granted admin", code)
	}
	for _, path := range []string{"/api/v1/admin/callbacks/test", "/api/v1/admin/pairing-codes", "/api/v1/admin/commands"} {
		if code, _, _ := call("POST", path, `{}`, token); code != 403 {
			t.Fatal("unsafe fixture route", path, code)
		}
	}

	if code, _, _ := call("GET", path, "", ""); code != 401 {
		t.Fatal("unauthorized", code)
	}
	if code, cfg, _ := call("GET", path, "", token); code != 200 || cfg["mode"] != "B" {
		t.Fatal(code, cfg)
	}
	if code, _, _ := call("PUT", path, `{"mode":"A","expectedVersion":1}`, token); code != 200 {
		t.Fatal(code)
	}
	if code, _, _ := call("PUT", path, `{"mode":"B","expectedVersion":1}`, token); code != 409 {
		t.Fatal("stale CAS", code)
	}
	if code, _, _ := call("PUT", path, `{"mode":"B","expectedVersion":2,"extra":true}`, token); code != 400 {
		t.Fatal("strict schema", code)
	}
	if code, _, _ := call("PUT", "/api/v1/admin/settings/event-callbacks", `{"pushEventCallback":false}`, token); code != 200 {
		t.Fatal(code)
	}
	if code, cfg, _ := call("GET", path, "", token); code != 200 || cfg["mode"] != "A" || cfg["enabled"] != false {
		t.Fatal(code, cfg)
	}
	if code, r, _ := call("GET", "/api/v1/admin/commands/synthetic-query-corps/query-result/body?target="+syntheticDevice, "", token); code != 200 || r["body"] == nil {
		t.Fatal(code, r)
	}
	if code, _, h := call("GET", "/admin/", "", ""); code != 200 || h.Get("Content-Security-Policy") == "" {
		t.Fatal("UI/CSP", code)
	}
	if code, _, _ := call("GET", "/ws/v2", "", ""); code != 404 {
		t.Fatal("device route exposed", code)
	}
}

func TestControlledRetentionLifecycleAndAssembly(t *testing.T) {
	ctx := context.Background()
	db, err := sqlite.Open(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	machine := statemachine.Default()
	pipeline := scheduler.New(db, machine)
	logger := log.New(io.Discard, "", 0)
	hub := gateway.New(db, pipeline, machine, logger)
	srv := api.NewServer(db, hub, pipeline, machine, logger)
	cfg := config.Default()
	cfg.ControlledQueryRetentionSynthetic = true
	cfg.DBPath = ":memory:"
	cfg.Listen = "127.0.0.1:0"
	cfg.AdminUIDir = "../../../admin"
	if _, err := assembleControlledRetention(ctx, cfg, db, srv, hub); err == nil {
		t.Fatal("missing outbox accepted")
	}
	srv.Outbox, err = api.NewOutboxWorker(db, api.OutboxConfig{Client: controlledCallbackClient(true)}, logger)
	if err != nil {
		t.Fatal(err)
	}
	q, err := assembleControlledRetention(ctx, cfg, db, srv, hub)
	if err != nil {
		t.Fatal(err)
	}
	// Positive scope control uses the real Admin handler on this exact assembly.
	// There is no approver read-only route. Invalid decision input ends after auth,
	// before any decision. The browser-facing fixture continues to block this POST.
	adm := admin.New(admin.Deps{DB: db, Pipeline: pipeline, QueryRetention: q, Log: logger})
	approver, e := adm.IssueApproverToken(ctx)
	if e != nil {
		t.Fatal(e)
	}
	mux := http.NewServeMux()
	adm.Register(mux)
	request := func(method, path, body, token string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("Authorization", "Bearer "+token)
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	positive := request("POST", "/api/v1/admin/approvals/synthetic-absent/decision", `{}`, approver)
	if positive.Code != 400 || !strings.Contains(positive.Body.String(), "INVALID_DECISION") {
		t.Fatal("approver positive auth", positive.Code, positive.Body.String())
	}
	unknown := request("POST", "/api/v1/admin/approvals/synthetic-absent/decision", `{}`, "unknown-synthetic-token")
	if unknown.Code != 401 {
		t.Fatal("unknown token positive control", unknown.Code)
	}
	before, e := q.Config(ctx)
	if e != nil {
		t.Fatal(e)
	}
	audits, e := db.QueryDump(ctx, `SELECT count(*) FROM audit_log`)
	if e != nil {
		t.Fatal(e)
	}
	denied := request("PUT", "/api/v1/admin/settings/query-retention", `{"mode":"A","expectedVersion":1}`, approver)
	if denied.Code != 401 {
		t.Fatal("existing requireAdmin scope contract", denied.Code)
	}
	after, e := q.Config(ctx)
	if e != nil || before != after {
		t.Fatal("denied mutation changed policy", before, after, e)
	}
	afterAudits, e := db.QueryDump(ctx, `SELECT count(*) FROM audit_log`)
	if e != nil || audits[0][0] != afterAudits[0][0] {
		t.Fatal("denied mutation wrote audit", audits, afterAudits, e)
	}
	if srv.QueryRetention != q || pipeline.QueryRetention != q || srv.Outbox.QueryRetention != q {
		t.Fatal("incomplete wiring")
	}
	// Policy/in-flight semantics use the same startup-built controller, real
	// API query handler, and Admin handler. No network transport is invoked.
	adminToken, e := adm.IssueAdminToken(ctx)
	if e != nil {
		t.Fatal(e)
	}
	now := time.Now().UTC()
	device := "synthetic-permit-device"
	if e := db.RegisterDevicePair(ctx, sqlite.Device{DeviceID: device, RobotID: "synthetic-permit-robot", Status: "active", TokenVersion: 1, TokenHash: "unusable-synthetic-permit-token", PairedAt: now}, sqlite.Session{SessionID: "synthetic-permit-session", DeviceID: device, State: "closed", CreatedAt: now}); e != nil {
		t.Fatal(e)
	}
	owner, found, e := db.CurrentPairingOwnerTx(ctx, nil, device)
	if e != nil || !found {
		t.Fatal(e)
	}
	ownerCtx := sqlite.WithPairingOwner(ctx, owner)
	submit := func(id string) {
		t.Helper()
		c := sqlite.Command{CommandID: id, Target: device, CommandType: 506, Payload: `{"type":506}`, State: "running", RiskClass: "L0", CreatedAt: time.Now().UTC()}
		if e := db.InsertCommand(ctx, nil, c); e != nil {
			t.Fatal(e)
		}
		c.State = "succeeded"
		c.TerminalAt = sql.NullTime{Time: time.Now().UTC(), Valid: true}
		c.TerminalState = sql.NullString{String: "succeeded", Valid: true}
		if e := db.UpdateCommandState(ctx, nil, c); e != nil {
			t.Fatal(e)
		}
		if ok, e := srv.HandleQueryResult(ownerCtx, device, id, json.RawMessage(`{"type":506,"corpList":["Synthetic Permit Corp"]}`)); e != nil || !ok {
			t.Fatal(ok, e)
		}
	}
	for _, id := range []string{"synthetic-permit-success", "synthetic-permit-retry", "synthetic-permit-pending"} {
		submit(id)
	}
	success, ok, e := q.AcquirePermit(ctx, "synthetic-permit-success", time.Now())
	if e != nil || !ok {
		t.Fatal(ok, e)
	}
	retry, ok, e := q.AcquirePermit(ctx, "synthetic-permit-retry", time.Now())
	if e != nil || !ok {
		t.Fatal(ok, e)
	}
	switches := "/api/v1/admin/settings/event-callbacks"
	if w := request("PUT", switches, `{"pushEventCallback":false}`, adminToken); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if _, ok, e := q.AcquirePermit(ctx, "synthetic-permit-pending", time.Now()); e != nil || ok {
		t.Fatal("off acquired pending", ok, e)
	}
	if e := q.CompletePermit(ctx, success, 204, false, time.Now()); e != nil {
		t.Fatal(e)
	}
	if e := q.CompletePermit(ctx, retry, 503, true, time.Now()); e != nil {
		t.Fatal(e)
	}
	for id, want := range map[string]string{"synthetic-permit-success": "delivered", "synthetic-permit-retry": "suppressed", "synthetic-permit-pending": "suppressed"} {
		record, e := q.Record(ctx, device, id, time.Now(), true)
		if e != nil || record.DeliveryState != want || len(record.Body) == 0 {
			t.Fatal(id, record, e)
		}
	}
	if w := request("PUT", switches, `{"pushEventCallback":true}`, adminToken); w.Code != 200 {
		t.Fatal(w.Code)
	}
	if _, ok, e := q.AcquirePermit(ctx, "synthetic-permit-pending", time.Now()); e != nil || ok {
		t.Fatal("reopen replayed history", ok, e)
	}
	current, e := q.Config(ctx)
	if e != nil {
		t.Fatal(e)
	}
	if w := request("PUT", "/api/v1/admin/settings/query-retention", fmt.Sprintf(`{"mode":"A","expectedVersion":%d}`, current.Version), adminToken); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if w := request("PUT", switches, `{"pushEventCallback":false}`, adminToken); w.Code != 200 {
		t.Fatal(w.Code)
	}
	submit("synthetic-A-off")
	record, e := q.Record(ctx, device, "synthetic-A-off", time.Now(), true)
	if e != nil || len(record.Body) != 0 {
		t.Fatal("A off retained new body", record, e)
	}

	other, err := sqlite.Open(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer other.Close()
	if q.ValidateAssembly(other) == nil {
		t.Fatal("same DB check missing")
	}
	if err := seedControlledRetention(ctx, db, q); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `UPDATE query_retention_v1 SET body_expires=?`, time.Now().Add(-time.Second).UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if err := controlledRetentionTick(ctx, hub); err != nil {
		t.Fatal(err)
	}

	rows, err := db.QueryDump(ctx, `SELECT count(*) FROM query_retention_v1 WHERE body<>''`)
	if err != nil || len(rows) != 1 || rows[0][0] != "0" {
		t.Fatal("independent sweep failed", rows, err)
	}
	q.MarkCommitUncertain()
	if err := runControlledRetention(ctx, hub, time.Second); err == nil {
		t.Fatal("poisoned lifecycle did not fail closed")
	}
}
