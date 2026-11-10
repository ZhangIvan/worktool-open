package admin

import (
	"database/sql"
	"errors"
	"net/http"
	"strconv"
	"strings"
)

func (s *Server) handleMultiQueryItems(w http.ResponseWriter, r *http.Request) {
	if !s.requireQueryRetention(w, r) {
		return
	}
	id, target := r.PathValue("commandId"), strings.TrimSpace(r.URL.Query().Get("target"))
	if id == "" || len(id) > 256 || target == "" || len(target) > 256 {
		(&adminError{400, "INVALID_QUERY", "commandId and target required"}).write(w)
		return
	}
	cmd, found, e := s.db.GetCommand(r.Context(), id)
	if e != nil {
		s.storeError(w, e)
		return
	}
	if !found || cmd.Target != target || cmd.CommandType != 508 {
		(&adminError{404, "NOT_FOUND", "No matching multi-result command"}).write(w)
		return
	}
	offset, limit := 0, 50
	var index *int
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
	if raw := r.PathValue("itemIndex"); raw != "" {
		v, err := strconv.Atoi(raw)
		if err != nil || v < 0 || v >= 10000 {
			(&adminError{400, "INVALID_QUERY", "Invalid item index"}).write(w)
			return
		}
		index = &v
	}
	page, e := s.queryRetention.MultiItems(r.Context(), target, id, offset, limit, index, s.now().UTC())
	if errors.Is(e, sql.ErrNoRows) {
		(&adminError{404, "NOT_FOUND", "No retained multi-result metadata"}).write(w)
		return
	}
	if e != nil {
		s.storeError(w, e)
		return
	}
	if index == nil {
		writeJSON(w, 200, page)
		return
	}
	if len(page.Items) != 1 {
		(&adminError{404, "NOT_FOUND", "No item at that ordinal"}).write(w)
		return
	}
	v := page.Items[0]
	out := map[string]any{"commandId": id, "target": target, "type": 508, "queryResultVersion": 1, "resultItemIndex": v.Index, "dataState": v.DataState, "deliveryState": v.DeliveryState, "itemOutcome": v.Outcome, "bodyAvailable": v.BodyAvailable, "bodyBytes": v.BodyBytes, "firstAdmit": v.FirstAdmit, "bodyExpires": v.BodyExpires}
	if len(v.Body) > 0 {
		out["body"] = v.Body
	}
	writeJSON(w, 200, out)
}
