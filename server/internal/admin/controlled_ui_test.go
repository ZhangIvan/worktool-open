package admin

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"path/filepath"
	"strings"
	"testing"

	"cn.worktool.open/server/internal/store/sqlite"
)

// This integration uses the real offline initializer, never fence removal or
// device seeding. The fixed public test credential is not a real credential.
func TestControlledUIFreshBootstrapIntegration(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "fresh-ui.db")
	sum := sha256.Sum256([]byte(controlledHTTPTestBearer))
	hash := hex.EncodeToString(sum[:])
	if err := sqlite.BootstrapControlledAdminRegistry(ctx, path, hash); err != nil {
		t.Fatal(err)
	}
	db, err := sqlite.OpenControlledAdminRegistry(ctx, path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if err := db.CheckAdminConfigured(ctx); err != nil {
		t.Fatal(err)
	}
	h := NewControlledRegistryHandler(db)
	auth := "Bearer " + controlledHTTPTestBearer
	for _, token := range []string{"", "Bearer synthetic-invalid"} {
		if w := controlledHTTPRequest(h, "GET", "/api/v1/admin/robots", "", token); w.Code != 401 {
			t.Fatal("anonymous/invalid credential accepted")
		}
	}
	for _, route := range []string{"/api/v1/admin/bootstrap", "/api/v2/pair", "/api/v1/admin/pairing-codes"} {
		if w := controlledHTTPRequest(h, "POST", route, "{}", auth); w.Code != 404 {
			t.Fatal("unsupported bootstrap/pair route exposed")
		}
	}
	for _, collection := range []string{"robots", "devices"} {
		w := controlledHTTPRequest(h, "GET", "/api/v1/admin/"+collection, "", auth)
		var body map[string]json.RawMessage
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &body) != nil || string(body[collection]) != "[]" || string(body["count"]) != "0" {
			t.Fatal("fresh collection must be an empty array with count zero")
		}
	}
	w := controlledHTTPRequest(h, "POST", "/api/v1/admin/robots", `{"robotId":"FRESH-UI-ROBOT"}`, auth)
	var registered sqlite.RegisteredRobotCandidate
	if w.Code != 201 || json.Unmarshal(w.Body.Bytes(), &registered) != nil || registered.RobotID != "FRESH-UI-ROBOT" || registered.CreatedMs <= 0 {
		t.Fatal("fresh registration contract failed")
	}
	checkUnbound := func() {
		t.Helper()
		w := controlledHTTPRequest(h, "GET", "/api/v1/admin/robots", "", auth)
		var body struct {
			Robots []sqlite.RegisteredRobotCandidate `json:"robots"`
			Count  int                               `json:"count"`
		}
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &body) != nil || body.Count != 1 || len(body.Robots) != 1 || body.Robots[0].RobotID != "FRESH-UI-ROBOT" || body.Robots[0].DeviceID != "" {
			t.Fatal("registered robot not listed as unbound")
		}
	}
	checkUnbound()
	w = controlledHTTPRequest(h, "POST", "/api/v1/admin/robots/FRESH-UI-ROBOT/binding", `{"deviceId":"MISSING-SYNTHETIC-DEVICE","expectedDeviceId":"","expectedRevision":"0"}`, auth)
	var rejected struct {
		Error string `json:"error"`
	}
	if w.Code != 404 || json.Unmarshal(w.Body.Bytes(), &rejected) != nil || rejected.Error != "DEVICE_NOT_FOUND" {
		t.Fatal("missing device was not rejected")
	}
	checkUnbound()
	raw, err := sql.Open("sqlite", "file:"+filepath.ToSlash(path)+"?mode=ro")
	if err != nil {
		t.Fatal(err)
	}
	defer raw.Close()
	for query, want := range map[string]int{
		`SELECT count(*) FROM api_tokens`:                                     1,
		`SELECT count(*) FROM devices`:                                        0,
		`SELECT count(*) FROM registry_admission`:                             0,
		`SELECT count(*) FROM audit_log WHERE kind='offline_admin_bootstrap'`: 1,
		`SELECT count(*) FROM audit_log WHERE kind='admin_robot_registered'`:  1,
	} {
		var count int
		if err := raw.QueryRow(query).Scan(&count); err != nil || count != want {
			t.Fatal("fresh bootstrap database invariant failed")
		}
	}
	var count int
	if err := raw.QueryRow(`SELECT count(*) FROM api_tokens WHERE token_hash=? AND robot_id='admin' AND status='active'`, hash).Scan(&count); err != nil || count != 1 {
		t.Fatal("initial admin identity mismatch")
	}
}

