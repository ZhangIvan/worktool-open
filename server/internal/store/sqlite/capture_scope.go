package sqlite

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"regexp"
	"time"
)

type CaptureScope struct {
	GrantID               string `json:"grantId"`
	ProfileID             string `json:"profileId"`
	ProfileHash           string `json:"profileHash"`
	AppVersion            string `json:"appVersion"`
	Title                 string `json:"title"`
	RoomType              int    `json:"roomType"`
	ScopeKind             string `json:"scopeKind"`
	AllowVisibleSnapshots bool   `json:"allowVisibleSnapshots"`
	AllowSameTitleRooms   bool   `json:"allowSameTitleRooms"`
	ApprovedAt            int64  `json:"approvedAt"`
	ExpiresAt             int64  `json:"expiresAt"`
	CaptureMode           string `json:"captureMode,omitempty"`
	BudgetSpent           *bool  `json:"budgetSpent,omitempty"`
}

var captureScopeNonce = regexp.MustCompile(`^[a-f0-9]{32}$`)

func ParseCaptureScopeRequest(raw []byte) (string, error) {
	invalid := errors.New("invalid capture scope request")
	if len(raw) > 512 {
		return "", invalid
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	if retentionUniqueJSON(d) != nil {
		return "", invalid
	}
	if _, e := d.Token(); e != io.EOF {
		return "", invalid
	}
	var v struct {
		Type    int    `json:"type"`
		Request string `json:"request"`
		Nonce   string `json:"nonce"`
	}
	d = json.NewDecoder(bytes.NewReader(raw))
	d.DisallowUnknownFields()
	if d.Decode(&v) != nil || v.Type != 904 || v.Request != "capture_scope_v1" || !captureScopeNonce.MatchString(v.Nonce) {
		return "", invalid
	}
	return v.Nonce, nil
}

// Scope IDs bind immutable owner/receiver/profile records. This read never grants consent.
func (q *QueryRetention) CaptureScopes(ctx context.Context, target string, now time.Time) (out []CaptureScope, err error) {
	out = []CaptureScope{}
	if e := q.Sweep(ctx, now); e != nil {
		return out, e
	}
	err = q.transaction(ctx, func(tx *sql.Tx) error {
		if !q.captureEnabled {
			return ErrCaptureDisabled
		}
		cfg, e := q.configTx(ctx, tx)
		if e != nil {
			return e
		}
		if !cfg.Enabled {
			return ErrCaptureDisabled
		}
		expected, ok := PairingOwnerFromContext(ctx)
		if !ok || expected.DeviceID != target || expected.RobotID == "" {
			return ErrCaptureApproval
		}
		current, found, e := q.db.CurrentPairingOwnerTx(ctx, tx, target)
		if e != nil {
			return e
		}
		if !found || current != expected {
			return ErrCaptureApproval
		}
		rows, e := tx.QueryContext(ctx, `SELECT id,profile_id,profile_hash,app_version,title,room_type,scope_kind,approved_at,valid_until,capture_mode,spent_event FROM d2_message_capture_grants_v1 WHERE target=? AND realm=? AND incarnation=? AND robot=? AND revoked=0 AND valid_until>? ORDER BY id LIMIT 17`, target, current.Realm, current.Incarnation, current.RobotID, now.UnixMilli())
		if e != nil {
			return e
		}
		for rows.Next() {
			var v CaptureScope
			var spentEvent string
			if e = rows.Scan(&v.GrantID, &v.ProfileID, &v.ProfileHash, &v.AppVersion, &v.Title, &v.RoomType, &v.ScopeKind, &v.ApprovedAt, &v.ExpiresAt, &v.CaptureMode, &spentEvent); e != nil {
				rows.Close()
				return e
			}
			if v.CaptureMode == CaptureSingleSnapshot {
				spent := spentEvent != ""
				v.BudgetSpent = &spent
			}
			v.AllowVisibleSnapshots = true
			v.AllowSameTitleRooms = true
			out = append(out, v)
		}
		e = rows.Err()
		rows.Close()
		if e != nil {
			return e
		}
		if len(out) > 16 {
			return ErrCaptureApproval
		}
		for _, v := range out {
			route, e := q.captureRouteTx(ctx, tx, v.GrantID, now)
			if e != nil {
				return e
			}
			if route == "" {
				return ErrCaptureApproval
			}
		}
		return nil
	})
	if err != nil {
		out = []CaptureScope{}
	}
	return
}
