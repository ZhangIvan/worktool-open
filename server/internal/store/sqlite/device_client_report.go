package sqlite

import (
	"context"
	"errors"
	"time"
)

// RecordClientVersion stores only an authenticated hello observation. The token
// generation and pairing timestamp fence stale sessions and old identity reports.
// An absent capability clears the previous report instead of claiming it is current.
func (db *DB) RecordClientVersion(ctx context.Context, deviceID string, tokenVersion int64, expectedTokenHash string, version string, now time.Time) error {
	if len(version) > 32 {
		return errors.New("client version exceeds protocol limit")
	}
	result, err := db.sql.ExecContext(ctx, `INSERT INTO device_client_reports(device_id,token_version,paired_at,identity_key,client_version,reported_at)
 SELECT device_id,token_version,paired_at,ed25519_public_key,?,? FROM devices WHERE device_id=? AND token_version=? AND token_hash=? AND status IN ('active','paused')
 ON CONFLICT(device_id) DO UPDATE SET token_version=excluded.token_version,paired_at=excluded.paired_at,identity_key=excluded.identity_key,client_version=excluded.client_version,reported_at=excluded.reported_at`, version, now.UnixMilli(), deviceID, tokenVersion, expectedTokenHash)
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
