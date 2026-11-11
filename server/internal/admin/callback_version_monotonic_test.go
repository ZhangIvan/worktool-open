package admin

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strconv"
	"sync/atomic"
	"testing"
)

func TestAdminCallbackVersionSameClockAllMutationPaths(t *testing.T) {
	for _, path := range []string{"http-put", "http-bind-upsert", "authorized-store-update", "authorized-store-bind-upsert"} {
		t.Run(path, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			probe := newJSONProbe(t)
			defer probe.Close()
			robot := "synthetic-monotonic-callback"
			sum := sha256.Sum256([]byte(f.token))
			hash := hex.EncodeToString(sum[:])
			version := func() int64 {
				rows, e := f.db.QueryDump(ctx, `SELECT updated_ms FROM openapi_callbacks WHERE robot_id=? AND type=11`, robot)
				if e != nil || len(rows) != 1 {
					t.Fatal(rows, e)
				}
				v, e := strconv.ParseInt(rows[0][0], 10, 64)
				if e != nil {
					t.Fatal(e)
				}
				return v
			}
			httpCall := func(method, url, token string) int {
				b, _ := json.Marshal(map[string]any{"robotId": robot, "type": 11, "callBackUrl": url})
				status, _ := f.callTok(t, method, "/api/v1/admin/callbacks", string(b), token)
				return status
			}
			mutate := func(first bool, url string) {
				t.Helper()
				switch path {
				case "http-put", "http-bind-upsert":
					method := http.MethodPost
					if !first && path == "http-put" {
						method = http.MethodPut
					}
					if status := httpCall(method, url, f.token); status != 200 {
						t.Fatal(status)
					}
				default:
					op := "bind"
					if !first && path == "authorized-store-update" {
						op = "update"
					}
					changed, e := f.db.MutateAuthorizedAdminCallback(ctx, hash, op, robot, 11, url, *f.now)
					if e != nil || changed != 1 {
						t.Fatal(changed, e)
					}
				}
			}
			// Real admin handler must not grant callback writes to unauthenticated or approver-only callers.
			for _, token := range []string{"", f.approverToken} {
				if status := httpCall(http.MethodPost, probe.URL+"/a", token); status != 401 && status != 403 {
					t.Fatal("unauthorized callback accepted", status)
				}
			}
			mutate(true, probe.URL+"/a")
			a := version()
			mutate(false, probe.URL+"/b")
			b := version()
			mutate(false, probe.URL+"/a")
			c := version()
			if !(a < b && b < c) {
				t.Fatalf("%s callback version did not advance at fixed clock: %d -> %d -> %d", path, a, b, c)
			}
			if _, e := f.db.Exec(ctx, `UPDATE api_tokens SET status='revoked' WHERE token_hash=?`, hash); e != nil {
				t.Fatal(e)
			}
			if status := httpCall(http.MethodPut, probe.URL+"/b", f.token); status != 401 && status != 403 {
				t.Fatal("revoked HTTP token allowed", status)
			}
			for _, op := range []string{"bind", "update"} {
				if _, e := f.db.MutateAuthorizedAdminCallback(ctx, hash, op, robot, 11, probe.URL+"/b", *f.now); e == nil {
					t.Fatal("revoked store authority allowed", op)
				}
			}
			if got := version(); got != c {
				t.Fatal(fmt.Sprintf("denied update mutated version: %d != %d", got, c))
			}
		})
	}
}

