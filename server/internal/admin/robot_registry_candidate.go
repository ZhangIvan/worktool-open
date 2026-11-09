package admin

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"encoding/json"
	"errors"
	"io"
	"net/http"
)

func (s *Server) registryError(w http.ResponseWriter, err error) {
	writeRegistryError(w, err)
}

// Both assemblies share the existing fixed HTTP error contract, not auth state.
func writeRegistryError(w http.ResponseWriter, err error) {
	status, code := http.StatusInternalServerError, "ROBOT_REGISTRY_UNAVAILABLE"
	switch {
	case errors.Is(err, sqlite.ErrRobotRegistryDisabled):
		status, code = 409, "ROBOT_REGISTRY_DISABLED"
	case errors.Is(err, sqlite.ErrRobotRegistryInput):
		status, code = 400, "INVALID_ROBOT_REGISTRY_INPUT"
	case errors.Is(err, sqlite.ErrRobotNotRegistered):
		status, code = 404, "ROBOT_NOT_REGISTERED"
	case errors.Is(err, sqlite.ErrNotFound):
		status, code = 404, "DEVICE_NOT_FOUND"
	case errors.Is(err, sqlite.ErrRobotAlreadyRegistered):
		status, code = 409, "ROBOT_ALREADY_REGISTERED"
	case errors.Is(err, sqlite.ErrRobotBindingConflict):
		status, code = 409, "ROBOT_BINDING_CONFLICT"
	case errors.Is(err, sqlite.ErrRobotBindingBlocked):
		status, code = 409, "ROBOT_BINDING_BLOCKED"
	case errors.Is(err, sqlite.ErrAdminMutationUnauthorized):
		status, code = 401, "INVALID_TOKEN"
	}
	(&adminError{status, code, "Robot registry operation could not be completed safely."}).write(w)
}
func registryBody(w http.ResponseWriter, r *http.Request, v any) error {
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096))
	d.DisallowUnknownFields()
	if e := d.Decode(v); e != nil {
		return sqlite.ErrRobotRegistryInput
	}
	var extra any
	if e := d.Decode(&extra); e != io.EOF {
		return sqlite.ErrRobotRegistryInput
	}
	return nil
}
func (s *Server) handleRobotRegistry(w http.ResponseWriter, r *http.Request) {
	auth := s.requireAdmin(w, r)
	if auth == nil {
		return
	}
	if !s.db.ImmutableRobotOwnershipEnabled() {
		s.registryError(w, sqlite.ErrRobotRegistryDisabled)
		return
	}
	if r.Method == http.MethodGet {
		items, e := s.db.ListRegisteredRobotsCandidate(r.Context(), auth.TokenHash)
		if e != nil {
			s.registryError(w, e)
			return
		}
		writeJSON(w, 200, map[string]any{"enabled": true, "robots": items, "count": len(items)})
		return
	}
	var req struct {
		RobotID string `json:"robotId"`
	}
	if e := registryBody(w, r, &req); e != nil {
		s.registryError(w, e)
		return
	}
	now := s.now().UTC()
	if e := s.db.RegisterRobotCandidate(r.Context(), auth.TokenHash, req.RobotID, now); e != nil {
		s.registryError(w, e)
		return
	}
	writeJSON(w, 201, sqlite.RegisteredRobotCandidate{RobotID: req.RobotID, CreatedMs: now.UnixMilli()})
}
func (s *Server) handleRobotBinding(w http.ResponseWriter, r *http.Request) {
	auth := s.requireAdmin(w, r)
	if auth == nil {
		return
	}
	if !s.db.ImmutableRobotOwnershipEnabled() {
		s.registryError(w, sqlite.ErrRobotRegistryDisabled)
		return
	}
	var req struct {
		DeviceID string `json:"deviceId"`
	}
	unbind := r.Method == http.MethodDelete
	if !unbind {
		if e := registryBody(w, r, &req); e != nil {
			s.registryError(w, e)
			return
		}
	}
	robot := r.PathValue("robotId")
	if !sqlite.ValidRegistryID(robot) {
		s.registryError(w, sqlite.ErrRobotRegistryInput)
		return
	}
	changed, e := s.db.ChangeRobotBindingCandidate(r.Context(), auth.TokenHash, robot, req.DeviceID, unbind, s.now().UTC())
	if e != nil {
		s.registryError(w, e)
		return
	}
	writeJSON(w, 200, map[string]any{"robotId": robot, "deviceId": req.DeviceID, "changed": changed})
}
