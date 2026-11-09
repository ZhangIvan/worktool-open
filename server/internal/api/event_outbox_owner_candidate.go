package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"encoding/json"
	"net/http"
)

type eventCallbackBatchKey struct{}
type eventCallbackBatch struct {
	validated bool
	deviceID  string
	callbacks []sqlite.EventCallbackCandidate
}

// Already authenticated/admitted passive events only. No route or gateway auth
// bypass is registered. Gateway integration remains NOT_RUN.
func (s *Server) HandleAdmittedEventCandidate(ctx context.Context, deviceID, eventID, digest, commandID string, list json.RawMessage) (bool, bool, error) {
	if !s.DB.ImmutableRobotOwnershipEnabled() || commandID != "" {
		return false, false, sqlite.ErrEventProvenanceCandidate
	}
	items, err := (&wire.Envelope{List: list}).ListItems()
	if err != nil {
		return false, false, err
	}
	if len(items) == 0 {
		return false, false, sqlite.ErrEventProvenanceCandidate
	}
	batch := &eventCallbackBatch{deviceID: deviceID}
	ctx = context.WithValue(ctx, eventCallbackBatchKey{}, batch)
	for _, item := range items {
		typ := wire.ListItemType(item)
		if typ < 101 || typ > 105 {
			return false, false, sqlite.ErrEventProvenanceCandidate
		}
		batch.validated = false
		if _, err := s.HandleDeviceEvent(ctx, deviceID, item); err != nil {
			return false, false, err
		}
		if !batch.validated {
			return false, false, sqlite.ErrEventProvenanceCandidate
		}
	}
	return s.DB.AdmitEventCallbacksCandidate(ctx, deviceID, eventID, digest, s.Now().UTC(), batch.callbacks)
}
func (s *Server) handleImmutableEventHistory(w http.ResponseWriter, r *http.Request, robotID string) {
	ctx := r.Context()
	page, size := pageParams(r)
	list := []map[string]any{}
	total := 0
	tx, err := s.DB.Tx(ctx)
	if err != nil {
		writeOpenAPIErr(w, 500, 101001, err.Error())
		return
	}
	defer tx.Rollback()
	const join = ` FROM inbound_events e JOIN inbound_event_robot_owner_candidate p ON p.device_id=e.device_id AND p.event_id=e.event_id WHERE p.robot_id=?`
	if err = tx.QueryRowContext(ctx, `SELECT COUNT(*)`+join, robotID).Scan(&total); err != nil {
		writeOpenAPIErr(w, 500, 101001, err.Error())
		return
	}
	rows, err := tx.QueryContext(ctx, `SELECT e.event_id,e.payload_digest,e.at`+join+` ORDER BY e.at DESC,e.device_id,e.event_id LIMIT ? OFFSET ?`, robotID, size, (page-1)*size)
	if err != nil {
		writeOpenAPIErr(w, 500, 101001, err.Error())
		return
	}
	for rows.Next() {
		var id, digest string
		var at int64
		if err = rows.Scan(&id, &digest, &at); err != nil {
			rows.Close()
			writeOpenAPIErr(w, 500, 101001, err.Error())
			return
		}
		list = append(list, map[string]any{"eventId": id, "digest": digest, "createTime": at})
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		writeOpenAPIErr(w, 500, 101001, err.Error())
		return
	}
	writeOpenAPIData(w, http.StatusOK, openapiCodeSuccess, map[string]any{"deprecated": true, "note": "Event metadata only; message content is not retained.", "page": pageEnvelope(page, size, total, list)})
}
