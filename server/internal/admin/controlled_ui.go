package admin

import (
	"embed"
	"net/http"
)

// Only these assets are embedded, never tests or the legacy admin application.
//
//go:embed controlled_assets/index.html controlled_assets/app.js controlled_assets/app.css
var controlledUI embed.FS

func registerControlledUI(mux *http.ServeMux) {
	for route, asset := range map[string]string{"/admin/": "index.html", "/admin/app.js": "app.js", "/admin/app.css": "app.css"} {
		mux.HandleFunc(route, func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path != route || (r.Method != "GET" && r.Method != "HEAD") {
				http.NotFound(w, r)
				return
			}
			w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
			w.Header().Set("Cache-Control", "no-store")
			w.Header().Set("X-Content-Type-Options", "nosniff")
			w.Header().Set("Referrer-Policy", "no-referrer")
			contentType := map[string]string{"index.html": "text/html; charset=utf-8", "app.js": "text/javascript; charset=utf-8", "app.css": "text/css; charset=utf-8"}
			w.Header().Set("Content-Type", contentType[asset])
			body, err := controlledUI.ReadFile("controlled_assets/" + asset)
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
