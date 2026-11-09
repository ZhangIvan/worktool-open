package admin

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"encoding/json"
	"io"
	"net/http"
	"time"
)

// NewControlledLifecycleHandler must be assembled only with the strict 6003
// opener. Existing 6002 assembly has no lifecycle routes or token write grants.
func NewControlledLifecycleHandler(db *sqlite.ControlledAdminRegistry) http.Handler {
	c := &controlledRegistryHTTP{db: db}
	mux := http.NewServeMux()
	registerControlledLifecycleUI(mux)
	mux.Handle("/", NewControlledRegistryHandler(db))
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, 200, map[string]any{"status": "ok", "mode": "controlled-admin-lifecycle", "profile": sqlite.ControlledAdminLifecycleVersion})
	})
	mux.HandleFunc("GET /api/v1/admin/credentials/capabilities", func(w http.ResponseWriter, r *http.Request) {
		if _, ok := c.authenticate(w, r); !ok {
			return
		}
		writeJSON(w, 200, map[string]any{"rotation": true, "profile": sqlite.ControlledAdminLifecycleVersion})
	})
	mux.HandleFunc("POST /api/v1/admin/credentials/rotate", func(w http.ResponseWriter, r *http.Request) {
		raw, ok := c.authenticate(w, r)
		if !ok {
			return
		}
		// Do not echo, log, store, or return this caller-held raw successor.
		successor, e := lifecycleSuccessorBody(w, r)
		if e != nil {
			lifecycleHTTPError(w, sqlite.ErrAdminLifecycleInput)
			return
		}
		e = db.RotateAdminCredential(r.Context(), raw, successor, time.Now().UTC())
		successor = ""
		if e != nil {
			lifecycleHTTPError(w, e)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})
	return withCSP(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		mux.ServeHTTP(w, r)
	}))
}
func lifecycleHTTPError(w http.ResponseWriter, e error) {
	status, code, message := 503, "ADMIN_CREDENTIAL_OUTCOME_UNCONFIRMED", "Authenticate successor then predecessor to inspect the outcome. Do not blindly retry or reset."
	switch e {
	case sqlite.ErrAdminMutationUnauthorized:
		status, code, message = 401, "INVALID_TOKEN", "Admin credential is not active."
	case sqlite.ErrAdminLifecycleInput:
		status, code, message = 400, "INVALID_SUCCESSOR", "Supply a distinct, already-held successor credential in the form wt_admin_ followed by 64 lowercase hexadecimal characters."
	case sqlite.ErrAdminLifecycleConflict:
		status, code, message = 409, "SUCCESSOR_ALREADY_USED", "This successor has already been used."
	}
	(&adminError{status, code, message}).write(w)
}

// Exactly one member, including decoded key names: duplicate or escaped duplicate
// keys must never choose authority using last-key-wins decoder behavior.
func lifecycleSuccessorBody(w http.ResponseWriter, r *http.Request) (string, error) {
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192))
	start, e := d.Token()
	if e != nil || start != json.Delim('{') {
		return "", sqlite.ErrAdminLifecycleInput
	}
	key, e := d.Token()
	if e != nil || key != "successor" {
		return "", sqlite.ErrAdminLifecycleInput
	}
	value, e := d.Token()
	raw, ok := value.(string)
	if e != nil || !ok {
		return "", sqlite.ErrAdminLifecycleInput
	}
	end, e := d.Token()
	if e != nil || end != json.Delim('}') {
		return "", sqlite.ErrAdminLifecycleInput
	}
	if _, e = d.Token(); e != io.EOF {
		return "", sqlite.ErrAdminLifecycleInput
	}
	return raw, nil
}
