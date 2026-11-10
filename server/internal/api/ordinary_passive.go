package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"time"
)

const passiveRouteField = "_passiveRouteV1"
const passiveReceipt = "ordinary-passive-v1"

var errPassiveAdmission = errors.New("ordinary passive provenance or receiver unavailable")

type passiveRoute struct {
	Owner sqlite.PairingOwner `json:"owner"`
	Route frozenSessionRoute  `json:"route"`
}
type passiveAdmissionKey struct{}
type passiveAdmission struct {
	tx     *sql.Tx
	route  passiveRoute
	config EventCallbackConfig
}

func passiveCallbackKind(kind string) bool {
	return kind == outboxKindEventCallback || kind == outboxKindImageCallback || kind == outboxKindMessagePush || kind == "report"
}

func (s *Server) passiveRouteTx(ctx context.Context, tx *sql.Tx, target string) (passiveRoute, error) {
	expected, ok := sqlite.PairingOwnerFromContext(ctx)
	if !ok || expected.DeviceID != target || expected.RobotID == "" {
		return passiveRoute{}, errPassiveAdmission
	}
	current, found, err := s.DB.CurrentPairingOwnerTx(ctx, tx, target)
	if err != nil {
		return passiveRoute{}, err
	}
	if !found || current != expected {
		return passiveRoute{}, errPassiveAdmission
	}
	route, err := readSessionRoute(tx.QueryRowContext(ctx, sessionRouteQuery, 11, target), target, 11)
	if err != nil {
		return passiveRoute{}, err
	}
	if route.Robot != expected.RobotID || route.URL == "" {
		return passiveRoute{}, errPassiveAdmission
	}
	return passiveRoute{Owner: expected, Route: route}, nil
}

// Only new authenticated passive socket2 frames enter this transaction. There is
// no replay/backfill of earlier unowned rows and no claim of client receipt ACK.
func (s *Server) HandleOrdinaryPassiveFrame(ctx context.Context, target, commandID, eventID, digest string, list json.RawMessage) (handled, dup, conflict bool, err error) {
	items, e := (&wire.Envelope{List: list}).ListItems()
	if e != nil {
		return false, false, false, e
	}
	passive := 0
	for _, item := range items {
		typ := passiveItemType(item)
		if typ == 101 {
			var shape map[string]json.RawMessage
			_ = json.Unmarshal(item, &shape)
			if _, nested := shape["messageList"]; nested {
				if len(items) != 1 || commandID != "" {
					return true, false, false, errPassiveAdmission
				}
				if s.QueryRetention == nil {
					return true, false, false, sqlite.ErrCaptureDisabled
				}
				dup, conflict, e := s.QueryRetention.AdmitCapture(ctx, target, eventID, item, s.Now().UTC())
				if e != nil && s.Log != nil {
					code := "INVALID_OR_UNAVAILABLE"
					switch {
					case errors.Is(e, sqlite.ErrCaptureDisabled):
						code = "DISABLED"
					case errors.Is(e, sqlite.ErrCaptureApproval):
						code = "SCOPE_APPROVAL_REQUIRED"
					case errors.Is(e, sqlite.ErrQueryRetentionFull):
						code = "CAPACITY_EXCEEDED"
					}
					s.Log.Printf("api/capture: rejected code=%s (no body logged)", code)
				}
				return true, dup, conflict, e
			}
			if _, nested := shape["subMessageList"]; nested {
				return true, false, false, errors.New("CONTINUOUS_MESSAGE_BODY_UNSUPPORTED: legacy subMessageList is not capture-v1")
			}
		}
		if typ >= 101 && typ <= 105 {
			passive++
		}
	}
	if passive == 0 {
		return false, false, false, nil
	}
	if passive != len(items) || commandID != "" {
		return true, false, false, errPassiveAdmission
	}
	if s.DB.ImmutableRobotOwnershipEnabled() {
		return true, false, false, sqlite.ErrEventProvenanceCandidate
	}
	tx, e := s.DB.Tx(ctx)
	if e != nil {
		return true, false, false, e
	}
	defer tx.Rollback()
	// Capture and recheck only the server-authenticated owner, never a body robotId.
	route, e := s.passiveRouteTx(ctx, tx, target)
	if e != nil {
		return true, false, false, e
	}
	var previous, receipt string
	e = tx.QueryRowContext(ctx, `SELECT payload_digest,receipt FROM inbound_events WHERE device_id=? AND event_id=?`, target, eventID).Scan(&previous, &receipt)
	if e == nil {
		if previous != digest {
			return true, true, true, nil
		}
		if receipt != passiveReceipt {
			return true, false, false, errPassiveAdmission
		}
		return true, true, false, nil
	}
	if !errors.Is(e, sql.ErrNoRows) {
		return true, false, false, e
	}
	cfg, e := s.eventCallbackSettingsTx(ctx, tx)
	if e != nil {
		return true, false, false, e
	}
	scoped := context.WithValue(ctx, passiveAdmissionKey{}, &passiveAdmission{tx: tx, route: route, config: cfg})
	now := s.Now().UTC()
	for _, item := range items {
		// Nested message bodies were explicitly refused before opening this transaction.
		// Only the existing event fields and bodyless 101 report metadata are admitted.
		if _, e = s.HandleDeviceEvent(scoped, target, item); e != nil {
			return true, false, false, e
		}
		if wire.ListItemType(item) == 101 && cfg.PushEventCallback {
			body := map[string]any{"kind": "report", "deviceId": target, "reportType": 101, "at": now.UnixMilli()}
			if _, e = s.enqueuePassiveTx(scoped, tx, "report", target, body, route, now); e != nil {
				return true, false, false, e
			}
		}
	}
	if _, e = tx.ExecContext(ctx, `INSERT INTO inbound_events(device_id,event_id,payload_digest,receipt,at) VALUES(?,?,?,?,?)`, target, eventID, digest, passiveReceipt, now.UnixMilli()); e != nil {
		return true, false, false, e
	}
	if e = tx.Commit(); e != nil {
		return true, false, false, e
	}
	return true, false, false, nil
}

