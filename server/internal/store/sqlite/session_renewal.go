package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"math"
)

var ErrCredentialChanged = errors.New("device credentials changed; retry with current registration")

// RenewSession updates only credentials owned by renewal, never robot mapping,
// identity, registration metadata or epoch. An old snapshot cannot insert a
// deleted device or overwrite a replacement registration. TokenHash participates
// in CAS because pairing deliberately resets TokenVersion to 1.
// The session and rotation commit together, or neither is visible.
func (db *DB) RenewSession(ctx context.Context, expected Device, tokenHash string, session Session) error {
	if session.DeviceID != expected.DeviceID || expected.Status != "active" || expected.TokenVersion == math.MaxInt64 || tokenHash == "" || session.SessionID == "" {
		return ErrCredentialChanged
	}
	return db.withPairingOwnerTx(ctx, func(tx *sql.Tx) error {
		owner, owned, err := db.CurrentPairingOwnerTx(ctx, tx, expected.DeviceID)
		if err != nil {
			return err
		}
		res, err := tx.ExecContext(ctx, `UPDATE devices
SET token_hash=?, token_version=token_version+1, updated_at=?
WHERE device_id=? AND ed25519_public_key=? AND token_version=? AND token_hash=?
  AND device_x25519_public=? AND paired_at=? AND status='active'`,
			tokenHash, session.CreatedAt.UnixMilli(), expected.DeviceID, expected.Ed25519PublicKey,
			expected.TokenVersion, expected.TokenHash, expected.DeviceX25519Public, expected.PairedAt.UnixMilli())
		if err != nil {
			return err
		}
		n, err := res.RowsAffected()
		if err != nil {
			return err
		}
		if n != 1 {
			return ErrCredentialChanged
		}
		if err := renewRecoveryIdentity(ctx, tx, expected, tokenHash); err != nil {
			return err
		}
		if owned {
			res, err := tx.ExecContext(ctx, `UPDATE pairing_owner_devices_v1 SET token_hash=?,token_version=?
WHERE device_id=? AND realm=? AND incarnation=? AND token_hash=? AND token_version=?`,
				tokenHash, expected.TokenVersion+1, expected.DeviceID, owner.Realm, owner.Incarnation, expected.TokenHash, expected.TokenVersion)
			if err := reliableOne(res, err); err != nil {
				return err
			}
			current, found, err := db.CurrentPairingOwnerTx(ctx, tx, expected.DeviceID)
			if err != nil {
				return err
			}
			if !found || current != owner {
				return ErrPairingOwner
			}
		}
		if err := db.createSession(ctx, tx, session); err != nil {
			return err
		}
		if owned {
			return bindPairingOwnerSessionTx(ctx, tx, session.SessionID, owner)
		}
		return nil
	})
}
