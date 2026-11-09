package admin

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"cn.worktool.open/server/internal/store/sqlite"
)

const controlledHTTPTestBearer = "synthetic-fixed-http-admin-not-user-credential"

// Test installation only, on a fresh t.TempDir database. Never a production
// bootstrap API: save exact generated trigger DDL, seed fixed synthetic rows,
// restore that DDL in the same transaction, then require the real strict opener.
func controlledHTTPFixture(t *testing.T) (*sqlite.ControlledAdminRegistry, string) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "synthetic-http.db")
	s, err := sqlite.CreateControlledAdminRegistry(context.Background(), path)
	if err != nil {
		t.Fatal(err)
	}
	if err = s.Close(); err != nil {
		t.Fatal(err)
	}
	raw, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatal(err)
	}
	defer raw.Close()
	tx, err := raw.Begin()
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	var restore []string
	for _, name := range []string{"fence_api_tokens_insert", "fence_devices_insert"} {
		var ddl string
		if err = tx.QueryRow(`SELECT sql FROM sqlite_master WHERE type='trigger' AND name=?`, name).Scan(&ddl); err != nil {
			t.Fatal(err)
		}
		restore = append(restore, ddl)
		if _, err = tx.Exec(`DROP TRIGGER ` + name); err != nil {
			t.Fatal(err)
		}
	}
	for _, token := range []struct{ raw, scope, status string }{{controlledHTTPTestBearer, "admin", "active"}, {"synthetic-http-approver", "approver", "active"}, {"synthetic-http-robot", "robot", "active"}, {"synthetic-http-revoked", "admin", "revoked"}} {
		hash := fmt.Sprintf("%x", sha256.Sum256([]byte(token.raw)))
		if _, err = tx.Exec(`INSERT INTO api_tokens(token_hash,robot_id,status,created_ms) VALUES(?,?,?,1)`, hash, token.scope, token.status); err != nil {
			t.Fatal(err)
		}
	}
	if _, err = tx.Exec(`INSERT INTO devices(device_id,device_name,paired_at,updated_at) VALUES('SYNTHETIC-D','synthetic',1,1)`); err != nil {
		t.Fatal(err)
	}
	for _, ddl := range restore {
		if _, err = tx.Exec(ddl); err != nil {
			t.Fatal(err)
		}
	}
	if err = tx.Commit(); err != nil {
		t.Fatal(err)
	}
	s, err = sqlite.OpenControlledAdminRegistry(context.Background(), path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	return s, path
}

func controlledHTTPRequest(h http.Handler, method, path, body, auth string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	if auth != "" {
		r.Header.Set("Authorization", auth)
	}
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}

func TestControlledHTTPBearerAndContract(t *testing.T) {
	s, _ := controlledHTTPFixture(t)
	h := NewControlledRegistryHandler(s)
	for _, raw := range []string{"", "admin", "synthetic-http-approver", "synthetic-http-robot", "synthetic-http-revoked", fmt.Sprintf("%x", sha256.Sum256([]byte(controlledHTTPTestBearer)))} {
		w := controlledHTTPRequest(h, "POST", "/api/v1/admin/robots", `{"robotId":"A"}`, "Bearer "+raw)
		if w.Code != 401 || !strings.Contains(w.Body.String(), `"error":"INVALID_TOKEN"`) {
			t.Fatalf("unauthorized status=%d %s", w.Code, w.Body.String())
		}
	}
	auth := "Bearer " + controlledHTTPTestBearer
	for _, tc := range []struct {
		method, path, body string
		status             int
	}{
		{"GET", "/api/v1/admin/robots", "", 200},
		{"POST", "/api/v1/admin/robots", `{"robotId":"A"}`, 201},
		{"POST", "/api/v1/admin/robots", `{"robotId":"A"}`, 409},
		{"POST", "/api/v1/admin/robots/A/binding", `{"deviceId":"SYNTHETIC-D","expectedDeviceId":"","expectedRevision":"0"}`, 200},
		{"POST", "/api/v1/admin/robots/A/binding", `{"deviceId":"SYNTHETIC-D","expectedDeviceId":"SYNTHETIC-D","expectedRevision":"2"}`, 200},
		{"DELETE", "/api/v1/admin/robots/A/binding", `{"expectedDeviceId":"SYNTHETIC-D","expectedRevision":"2"}`, 200},
		{"DELETE", "/api/v1/admin/robots/A/binding", `{"expectedDeviceId":"","expectedRevision":"3"}`, 200},
		{"POST", "/api/v1/admin/robots/MISSING/binding", `{"deviceId":"SYNTHETIC-D","expectedDeviceId":"","expectedRevision":"0"}`, 404},
	} {
		w := controlledHTTPRequest(h, tc.method, tc.path, tc.body, auth)
		if w.Code != tc.status {
			t.Fatalf("%s %s got %d want %d: %s", tc.method, tc.path, w.Code, tc.status, w.Body.String())
		}
		if strings.Contains(w.Body.String(), controlledHTTPTestBearer) {
			t.Fatal("credential response leakage")
		}
	}
	w := controlledHTTPRequest(h, "GET", "/api/v1/admin/devices", "", auth)
	var out struct {
		Devices []map[string]any `json:"devices"`
		Count   int              `json:"count"`
	}
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &out) != nil || out.Count != 1 {
		t.Fatalf("devices %s", w.Body.String())
	}
	for _, key := range []string{"deviceId", "robotId", "deviceName", "status", "tokenVersion", "epoch", "pairedAtMs", "updatedAtMs", "lastSessionMs", "online"} {
		if _, ok := out.Devices[0][key]; !ok {
			t.Errorf("missing %s", key)
		}
	}
	if out.Devices[0]["online"] != false {
		t.Fatal("claimed gateway session")
	}
}