// Real HTTP probe mutates authorization or registration between initial auth
// and the write transaction, without sleeps or mocking the persistence method.
func TestAdminCallbackRechecksAuthorityAndExistenceAfterProbe(t *testing.T) {
	for _, mode := range []string{"revoke-bind", "revoke-update", "delete-update"} {
		t.Run(mode, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			robot := "synthetic-probe-race"
			var armed atomic.Bool
			sum := sha256.Sum256([]byte(f.token))
			hash := hex.EncodeToString(sum[:])
			probe := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if armed.Load() {
					var e error
					if mode == "delete-update" {
						_, e = f.db.Exec(ctx, `DELETE FROM openapi_callbacks WHERE robot_id=? AND type=11`, robot)
					} else {
						_, e = f.db.Exec(ctx, `UPDATE api_tokens SET status='revoked' WHERE token_hash=?`, hash)
					}
					if e != nil {
						t.Error(e)
					}
				}
				w.Header().Set("Content-Type", "application/json")
				w.WriteHeader(200)
				_, _ = w.Write([]byte(`{"code":0}`))
			}))
			defer probe.Close()
			body := func(path string) string {
				raw, _ := json.Marshal(map[string]any{"robotId": robot, "type": 11, "callBackUrl": probe.URL + path})
				return string(raw)
			}
			if status, _ := f.call(t, "POST", "/api/v1/admin/callbacks", body("/a"), true); status != 200 {
				t.Fatal(status)
			}
			before, e := f.db.QueryDump(ctx, `SELECT callback_url,updated_ms FROM openapi_callbacks WHERE robot_id=?`, robot)
			if e != nil {
				t.Fatal(e)
			}
			audits, e := f.db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE kind IN('admin_callback_bind','admin_callback_update')`)
			if e != nil {
				t.Fatal(e)
			}
			armed.Store(true)
			method := "PUT"
			if mode == "revoke-bind" {
				method = "POST"
			}
			status, _ := f.call(t, method, "/api/v1/admin/callbacks", body("/b"), true)
			want := 401
			if mode == "delete-update" {
				want = 404
			}
			if status != want {
				t.Fatalf("post-probe %s status %d want %d", mode, status, want)
			}
			after, e := f.db.QueryDump(ctx, `SELECT callback_url,updated_ms FROM openapi_callbacks WHERE robot_id=?`, robot)
			if e != nil {
				t.Fatal(e)
			}
			if mode == "delete-update" {
				if len(after) != 0 {
					t.Fatal("PUT resurrected deleted callback")
				}
			} else if fmt.Sprint(before) != fmt.Sprint(after) {
				t.Fatal("revoked token changed callback")
			}
			afterAudits, e := f.db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE kind IN('admin_callback_bind','admin_callback_update')`)
			if e != nil || fmt.Sprint(audits) != fmt.Sprint(afterAudits) {
				t.Fatal("rejected mutation audit was published", afterAudits, e)
			}
		})
	}
}
func TestAdminCallbackMutationAuditFailureRollsBackHTTP(t *testing.T) {
	for _, method := range []string{"POST", "PUT", "DELETE"} {
		t.Run(method, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			probe := newJSONProbe(t)
			defer probe.Close()
			body := func(path string) string {
				return `{"robotId":"synthetic-atomic","type":11,"callBackUrl":"` + probe.URL + path + `"}`
			}
			if status, _ := f.call(t, "POST", "/api/v1/admin/callbacks", body("/a"), true); status != 200 {
				t.Fatal(status)
			}
			before, e := f.db.QueryDump(ctx, `SELECT callback_url,updated_ms FROM openapi_callbacks WHERE robot_id='synthetic-atomic'`)
			if e != nil {
				t.Fatal(e)
			}
			if _, e = f.db.Exec(ctx, `CREATE TRIGGER callback_audit_abort BEFORE INSERT ON audit_log WHEN NEW.kind IN ('admin_callback_bind','admin_callback_update','admin_callback_delete') BEGIN SELECT RAISE(ABORT,'synthetic audit failure'); END`); e != nil {
				t.Fatal(e)
			}
			path := "/api/v1/admin/callbacks"
			if method == "DELETE" {
				path += "?robotId=synthetic-atomic&type=11"
			}
			status, _ := f.call(t, method, path, body("/b"), true)
			if status != 500 {
				t.Fatal("audit failure reported success", status)
			}
			after, e := f.db.QueryDump(ctx, `SELECT callback_url,updated_ms FROM openapi_callbacks WHERE robot_id='synthetic-atomic'`)
			if e != nil || fmt.Sprint(before) != fmt.Sprint(after) {
				t.Fatal("mutation survived failed audit", after, e)
			}
		})
	}
}
