package admin

import (
	"errors"
	"net/http"
	"strings"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

// NewControlledRegistryHandler exposes only the guarded registry routes. It does
// not construct Server or inject legacy authentication context. Each operation
// reauthenticates the original Bearer inside the store's locked transaction.
func NewControlledRegistryHandler(db *sqlite.ControlledAdminRegistry) http.Handler {
	c := &controlledRegistryHTTP{db: db}
	mux := http.NewServeMux()
	registerControlledUI(mux)
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, 200, map[string]string{"status": "ok", "mode": "controlled-admin-registry"})
	})
	mux.HandleFunc("GET /api/v1/admin/robots", c.registry)
	mux.HandleFunc("POST /api/v1/admin/robots", c.registry)
	mux.HandleFunc("POST /api/v1/admin/robots/{robotId}/binding", c.binding)
	mux.HandleFunc("DELETE /api/v1/admin/robots/{robotId}/binding", c.binding)
	mux.HandleFunc("GET /api/v1/admin/devices", c.devices)
	return withCSP(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		mux.ServeHTTP(w, r)
	}))
}

type controlledRegistryHTTP struct {
	db *sqlite.ControlledAdminRegistry
}

func (c *controlledRegistryHTTP) authenticate(w http.ResponseWriter, r *http.Request) (string, bool) {
	values := r.Header.Values("Authorization")
	if len(values) != 1 {
		controlledRegistryError(w, sqlite.ErrAdminMutationUnauthorized)
		return "", false
	}
	raw, ok := strings.CutPrefix(values[0], "Bearer ")
	if !ok || raw == "" || len(raw) > 4096 || strings.ContainsAny(raw, " \t\r\n,") {
		controlledRegistryError(w, sqlite.ErrAdminMutationUnauthorized)
		return "", false
	}
	if err := c.db.AuthenticateAdmin(r.Context(), raw); err != nil {
		controlledRegistryError(w, err)
		return "", false
	}
	return raw, true
}

func controlledRegistryError(w http.ResponseWriter, err error) {
	status, code := 0, ""
	switch {
	case errors.Is(err, sqlite.ErrBindingPreconditionRequired):
		status, code = 428, "ROBOT_BINDING_PRECONDITION_REQUIRED"
	case errors.Is(err, sqlite.ErrBindingPreconditionInvalid):
		status, code = 400, "ROBOT_BINDING_PRECONDITION_INVALID"
	case errors.Is(err, sqlite.ErrBindingStale):
		status, code = 409, "ROBOT_BINDING_STALE"
	}
	if status != 0 {
		(&adminError{status, code, "Read the current robot binding and supply its device and revision. No binding change was committed by this request."}).write(w)
		return
	}
	writeRegistryError(w, err)
}

func (c *controlledRegistryHTTP) registry(w http.ResponseWriter, r *http.Request) {
	raw, ok := c.authenticate(w, r)
	if !ok {
		return
	}
	if r.Method == http.MethodGet {
		items, err := c.db.List(r.Context(), raw)
		if err != nil {
			controlledRegistryError(w, err)
			return
		}
		writeJSON(w, 200, map[string]any{"enabled": true, "bindingContract": "audit-cas-v1", "robots": items, "count": len(items)})
		return
	}
	var req struct {
		RobotID string `json:"robotId"`
	}
	if err := registryBody(w, r, &req); err != nil {
		controlledRegistryError(w, err)
		return
	}
	now := time.Now().UTC()
	if err := c.db.Register(r.Context(), raw, req.RobotID, now); err != nil {
		controlledRegistryError(w, err)
		return
	}
	writeJSON(w, 201, sqlite.RegisteredRobotCandidate{RobotID: req.RobotID, CreatedMs: now.UnixMilli()})
}

func (c *controlledRegistryHTTP) binding(w http.ResponseWriter, r *http.Request) {
	raw, ok := c.authenticate(w, r)
	if !ok {
		return
	}
	unbind := r.Method == http.MethodDelete
	device, expected, err := controlledBindingBody(w, r, unbind)
	if err != nil {
		controlledRegistryError(w, err)
		return
	}
	result, err := c.db.Bind(r.Context(), raw, r.PathValue("robotId"), device, unbind, time.Now().UTC(), expected)
	if err != nil {
		controlledRegistryError(w, err)
		return
	}
	writeJSON(w, 200, result)
}

func (c *controlledRegistryHTTP) devices(w http.ResponseWriter, r *http.Request) {
	raw, ok := c.authenticate(w, r)
	if !ok {
		return
	}
	items, err := c.db.Devices(r.Context(), raw)
	if err != nil {
		controlledRegistryError(w, err)
		return
	}
	// This process has no device gateway; no connected session is claimed.
	type deviceProjection struct {
		sqlite.ControlledDevice
		Online bool `json:"online"`
	}
	devices := make([]deviceProjection, 0, len(items))
	for _, item := range items {
		devices = append(devices, deviceProjection{ControlledDevice: item})
	}
	writeJSON(w, 200, map[string]any{"devices": devices, "count": len(devices)})
}
