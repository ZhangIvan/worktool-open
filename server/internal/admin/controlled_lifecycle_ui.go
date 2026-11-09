package admin

import (
	"embed"
	"net/http"
)

//go:embed controlled_lifecycle_assets/index.html controlled_lifecycle_assets/app.js controlled_lifecycle_assets/app.css
var controlledLifecycleUI embed.FS

// Only the explicit6003 handler registers these routes. The6002 registry page
// and its assets retain their original behavior and expose no rotation action.
func registerControlledLifecycleUI(mux *http.ServeMux) {
	for route, asset := range map[string]string{"/admin/credentials/": "index.html", "/admin/credentials/app.js": "app.js", "/admin/credentials/app.css": "app.css"} {
		mux.HandleFunc(route, func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path != route || (r.Method != "GET" && r.Method != "HEAD") {
				http.NotFound(w, r)
				return
			}
			w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
			w.Header().Set("Cache-Control", "no-store")
			w.Header().Set("X-Content-Type-Options", "nosniff")
			w.Header().Set("Referrer-Policy", "no-referrer")
			w.Header().Set("Content-Type", map[string]string{"index.html": "text/html; charset=utf-8", "app.js": "text/javascript; charset=utf-8", "app.css": "text/css; charset=utf-8"}[asset])
			body, err := controlledLifecycleUI.ReadFile("controlled_lifecycle_assets/" + asset)
			if err != nil {
				http.Error(w, "Asset unavailable", 500)
				return
			}
			if r.Method != "HEAD" {
				_, _ = w.Write(body)
			}
		})
	}
}
