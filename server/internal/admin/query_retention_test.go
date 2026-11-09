package admin

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

// Local temporary SQLite and direct ServeHTTP only; no listener or device.
func TestAdminQueryRetentionCandidate(t *testing.T) {
	ctx := context.Background()
	db, err := sqlite.Open(filepath.Join(t.TempDir(), "synthetic.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	now := time.Date(2026, 11, 8, 10, 0, 0, 0, time.UTC)
	q, err := db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if err != nil {
		t.Fatal(err)
	}
	s := New(Deps{DB: db, QueryRetention: q, Now: func() time.Time { return now }})
	token, err := s.IssueAdminToken(ctx)
	if err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	s.Register(mux)
	call := func(method, path, body, auth string) (int, map[string]any, string) {
		t.Helper()
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		if auth != "" {
			r.Header.Set("Authorization", "Bearer "+auth)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var v map[string]any
		if json.Unmarshal(w.Body.Bytes(), &v) != nil {
			t.Fatalf("invalid JSON: %s", w.Body)
		}
		return w.Code, v, w.Body.String()
	}
	path := "/api/v1/admin/settings/query-retention"
	approver, err := s.IssueApproverToken(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if code, _, _ := call("GET", path, "", approver); code != 401 && code != 403 {
		t.Fatalf("approver access %d", code)
	}

	if code, _, _ := call("GET", path, "", ""); code != 401 {
		t.Fatalf("unauth %d", code)
	}
	if code, v, _ := call("GET", path, "", token); code != 200 || v["mode"] != "B" || v["version"] != float64(1) {
		t.Fatalf("default %d %v", code, v)
	}
	for _, body := range []string{`{}`, `{"mode":"C","expectedVersion":1}`, `{"mode":"A","expectedVersion":1,"enabled":false}`, `{"mode":"A","expectedVersion":1} {}`, `{"mode":"A","expectedVersion":0}`} {
		if code, _, _ := call("PUT", path, body, token); code != 400 {
			t.Fatalf("invalid %s status %d", body, code)
		}
	}
	if code, v, _ := call("PUT", path, `{"mode":"A","expectedVersion":1}`, token); code != 200 || v["mode"] != "A" || v["version"] != float64(2) {
		t.Fatalf("switch %d %v", code, v)
	}
	if code, _, _ := call("PUT", path, `{"mode":"B","expectedVersion":1}`, token); code != 409 {
		t.Fatalf("stale %d", code)
	}
	// An old UI missing retention fields must not reset A to B.
	for _, body := range []string{`{"pushImage":true}`, `{"pushEventCallback":false}`, `{"pushEventCallback":true}`} {
		if code, _, _ := call("PUT", "/api/v1/admin/settings/event-callbacks", body, token); code != 200 {
			t.Fatalf("legacy %d", code)
		}
		cfg, e := q.Config(ctx)
		if e != nil || cfg.Mode != "A" {
			t.Fatalf("legacy reset %v %v", cfg, e)
		}
	}

	// A failed audit must roll back both the legacy gate and D2 suppression.
	_, err = db.Exec(ctx, `CREATE TRIGGER synthetic_fail_gate_audit BEFORE INSERT ON audit_log WHEN NEW.kind='admin_settings_event_callbacks' BEGIN SELECT RAISE(ABORT,'synthetic failure'); END`)
	if err != nil {
		t.Fatal(err)
	}
	before, err := q.Config(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if code, _, _ := call("PUT", "/api/v1/admin/settings/event-callbacks", `{"pushEventCallback":false}`, token); code != 500 {
		t.Fatalf("failed transaction %d", code)
	}
	after, err := q.Config(ctx)
	if err != nil || after != before {
		t.Fatalf("gate not rolled back %v %v %v", before, after, err)
	}
	_, err = db.Exec(ctx, `DROP TRIGGER synthetic_fail_gate_audit`)
	if err != nil {
		t.Fatal(err)
	}
	ctx = queryPairFixture(t, db, "synthetic-device", "synthetic", now)
	err = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "synthetic-q", Target: "synthetic-device", CommandType: 503, Payload: `{"type":503}`, State: "queued", CreatedAt: now})
	if err != nil {
		t.Fatal(err)
	}
	tx, err := db.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	_, err = q.AdmitTx(ctx, tx, "synthetic-device", "synthetic-q", json.RawMessage(`{"type":503,"name":"synthetic-private-body","corporation":"synthetic-corp","alias":"","gender":"","job":"","phone":"","showName":"","sumInfo":"","workSign":""}`), now, now)
	if err != nil {
		tx.Rollback()
		t.Fatal(err)
	}
	if err = tx.Commit(); err != nil {
		t.Fatal(err)
	}
	result := "/api/v1/admin/commands/synthetic-q/query-result"
	if code, _, _ := call("GET", result+"?target=other", "", token); code != 404 {
		t.Fatalf("ownership %d", code)
	}
	if code, _, _ := call("GET", result, "", token); code != 400 {
		t.Fatalf("missing target %d", code)
	}
	if code, v, raw := call("GET", result+"?target=synthetic-device", "", token); code != 200 || v["dataState"] != "provisional" || strings.Contains(raw, "synthetic-private-body") {
		t.Fatalf("metadata %d %v", code, v)
	}
	if code, _, raw := call("GET", result+"/body?target=synthetic-device", "", token); code != 200 || !strings.Contains(raw, "synthetic-private-body") {
		t.Fatalf("body %d %s", code, raw)
	}
	now = now.Add(24 * time.Hour)
	if code, v, raw := call("GET", result+"/body?target=synthetic-device", "", token); code != 200 || v["dataState"] != "expired" || strings.Contains(raw, "synthetic-private-body") {
		t.Fatalf("expiry %d %v", code, v)
	}
	rows, err := db.QueryDump(ctx, `SELECT detail FROM audit_log`)
	if err != nil {
		t.Fatal(err)
	}
	for _, row := range rows {
		for _, value := range row {
			if strings.Contains(value, "synthetic-private-body") || strings.Contains(value, token) {
				t.Fatal("sensitive audit")
			}
		}
	}
	s.queryRetention = nil
	if code, _, _ := call("GET", path, "", token); code != 503 {
		t.Fatalf("disabled %d", code)
	}
}
