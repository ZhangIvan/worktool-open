package admin

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// Direct asset-only handlers with nil stores. Never starts a server or invokes
// authentication, entropy, native console or a real credential issuer.
func TestControlledLifecycleUIAssetsNoSocket(t *testing.T) {
	h := NewControlledLifecycleHandler(nil)
	for _, path := range []string{"/admin/credentials/", "/admin/credentials/app.js", "/admin/credentials/app.css", "/admin/", "/admin/app.js"} {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest(http.MethodGet, path, nil))
		if w.Code != 200 || w.Header().Get("Cache-Control") != "no-store" || w.Header().Get("Content-Security-Policy") == "" {
			t.Fatalf("asset unavailable/protection missing: %s", path)
		}
		if path == "/admin/credentials/" && !strings.Contains(w.Body.String(), "/admin/") {
			t.Fatal("registry navigation missing")
		}
	}
	for _, path := range []string{"/admin/credentials/", "/admin/credentials/app.js"} {
		w := httptest.NewRecorder()
		NewControlledRegistryHandler(nil).ServeHTTP(w, httptest.NewRequest(http.MethodGet, path, nil))
		if w.Code != 404 {
			t.Fatal("6002 exposes lifecycle UI")
		}
	}
	for _, method := range []string{"HEAD", "POST"} {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest(method, "/admin/credentials/", nil))
		if method == "HEAD" && (w.Code != 200 || w.Body.Len() != 0) {
			t.Fatal("HEAD leaked body")
		}
		if method == "POST" && w.Code != 404 {
			t.Fatal("UI accepted method")
		}
	}
}