func (s *Server) enqueuePassiveTx(ctx context.Context, tx *sql.Tx, kind, target string, body map[string]any, route passiveRoute, now time.Time) (bool, error) {
	body[passiveRouteField] = route
	if err := s.DB.EnqueueOutbox(ctx, tx, kind, target, body, now); err != nil {
		return false, err
	}
	if err := s.DB.InsertAudit(ctx, tx, "passive_callback", target, `{"op":"enqueue","provenance":"authenticated"}`, now); err != nil {
		return false, err
	}
	return true, nil
}
func (w *OutboxWorker) passiveURL(ctx context.Context, it sqlite.OutboxItem) (string, error) {
	var payload struct {
		Route *passiveRoute `json:"_passiveRouteV1"`
	}
	if json.Unmarshal([]byte(it.Payload), &payload) != nil || payload.Route == nil {
		return "", nil
	}
	frozen := *payload.Route
	if frozen.Owner.DeviceID != it.CommandID || frozen.Owner.RobotID == "" || frozen.Route.Device != it.CommandID || frozen.Route.Robot != frozen.Owner.RobotID || frozen.Route.Type != 11 {
		return "", nil
	}
	tx, e := w.db.Tx(ctx)
	if e != nil {
		return "", e
	}
	defer tx.Rollback()
	owner, ok, e := w.db.CurrentPairingOwnerTx(ctx, tx, it.CommandID)
	if e != nil {
		return "", e
	}
	if !ok || owner != frozen.Owner {
		return "", nil
	}
	route, e := readSessionRoute(tx.QueryRowContext(ctx, sessionRouteQuery, 11, it.CommandID), it.CommandID, 11)
	if errors.Is(e, sql.ErrNoRows) {
		return "", nil
	}
	if e != nil {
		return "", e
	}
	if route != frozen.Route {
		return "", nil
	}
	return frozen.Route.URL, nil
}
func passiveWireBody(raw string) ([]byte, error) {
	var body map[string]json.RawMessage
	if e := json.Unmarshal([]byte(raw), &body); e != nil {
		return nil, e
	}
	delete(body, passiveRouteField)
	return json.Marshal(body)
}

// Keep the established eventType alias within the same atomic boundary.
func passiveItemType(item json.RawMessage) int {
	var value struct {
		Type      int  `json:"type"`
		EventType *int `json:"eventType"`
	}
	if json.Unmarshal(item, &value) != nil {
		return -1
	}
	if value.EventType != nil {
		return *value.EventType
	}
	return value.Type
}
