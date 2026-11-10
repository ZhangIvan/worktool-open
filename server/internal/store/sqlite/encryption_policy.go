package sqlite

import (
	"context"
	"errors"
)

// EncryptionRequired consumes the existing admin setting, without adding schema.
// An absent management table/key is the historical default. Corrupt/unreadable
// settings are errors, never an implicit downgrade to plaintext.
func (db *DB) EncryptionRequired(ctx context.Context) (bool, error) {
	rows, err := db.QueryDump(ctx, `SELECT name FROM sqlite_master WHERE type='table' AND name='admin_settings'`)
	if err != nil {
		return false, err
	}
	if len(rows) == 0 {
		return false, nil
	}
	rows, err = db.QueryDump(ctx, `SELECT value FROM admin_settings WHERE key='comm_encryption_enabled'`)
	if err != nil {
		return false, err
	}
	if len(rows) == 0 {
		return false, nil
	}
	if len(rows) != 1 || len(rows[0]) != 1 {
		return false, errors.New("invalid encryption policy")
	}
	switch rows[0][0] {
	case "0":
		return false, nil
	case "1":
		return true, nil
	default:
		return false, errors.New("invalid encryption policy")
	}
}
