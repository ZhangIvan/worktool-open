package api

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"

	"cn.worktool.open/server/internal/store/sqlite"
)

const sessionRouteField = "_sessionRouteV1"

type frozenSessionRoute struct {
	Device          string `json:"device"`
	Robot           string `json:"robot"`
	Pairing         string `json:"pairing"`
	CallbackID      int64  `json:"callbackId"`
	CallbackVersion int64  `json:"callbackVersion"`
	URL             string `json:"url"`
	Type            int    `json:"type"`
}

const sessionRouteQuery = `SELECT COALESCE(d.robot_id,''),d.paired_at,COALESCE(d.ed25519_public_key,''),c.id,c.updated_ms,c.callback_url FROM devices d JOIN openapi_callbacks c ON c.robot_id=d.robot_id AND c.type=? WHERE d.device_id=?`

func readSessionRoute(row *sql.Row, device string, typ int) (frozenSessionRoute, error) {
	r := frozenSessionRoute{Device: device, Type: typ}
	var paired int64
	var pub string
	err := row.Scan(&r.Robot, &paired, &pub, &r.CallbackID, &r.CallbackVersion, &r.URL)
	if err != nil {
		return r, err
	}
	hash := sha256.Sum256([]byte(fmt.Sprintf("%d:%s", paired, pub)))
	r.Pairing = hex.EncodeToString(hash[:])
	return r, nil
}

// Freeze route and body in the same transaction without adding a schema or
// upgrading historical rows. Only server-owned binding records supply this data.
func (s *Server) enqueueFrozenSessionEvent(ctx context.Context, device, robot string, typ int, body map[string]any) (bool, error) {
	if s.DB.ImmutableRobotOwnershipEnabled() {
		return false, sqlite.ErrEventProvenanceCandidate
	}
	tx, err := s.DB.Tx(ctx)
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	route, err := readSessionRoute(tx.QueryRowContext(ctx, sessionRouteQuery, typ, device), device, typ)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if route.Robot != robot || route.Robot == "" || route.URL == "" {
		return false, nil
	}
	body[sessionRouteField] = route
	now := s.Now().UTC()
	if err = s.DB.EnqueueOutbox(ctx, tx, outboxKindSessionEvent, device, body, now); err != nil {
		return false, err
	}
	if err = s.DB.InsertAudit(ctx, tx, "event_callback", device, fmt.Sprintf(`{"op":"enqueue","kind":"session_event","type":%d}`, typ), now); err != nil {
		return false, err
	}
	if err = tx.Commit(); err != nil {
		return false, err
	}
	return true, nil
}
func (w *OutboxWorker) frozenSessionURL(ctx context.Context, it sqlite.OutboxItem) (string, error) {
	var envelope struct {
		Robot string             `json:"robotId"`
		Type  int                `json:"type"`
		Route frozenSessionRoute `json:"_sessionRouteV1"`
	}
	if json.Unmarshal([]byte(it.Payload), &envelope) != nil {
		return "", nil
	}
	frozen := envelope.Route
	if frozen.Device == "" || frozen.Device != it.CommandID || frozen.Robot == "" || frozen.Robot != envelope.Robot || frozen.Type != envelope.Type || (frozen.Type != 5 && frozen.Type != 6) || frozen.CallbackID <= 0 || frozen.URL == "" {
		return "", nil
	}
	tx, err := w.db.Tx(ctx)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	current, err := readSessionRoute(tx.QueryRowContext(ctx, sessionRouteQuery, frozen.Type, frozen.Device), frozen.Device, frozen.Type)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	if current != frozen {
		return "", nil
	}
	// Once the request is in flight it cannot be recalled. The destination itself
	// is always the frozen URL; a later rebind can never redirect this body.
	return frozen.URL, nil
}
func sessionEventWireBody(payload string) ([]byte, error) {
	var body map[string]json.RawMessage
	if err := json.Unmarshal([]byte(payload), &body); err != nil {
		return nil, err
	}
	delete(body, sessionRouteField)
	return json.Marshal(body)
}