func TestControlledUIAssetsAndBoundary(t *testing.T) {
	h := NewControlledRegistryHandler(nil)
	for _, path := range []string{"/admin/", "/admin/app.js", "/admin/app.css"} {
		w := controlledHTTPRequest(h, "GET", path, "", "")
		if w.Code != 200 {
			t.Fatalf("%s: %d", path, w.Code)
		}
		if w.Header().Get("Cache-Control") != "no-store" || w.Header().Get("X-Content-Type-Options") != "nosniff" || w.Header().Get("Referrer-Policy") != "no-referrer" {
			t.Fatal("missing security headers")
		}
		csp := w.Header().Get("Content-Security-Policy")
		for _, want := range []string{"default-src 'none'", "script-src 'self'", "connect-src 'self'", "frame-ancestors 'none'", "form-action 'none'"} {
			if !strings.Contains(csp, want) {
				t.Fatalf("CSP missing %s: %s", want, csp)
			}
		}
		if strings.Contains(csp, "unsafe-inline") || strings.Contains(w.Body.String(), controlledHTTPTestBearer) {
			t.Fatal("unsafe asset")
		}
		head := controlledHTTPRequest(h, "HEAD", path, "", "")
		if head.Code != http.StatusOK || head.Body.Len() != 0 {
			t.Fatal("bad HEAD")
		}
		if p := controlledHTTPRequest(h, "POST", path, "{}", ""); p.Code != 404 {
			t.Fatal("static write supported")
		}
	}
	for _, path := range []string{"/admin/anything", "/admin/index.html", "/admin/app.test.cjs", "/admin/bootstrap", "/api/v1/admin/bootstrap", "/api/v1/admin/commands"} {
		if w := controlledHTTPRequest(h, "GET", path, "", ""); w.Code != 404 {
			t.Fatalf("unexpected route %s: %d", path, w.Code)
		}
	}
}

func TestControlledUIActualRegistryRoundTrip(t *testing.T) {
	db, _ := controlledHTTPFixture(t)
	h := NewControlledRegistryHandler(db)
	auth := "Bearer " + controlledHTTPTestBearer
	for _, tc := range []struct {
		method, path, body string
		code               int
	}{
		{"GET", "/admin/", "", 200},
		{"POST", "/api/v1/admin/robots", `{"robotId":"UI-ROBOT"}`, 201},
		{"GET", "/api/v1/admin/devices", "", 200},
		{"POST", "/api/v1/admin/robots/UI-ROBOT/binding", `{"deviceId":"SYNTHETIC-D","expectedDeviceId":"","expectedRevision":"0"}`, 200},
		{"GET", "/api/v1/admin/robots", "", 200},
		{"DELETE", "/api/v1/admin/robots/UI-ROBOT/binding", `{"expectedDeviceId":"SYNTHETIC-D","expectedRevision":"2"}`, 200},
	} {
		w := controlledHTTPRequest(h, tc.method, tc.path, tc.body, auth)
		if w.Code != tc.code {
			t.Fatalf("%s %s: %d %s", tc.method, tc.path, w.Code, w.Body.String())
		}
		if w.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("cache allowed")
		}
		if tc.path == "/api/v1/admin/robots" && tc.method == "GET" && (!strings.Contains(w.Body.String(), `"deviceId":"SYNTHETIC-D"`) || !strings.Contains(w.Body.String(), `"robotId":"UI-ROBOT"`)) {
			t.Fatal("real binding missing")
		}
	}
	if w := controlledHTTPRequest(h, "GET", "/api/v1/admin/robots", "", ""); w.Code != 401 {
		t.Fatal("unauthorized API")
	}
}
