package admin

import (
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"

	"cn.worktool.open/server/internal/store/sqlite"
)

// These routes use the existing global administrator role. They do not claim
// per-person or tenant isolation. No production engine is opened here.
func (s *Server) requireQueryRetention(w http.ResponseWriter, r *http.Request) bool {
	if s.requireAdmin(w, r) == nil {
		return false
	}
	w.Header().Set("Cache-Control", "no-store")
	if s.queryRetention == nil {
		(&adminError{503, "QUERY_RETENTION_DISABLED", "Synthetic query retention candidate is not enabled"}).write(w)
		return false
	}
	return true
}

func (s *Server) handleQueryRetentionSettings(w http.ResponseWriter, r *http.Request) {
	if !s.requireQueryRetention(w, r) {
		return
	}
	ctx := r.Context()
	if r.Method == http.MethodGet {
		cfg, err := s.queryRetention.Config(ctx)
		if err != nil {
			s.storeError(w, err)
			return
		}
		writeJSON(w, 200, cfg)
		return
	}
	var req struct {
		Mode            string `json:"mode"`
		ExpectedVersion int64  `json:"expectedVersion"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil || (req.Mode != "A" && req.Mode != "B") || req.ExpectedVersion < 1 {
		(&adminError{400, "INVALID_BODY", "mode must be A or B; expectedVersion is required"}).write(w)
		return
	}
	if dec.Decode(&struct{}{}) != io.EOF {
		(&adminError{400, "INVALID_BODY", "Exactly one JSON object is required"}).write(w)
		return
	}
	tx, err := s.db.Tx(ctx)
	if err != nil {
		s.storeError(w, err)
		return
	}
	defer tx.Rollback()
	cfg, err := s.queryRetention.ConfigTx(ctx, tx)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if cfg.Version != req.ExpectedVersion {
		(&adminError{409, "CONFIG_CHANGED", "Reload the current configuration before saving"}).write(w)
		return
	}
	if err = s.queryRetention.SetConfigTx(ctx, tx, req.ExpectedVersion, req.Mode, cfg.Enabled, "admin", s.now().UTC()); err != nil {
		if errors.Is(err, sqlite.ErrQueryRetentionVersion) {
			(&adminError{409, "CONFIG_NOT_APPLIED", "Configuration was not applied; reload before retrying"}).write(w)
		} else {
			s.storeError(w, err)
		}
		return
	}
	if err = tx.Commit(); err != nil {
		s.queryRetention.MarkCommitUncertain()
		s.storeError(w, err)
		return
	}
	cfg, err = s.queryRetention.Config(ctx)
	if err != nil {
		s.storeError(w, err)
		return
	}
	writeJSON(w, 200, cfg)
}

func (s *Server) handleQueryRetentionRecord(w http.ResponseWriter, r *http.Request) {
	if !s.requireQueryRetention(w, r) {
		return
	}
	ctx := r.Context()
	id, target := r.PathValue("commandId"), strings.TrimSpace(r.URL.Query().Get("target"))
	if id == "" || len(id) > 256 || target == "" || len(target) > 256 {
		(&adminError{400, "INVALID_QUERY", "commandId and target are required"}).write(w)
		return
	}
	cmd, found, err := s.db.GetCommand(ctx, id)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !found || cmd.Target != target {
		(&adminError{404, "NOT_FOUND", "No result for this command and target"}).write(w)
		return
	}
	includeBody := strings.HasSuffix(r.URL.Path, "/body")
	record, err := s.queryRetention.Record(ctx, target, id, s.now().UTC(), includeBody)
	if errors.Is(err, sql.ErrNoRows) {
		writeJSON(w, 200, map[string]any{"commandId": id, "target": target, "dataState": "not_retained", "deliveryState": "not_queued"})
		return
	}
	if err != nil {
		s.storeError(w, err)
		return
	}
	writeJSON(w, 200, record)
}

// The legacy callback writer preserves the separate retention mode and writes
// its gate, pending suppression, legacy settings and audit in one transaction.
func (s *Server) saveQueryRetentionEventSwitches(w http.ResponseWriter, r *http.Request, event, image *bool) {
	ctx := r.Context()
	tx, err := s.db.Tx(ctx)
	if err != nil {
		s.storeError(w, err)
		return
	}
	defer tx.Rollback()
	cfg := adminEventCallbackSwitches{PushEventCallback: true}
	var raw string
	err = tx.QueryRowContext(ctx, `SELECT value FROM admin_settings WHERE key=?`, settingsKeyEventCallbacks).Scan(&raw)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		s.storeError(w, err)
		return
	}
	if err == nil {
		if err = json.Unmarshal([]byte(raw), &cfg); err != nil {
			s.storeError(w, err)
			return
		}
	}
	if event != nil {
		cfg.PushEventCallback = *event
	}
	if image != nil {
		cfg.PushImage = *image
	}
	now := s.now().UTC()
	if err = s.queryRetention.SetEnabledTx(ctx, tx, cfg.PushEventCallback, "admin", now); err != nil {
		s.storeError(w, err)
		return
	}
	encoded, err := json.Marshal(cfg)
	if err != nil {
		s.storeError(w, err)
		return
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO admin_settings(key,value,updated_ms) VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_ms=excluded.updated_ms`, settingsKeyEventCallbacks, string(encoded), now.UnixMilli())
	if err != nil {
		s.storeError(w, err)
		return
	}
	if err = s.db.InsertAudit(ctx, tx, "admin_settings_event_callbacks", "", string(encoded), now); err != nil {
		s.storeError(w, err)
		return
	}
	if err = tx.Commit(); err != nil {
		s.queryRetention.MarkCommitUncertain()
		s.storeError(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"pushEventCallback": cfg.PushEventCallback, "pushImage": cfg.PushImage, "source": "persisted"})
}
