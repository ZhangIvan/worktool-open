package admin

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"crypto/sha256"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

func TestControlledLifecycleHTTPNoSocket(t *testing.T) {
	old := "wt_admin_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	next := "wt_admin_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
	p := filepath.Join(t.TempDir(), "synthetic.db")
	if e := sqlite.BootstrapControlledAdminLifecycle(context.Background(), p, fmt.Sprintf("%x", sha256.Sum256([]byte(old)))); e != nil {
		t.Fatal(e)
	}
	db, e := sqlite.OpenControlledAdminLifecycle(context.Background(), p)
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	h := NewControlledLifecycleHandler(db)
	call := func(method, path, raw, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("Authorization", "Bearer "+raw)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if strings.Contains(w.Body.String(), old) || strings.Contains(w.Body.String(), next) {
			t.Fatal("credential leaked")
		}
		if w.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("cacheable")
		}
		return w
	}
	for _, body := range []string{`null`, `[]`, `{"successor":null}`, `{"successor":123}`, `{"successor":true}`, `{}`, `{"successor":"short"}`, `{"successor":"` + next + `","extra":true}`, `{"successor":"` + next + `"} {}`} {
		if w := call("POST", "/api/v1/admin/credentials/rotate", old, body); w.Code != 400 {
			t.Fatal(w.Code, w.Body.String())
		}
	}
	if w := call("GET", "/api/v1/admin/credentials/capabilities", old, ""); w.Code != 200 {
		t.Fatal(w.Code)
	}
	if w := call("POST", "/api/v1/admin/credentials/rotate", old, `{"successor":"`+next+`"}`); w.Code != http.StatusNoContent || w.Body.Len() != 0 {
		t.Fatal(w.Code, w.Body.String())
	}
	if w := call("GET", "/api/v1/admin/credentials/capabilities", old, ""); w.Code != 401 {
		t.Fatal(w.Code)
	}
	if w := call("GET", "/api/v1/admin/credentials/capabilities", next, ""); w.Code != 200 {
		t.Fatal(w.Code)
	}
	if w := call("POST", "/api/v1/admin/credentials/rotate", next, `{"successor":"`+old+`"}`); w.Code != 409 {
		t.Fatal(w.Code)
	}
}

func TestControlledLifecycleRejectDuplicateSuccessor(t *testing.T) {
	old := "wt_admin_" + strings.Repeat("a", 64)
	next := "wt_admin_" + strings.Repeat("b", 64)
	other := "wt_admin_" + strings.Repeat("c", 64)
	for _, second := range []string{next, other} {
		t.Run(second[len(second)-1:], func(t *testing.T) {
			p := filepath.Join(t.TempDir(), "synthetic-duplicates.db")
			if e := sqlite.BootstrapControlledAdminLifecycle(context.Background(), p, fmt.Sprintf("%x", sha256.Sum256([]byte(old)))); e != nil {
				t.Fatal(e)
			}
			db, e := sqlite.OpenControlledAdminLifecycle(context.Background(), p)
			if e != nil {
				t.Fatal(e)
			}
			defer db.Close()
			req := httptest.NewRequest("POST", "/api/v1/admin/credentials/rotate", strings.NewReader(`{"successor":"`+next+`","successor":"`+second+`"}`))
			req.Header.Set("Authorization", "Bearer "+old)
			out := httptest.NewRecorder()
			NewControlledLifecycleHandler(db).ServeHTTP(out, req)
			if out.Code != 400 {
				t.Errorf("duplicate successor accepted: %d", out.Code)
			}
			if e = db.AuthenticateAdmin(context.Background(), old); e != nil {
				t.Error("old authority changed")
			}
			if e = db.AuthenticateAdmin(context.Background(), second); e == nil {
				t.Error("duplicate successor acquired authority")
			}
		})
	}
}
