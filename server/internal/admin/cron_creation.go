package admin

import (
	"errors"
	"net/http"

	"cn.worktool.open/server/internal/store/sqlite"
)

// Lookup needs no request body. A missing receipt is NOT evidence that a prior
// POST failed to commit. Capabilities supplies time, not a stable user identity.
func (s *Server) handleCronCreation(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	admin := s.requireAdmin(w, r)
	if admin == nil {
		return
	}
	if r.URL.Query().Get("capabilities") == "1" {
		now, err := s.db.AuthorizedCronCreationTime(r.Context(), admin.TokenHash, s.now)
		if err != nil {
			if !s.writeCronCreationError(w, err) {
				s.writeAdminMutationError(w, err)
			}
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"protocolVersion": 1, "serverTimeMs": now, "windowMs": sqlite.CronCreationWindowMS})
		return
	}
	result, err := s.db.LookupAuthorizedCronCreation(r.Context(), admin.TokenHash, r.URL.Query().Get("idempotencyKey"), s.now)
	if err != nil {
		if !s.writeCronCreationError(w, err) {
			s.writeAdminMutationError(w, err)
		}
		return
	}
	s.writeCronCreation(w, r, http.StatusOK, result)
}

func (s *Server) writeCronCreation(w http.ResponseWriter, r *http.Request, status int, result sqlite.CronCreationResult) {
	var row *adminCronJobRow
	state := "deleted"
	if result.Job != nil {
		value := s.cronJobRow(r.Context(), *result.Job)
		row = &value
		state = "disabled"
		if value.Enabled {
			state = "enabled"
		}
	}
	writeJSON(w, status, map[string]any{
		"creation": map[string]any{"idempotencyKey": result.Receipt.Key, "jobId": result.Receipt.JobID, "createdAtMs": result.Receipt.CreatedMS, "expiresAtMs": result.Receipt.ExpiresMS, "replayed": result.Replayed, "expired": result.Expired},
		"current":  map[string]any{"state": state, "job": row}, "serverTimeMs": result.ServerTimeMS,
	})
}

func (s *Server) writeCronCreationError(w http.ResponseWriter, err error) bool {
	status, code, message := 0, "", ""
	switch {
	case errors.Is(err, sqlite.ErrCronCreationKeyInvalid):
		status, code, message = http.StatusBadRequest, "CRON_CREATION_KEY_INVALID", "创建意图标识无效；不会回退为无标识创建"
	case errors.Is(err, sqlite.ErrCronCreationTime):
		status, code, message = http.StatusConflict, "CRON_CREATION_TIME_UNTRUSTED", "时间证据不可信；请保留原创建意图并核查，勿更换标识重试"
	case errors.Is(err, sqlite.ErrCronCreationExpired):
		status, code, message = http.StatusConflict, "CRON_CREATION_EXPIRED", "创建意图已过期；仅可查询历史回执，不会重新创建或启用"
	case errors.Is(err, sqlite.ErrCronCreationOwner):
		status, code, message = http.StatusForbidden, "CRON_CREATION_OWNER_MISMATCH", "无法确认原认证凭据归属；不会以当前身份重新创建"
	case errors.Is(err, sqlite.ErrCronCreationConflict):
		status, code, message = http.StatusConflict, "IDEMPOTENCY_CONFLICT", "同一创建意图的参数已变化；未创建新计划"
	case errors.Is(err, sqlite.ErrCronCreationUnresolved):
		status, code, message = http.StatusNotFound, "CRON_CREATION_UNRESOLVED", "未找到当前凭据可确认的创建回执；结果仍未知，不能据此重新创建"
	default:
		return false
	}
	(&adminError{status, code, message}).write(w)
	return true
}
