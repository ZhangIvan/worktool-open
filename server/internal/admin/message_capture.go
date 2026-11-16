package admin

import (
	"bytes"
	"cn.worktool.open/server/internal/store/sqlite"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strconv"
	"strings"
)

func (s *Server) handleCaptureRead(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	target := strings.TrimSpace(r.URL.Query().Get("target"))
	event := r.PathValue("eventId")
	if target == "" || len(target) > 256 || len(event) > 256 {
		(&adminError{400, "INVALID_QUERY", "target is required"}).write(w)
		return
	}
	offset, limit := 0, 50
	var e error
	if raw := r.URL.Query().Get("offset"); raw != "" {
		offset, e = strconv.Atoi(raw)
		if e != nil || offset < 0 {
			(&adminError{400, "INVALID_QUERY", "Invalid offset"}).write(w)
			return
		}
	}
	if raw := r.URL.Query().Get("limit"); raw != "" {
		limit, e = strconv.Atoi(raw)
		if e != nil || limit < 1 || limit > 100 {
			(&adminError{400, "INVALID_QUERY", "Invalid limit"}).write(w)
			return
		}
	}
	if s.queryRetention == nil {
		if event != "" {
			(&adminError{404, "NOT_FOUND", "Observation unavailable"}).write(w)
			return
		}
		writeJSON(w, 200, sqlite.CapturePage{Target: target, PolicyState: "disabled", Semantics: "visible_incoming_text_not_new_message", Items: []sqlite.CaptureObservation{}})
		return
	}
	page, e := s.queryRetention.CaptureObservations(r.Context(), target, event, offset, limit, s.now().UTC())
	if e != nil {
		s.storeError(w, e)
		return
	}
	if event != "" {
		if len(page.Items) != 1 {
			(&adminError{404, "NOT_FOUND", "Observation unavailable"}).write(w)
			return
		}
		writeJSON(w, 200, page.Items[0])
		return
	}
	writeJSON(w, 200, page)
}
func (s *Server) handleCaptureGrantContext(w http.ResponseWriter, r *http.Request) {
	if !s.requireQueryRetention(w, r) {
		return
	}
	target := r.URL.Query().Get("target")
	if target == "" || len(target) > 256 {
		(&adminError{400, "INVALID_QUERY", "target required"}).write(w)
		return
	}
	v, e := s.queryRetention.CaptureApprovalContext(r.Context(), target, s.now().UTC())
	if e != nil {
		(&adminError{409, "CAPTURE_APPROVAL_UNAVAILABLE", "Current trusted owner and registered type11 receiver required"}).write(w)
		return
	}
	writeJSON(w, 200, v)
}
func (s *Server) handleCaptureGrantCreate(w http.ResponseWriter, r *http.Request) {
	if !s.requireQueryRetention(w, r) {
		return
	}
	raw, e := io.ReadAll(http.MaxBytesReader(w, r.Body, 8192))
	if e != nil || sqlite.Validate514RawReceiptJSON(raw) != nil {
		(&adminError{400, "INVALID_APPROVAL", "Unique scoped approval fields required"}).write(w)
		return
	}
	var req sqlite.CaptureGrantRequest
	d := json.NewDecoder(bytes.NewReader(raw))
	d.DisallowUnknownFields()
	if d.Decode(&req) != nil || d.Decode(&struct{}{}) != io.EOF {
		(&adminError{400, "INVALID_APPROVAL", "One explicit scoped approval required"}).write(w)
		return
	}
	if req.CaptureMode != "" {
		// The optional new field is explicit and case-sensitive even though
		// the existing Go struct decoder accepts case aliases.
		var fields map[string]json.RawMessage
		if json.Unmarshal(raw, &fields) != nil || fields["captureMode"] == nil {
			(&adminError{400, "INVALID_APPROVAL", "Canonical captureMode field required"}).write(w)
			return
		}
		for key := range fields {
			if key != "captureMode" && strings.EqualFold(key, "captureMode") {
				(&adminError{400, "INVALID_APPROVAL", "Canonical captureMode field required"}).write(w)
				return
			}
		}
	}
	id, e := s.queryRetention.CreateCaptureGrant(r.Context(), req, "authenticated-admin", s.now().UTC())
	if e != nil {
		status := 409
		if errors.Is(e, sqlite.ErrCaptureDisabled) {
			status = 503
		}
		(&adminError{status, "CAPTURE_APPROVAL_REJECTED", "Approval not applied; verify policy, current identity and receiver"}).write(w)
		return
	}
	out := map[string]any{"grantId": id, "target": req.Target, "validUntil": req.ValidUntil, "policy": sqlite.CapturePolicy, "scopeKind": "display_title_class", "allowSameTitleRooms": true, "allowVisibleSnapshots": true}
	if req.CaptureMode == sqlite.CaptureSingleSnapshot {
		out["captureMode"] = sqlite.CaptureSingleSnapshot
		out["budgetSpent"] = false
	}
	writeJSON(w, 201, out)
}
func (s *Server) handleCaptureGrantRevoke(w http.ResponseWriter, r *http.Request) {
	if !s.requireQueryRetention(w, r) {
		return
	}
	id := r.PathValue("grantId")
	if len(id) != 32 {
		(&adminError{400, "INVALID_GRANT", "Invalid grant id"}).write(w)
		return
	}
	if e := s.queryRetention.RevokeCaptureGrant(r.Context(), id, s.now().UTC()); e != nil {
		(&adminError{409, "REVOKE_NOT_APPLIED", "Verify grant and policy status"}).write(w)
		return
	}
	writeJSON(w, 200, map[string]any{"grantId": id, "revoked": true})
}
func (s *Server) handleCaptureGrants(w http.ResponseWriter, r *http.Request) {
	if !s.requireQueryRetention(w, r) {
		return
	}
	target := r.URL.Query().Get("target")
	if target == "" || len(target) > 256 {
		(&adminError{400, "INVALID_QUERY", "target required"}).write(w)
		return
	}
	rows, e := s.queryRetention.CaptureGrants(r.Context(), target, s.now().UTC())
	if e != nil {
		s.storeError(w, e)
		return
	}
	writeJSON(w, 200, map[string]any{"target": target, "items": rows})
}