func TestControlledHTTPStrictBodyAndRoutes(t *testing.T) {
	s, _ := controlledHTTPFixture(t)
	h := NewControlledRegistryHandler(s)
	auth := "Bearer " + controlledHTTPTestBearer
	for _, body := range []string{"", `{`, `null`, `{"robotId":"A","scope":"admin"}`, `{"robotId":"A"} {}`, `{"robotId":"` + strings.Repeat("A", 4096) + `"}`} {
		w := controlledHTTPRequest(h, "POST", "/api/v1/admin/robots", body, auth)
		if w.Code != 400 {
			t.Errorf("bad body status=%d", w.Code)
		}
	}
	for _, path := range []string{"/admin/", "/api/v2/pair", "/ws", "/webserver/wework/A", "/api/v1/admin/pairing-codes", "/api/v1/admin/commands", "/api/v1/admin/robots/A/openapi-tokens", "/api/v1/admin/cron-jobs", "/api/v1/admin/settings", "/openapi/v1/robots"} {
		w := controlledHTTPRequest(h, "POST", path, `{}`, auth)
		if w.Code != 404 {
			t.Errorf("unsupported %s status=%d", path, w.Code)
		}
	}
	for _, auth := range []string{"Basic " + controlledHTTPTestBearer, "Bearer  " + controlledHTTPTestBearer, "Bearer " + controlledHTTPTestBearer + ",extra"} {
		if w := controlledHTTPRequest(h, "GET", "/api/v1/admin/robots", "", auth); w.Code != 401 {
			t.Fatal("invalid bearer accepted")
		}
	}
	r := httptest.NewRequest("GET", "/api/v1/admin/robots?token="+controlledHTTPTestBearer, nil)
	r.AddCookie(&http.Cookie{Name: "token", Value: controlledHTTPTestBearer})
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != 401 {
		t.Fatal("query/cookie authorized")
	}
	r = httptest.NewRequest("GET", "/api/v1/admin/robots", nil)
	r.Header.Add("Authorization", auth)
	r.Header.Add("Authorization", auth)
	w = httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != 401 {
		t.Fatal("duplicate authorization accepted")
	}
}

func TestControlledHTTPFreshNoCredentials(t *testing.T) {
	s, err := sqlite.CreateControlledAdminRegistry(context.Background(), filepath.Join(t.TempDir(), "fresh.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	h := NewControlledRegistryHandler(s)
	for _, path := range []string{"/api/v1/admin/robots", "/api/v1/admin/devices"} {
		if w := controlledHTTPRequest(h, "GET", path, "", "Bearer "+controlledHTTPTestBearer); w.Code != 401 {
			t.Fatal("fresh profile authorized")
		}
	}
	if w := controlledHTTPRequest(h, "GET", "/healthz", "", ""); w.Code != 200 {
		t.Fatal("health unavailable")
	}
}

type controlledRevokeReader struct {
	reader io.Reader
	before func()
}

func (r *controlledRevokeReader) Read(p []byte) (int, error) {
	if r.before != nil {
		fn := r.before
		r.before = nil
		fn()
	}
	return r.reader.Read(p)
}

func TestControlledHTTPRevocationBetweenAuthAndMutation(t *testing.T) {
	s, path := controlledHTTPFixture(t)
	h := NewControlledRegistryHandler(s)
	body := &controlledRevokeReader{reader: strings.NewReader(`{"robotId":"MUST_NOT_REGISTER"}`), before: func() {
		raw, err := sql.Open("sqlite", path)
		if err != nil {
			t.Fatal(err)
		}
		defer raw.Close()
		var ddl string
		if err = raw.QueryRow(`SELECT sql FROM sqlite_master WHERE name='fence_api_tokens_update'`).Scan(&ddl); err != nil {
			t.Fatal(err)
		}
		tx, err := raw.Begin()
		if err != nil {
			t.Fatal(err)
		}
		defer tx.Rollback()
		for _, q := range []string{`DROP TRIGGER fence_api_tokens_update`, `UPDATE api_tokens SET status='revoked' WHERE robot_id='admin'`, ddl} {
			if _, err = tx.Exec(q); err != nil {
				t.Fatal(err)
			}
		}
		if err = tx.Commit(); err != nil {
			t.Fatal(err)
		}
	}}
	r := httptest.NewRequest("POST", "/api/v1/admin/robots", body)
	r.Header.Set("Authorization", "Bearer "+controlledHTTPTestBearer)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != 401 {
		t.Fatalf("stale auth mutation status=%d body=%s", w.Code, w.Body.String())
	}
	raw, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatal(err)
	}
	defer raw.Close()
	var n int
	if err = raw.QueryRow(`SELECT count(*) FROM robot_registry_candidate WHERE robot_id='MUST_NOT_REGISTER'`).Scan(&n); err != nil || n != 0 {
		t.Fatal("revoked mutation committed", n, err)
	}
}
