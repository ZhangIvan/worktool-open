package sqlite

import (
	"context"
	"errors"
	"time"
)

// RecordClientVersion stores only an authenticated hello observation. The token
// generation and pairing timestamp fence stale sessions and old identity reports.
// An absent capability clears the previous report instead of claiming it is current.
// The UPDATE (hello takeover) branch also resets the WeCom columns: the hello is
// the authoritative identity observation of this row, and hello has no WeCom
// carrier field, so after a takeover (re-pairing or any new session cycle) the
// WeCom version is honestly unreported until this session's 301 snapshot arrives
// (the device sends one on every session establishment). Without the reset a
// prior identity's 301 observation would survive the takeover and project as the
// new identity's WeCom version (W6 audit, MEDIUM finding).
func (db *DB) RecordClientVersion(ctx context.Context, deviceID string, tokenVersion int64, expectedTokenHash string, version string, now time.Time) error {
	if len(version) > 32 {
		return errors.New("client version exceeds protocol limit")
	}
	result, err := db.sql.ExecContext(ctx, `INSERT INTO device_client_reports(device_id,token_version,paired_at,identity_key,client_version,reported_at,wecom_version,wecom_reported_at)
 SELECT device_id,token_version,paired_at,ed25519_public_key,?,?,'',0 FROM devices WHERE device_id=? AND token_version=? AND token_hash=? AND status IN ('active','paused')
 ON CONFLICT(device_id) DO UPDATE SET token_version=excluded.token_version,paired_at=excluded.paired_at,identity_key=excluded.identity_key,client_version=excluded.client_version,reported_at=excluded.reported_at,wecom_version='',wecom_reported_at=0`, version, now.UnixMilli(), deviceID, tokenVersion, expectedTokenHash)
	if err != nil {
		return err
	}
	n, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if n != 1 {
		return errors.New("client version session no longer current")
	}
	return nil
}

// RecordWecomVersion stores a 301 environment snapshot observation (W2C,
// CAP-VERSION): the WeCom app version carried as the top-level workVersion key
// of a type=301 report is the only server-side source; hello has no carrier
// field (registered gap, protocol untouched). The same token-generation and
// pairing fence as RecordClientVersion rejects stale sessions. Only the WeCom
// columns are written: a concurrent hello observation in the same row never
// overwrites them, and vice versa. Upsert-by-device keeps repeated snapshots
// (session re-establishment, device resend) at one row with a converging value.
func (db *DB) RecordWecomVersion(ctx context.Context, deviceID string, tokenVersion int64, expectedTokenHash string, wecomVersion string, now time.Time) error {
	if wecomVersion == "" || len(wecomVersion) > 32 {
		return errors.New("wecom version exceeds protocol limit")
	}
	result, err := db.sql.ExecContext(ctx, `INSERT INTO device_client_reports(device_id,token_version,paired_at,identity_key,client_version,reported_at,wecom_version,wecom_reported_at)
 SELECT device_id,token_version,paired_at,ed25519_public_key,'',0,?,? FROM devices WHERE device_id=? AND token_version=? AND token_hash=? AND status IN ('active','paused')
 ON CONFLICT(device_id) DO UPDATE SET wecom_version=excluded.wecom_version,wecom_reported_at=excluded.wecom_reported_at`, wecomVersion, now.UnixMilli(), deviceID, tokenVersion, expectedTokenHash)
	if err != nil {
		return err
	}
	n, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if n != 1 {
		return errors.New("wecom version session no longer current")
	}
	return nil
}
