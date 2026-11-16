package sqlite

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"errors"
)

// RecoveryIdentity is an issuer assertion, not a bearer credential or proof by
// itself. Clients must bind it to the authenticated exact HTTPS origin and
// atomically install it with credentials before using any local history.
type RecoveryIdentity struct {
	Version              int    `json:"version"`
	Realm                string `json:"realm"`
	DeviceID             string `json:"deviceId"`
	PairingIncarnation   string `json:"pairingIncarnation"`
	TokenVersion         int64  `json:"tokenVersion"`
	PreviousTokenVersion int64  `json:"previousTokenVersion"`
}

// No existing device or journal row is backfilled. Tables are created only on
// an explicitly negotiated fresh pairing, in its credential/session transaction.
const recoverySchema = `
CREATE TABLE IF NOT EXISTS recovery_authority (
 id INTEGER PRIMARY KEY CHECK(id=1), version INTEGER NOT NULL CHECK(version=1), realm TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS recovery_pairings (
 device_id TEXT PRIMARY KEY REFERENCES devices(device_id) ON DELETE CASCADE,
 incarnation TEXT NOT NULL, token_hash TEXT NOT NULL, token_version INTEGER NOT NULL,
 previous_version INTEGER NOT NULL);`

func newRecoveryIdentifier() (string, error) {
	var raw [32]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(raw[:]), nil
}

// RegisterRecoveryPair installs an entirely new pairing incarnation, including
// same-key re-pairing. Neither timestamps nor tokenVersion=1 identify a pairing.
// On any error, including uncertain commit, callers must not publish credentials
// or identity and must not automatically retry this operation.
func (db *DB) RegisterRecoveryPair(ctx context.Context, d Device, session Session) (RecoveryIdentity, error) {
	if !validDevicePair(d, session) {
		return RecoveryIdentity{}, ErrCredentialChanged
	}
	realm, err := newRecoveryIdentifier()
	if err != nil {
		return RecoveryIdentity{}, err
	}
	incarnation, err := newRecoveryIdentifier()
	if err != nil {
		return RecoveryIdentity{}, err
	}
	result := RecoveryIdentity{Version: 1, DeviceID: d.DeviceID, PairingIncarnation: incarnation, TokenVersion: 1}
	err = db.withPairingOwnerTx(ctx, func(tx *sql.Tx) error {
		if _, err := recoverySchemaPresent(ctx, tx); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, recoverySchema); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `INSERT OR IGNORE INTO recovery_authority(id,version,realm) VALUES(1,1,?)`, realm); err != nil {
			return err
		}
		if err := tx.QueryRowContext(ctx, `SELECT realm FROM recovery_authority WHERE id=1 AND version=1`).Scan(&result.Realm); err != nil {
			return err
		}
		if !validRecoveryIdentifier(result.Realm) {
			return errors.New("invalid recovery authority; no repair")
		}
		if err := db.upsertDevice(ctx, tx, d); err != nil {
			return err
		}
		if err := verifyPairedDeviceTx(ctx, tx, d); err != nil {
			return err
		}
		if err := db.createSession(ctx, tx, session); err != nil {
			return err
		}
		if err := db.installPairingOwnerTx(ctx, tx, d.DeviceID, session.SessionID); err != nil {
			return err
		}
		_, err := tx.ExecContext(ctx, `INSERT INTO recovery_pairings(device_id,incarnation,token_hash,token_version,previous_version)
VALUES(?,?,?,?,0) ON CONFLICT(device_id) DO UPDATE SET incarnation=excluded.incarnation,
token_hash=excluded.token_hash,token_version=excluded.token_version,previous_version=0`, d.DeviceID, incarnation, d.TokenHash, d.TokenVersion)
		return err
	})
	if err != nil {
		return RecoveryIdentity{}, err
	}
	return result, nil
}

func validRecoveryIdentifier(s string) bool {
	if len(s) != 64 {
		return false
	}
	for _, c := range s {
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return false
		}
	}
	return true
}

func recoverySchemaPresent(ctx context.Context, q interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}) (bool, error) {
	var n int
	err := q.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('recovery_authority','recovery_pairings')`).Scan(&n)
	if err != nil {
		return false, err
	}
	if n == 1 {
		return false, errors.New("partial recovery identity schema; no repair")
	}
	return n == 2, nil
}

// RecoveryIdentityFor never enrolls legacy devices. Credential equality fences
// stale responses, ordinary re-pairing, and rotation paths without continuity.
func (db *DB) RecoveryIdentityFor(ctx context.Context, deviceID, tokenHash string, version int64) (*RecoveryIdentity, error) {
	present, err := recoverySchemaPresent(ctx, db.sql)
	if err != nil || !present {
		return nil, err
	}
	var result RecoveryIdentity
	err = db.sql.QueryRowContext(ctx, `SELECT a.version,a.realm,p.device_id,p.incarnation,p.token_version,p.previous_version
FROM recovery_authority a JOIN recovery_pairings p JOIN devices d ON d.device_id=p.device_id
WHERE a.id=1 AND a.version=1 AND p.device_id=? AND p.token_hash=? AND p.token_version=?
AND d.token_hash=p.token_hash AND d.token_version=p.token_version AND d.status='active'`, deviceID, tokenHash, version).
		Scan(&result.Version, &result.Realm, &result.DeviceID, &result.PairingIncarnation, &result.TokenVersion, &result.PreviousTokenVersion)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if !validRecoveryIdentifier(result.Realm) || !validRecoveryIdentifier(result.PairingIncarnation) || result.TokenVersion < 1 ||
		(result.TokenVersion == 1 && result.PreviousTokenVersion != 0) ||
		(result.TokenVersion > 1 && result.PreviousTokenVersion != result.TokenVersion-1) {
		return nil, errors.New("invalid recovery identity")
	}
	return &result, nil
}

// RecoveryAuthorityRealm reads the persisted single-row authority realm for
// boot-time scope validation of the production reliable assembly. Boundary:
// a missing or partial recovery schema and an absent/invalid authority row are
// database anomalies and return an error (fail closed); no row is created or
// repaired here. The realm exists only after a first negotiated pairing.
func (db *DB) RecoveryAuthorityRealm(ctx context.Context) (string, error) {
	present, err := recoverySchemaPresent(ctx, db.sql)
	if err != nil {
		return "", err
	}
	if !present {
		return "", errors.New("recovery authority absent; no negotiated pairing exists in this database")
	}
	var realm string
	err = db.sql.QueryRowContext(ctx, `SELECT realm FROM recovery_authority WHERE id=1 AND version=1`).Scan(&realm)
	if errors.Is(err, sql.ErrNoRows) {
		return "", errors.New("recovery authority row absent; no automatic creation")
	}
	if err != nil {
		return "", err
	}
	if !validRecoveryIdentifier(realm) {
		return "", errors.New("invalid recovery authority realm; no repair")
	}
	return realm, nil
}

// RecoveryIncarnationForDevice resolves the current negotiated pairing
// incarnation by device only. Boundary: unlike RecoveryIdentityFor there is no
// session token to fence staleness, so the query still requires the devices row
// to be active and to carry the exact credential (token_hash/token_version)
// recorded with the pairing assertion; re-pairing (new incarnation) and any
// rotation without continuity therefore yield no identity ("", nil). It exists
// only to re-verify retained reliable records against the current authority;
// hello admission must use the credential-fenced RecoveryIdentityFor.
func (db *DB) RecoveryIncarnationForDevice(ctx context.Context, deviceID string) (string, error) {
	return recoveryIncarnationForDeviceQ(ctx, db.sql, deviceID)
}

// RecoveryIncarnationForDeviceTx is the transaction-joining variant used while
// the caller already holds the reliable processing transaction: the pool has a
// single connection, so opening an independent read inside that transaction
// would self-deadlock, and joining also makes the ownership re-verification
// atomic with the business effects it gates. A nil transaction opens its own
// consistent read snapshot.
func (db *DB) RecoveryIncarnationForDeviceTx(ctx context.Context, tx *sql.Tx, deviceID string) (string, error) {
	if tx == nil {
		return db.RecoveryIncarnationForDevice(ctx, deviceID)
	}
	return recoveryIncarnationForDeviceQ(ctx, tx, deviceID)
}

func recoveryIncarnationForDeviceQ(ctx context.Context, q interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}, deviceID string) (string, error) {
	present, err := recoverySchemaPresent(ctx, q)
	if err != nil {
		return "", err
	}
	if !present {
		return "", nil
	}
	var incarnation string
	err = q.QueryRowContext(ctx, `SELECT p.incarnation FROM recovery_pairings p JOIN devices d ON d.device_id=p.device_id
WHERE p.device_id=? AND d.token_hash=p.token_hash AND d.token_version=p.token_version AND d.status='active'`, deviceID).
		Scan(&incarnation)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	if !validRecoveryIdentifier(incarnation) {
		return "", errors.New("invalid recovery incarnation; no repair")
	}
	return incarnation, nil
}

// Called only inside the successful credential CAS transaction. An old or
// unsupported path never gains identity by renewing. All changes roll back if
// session insertion or commit fails.
func renewRecoveryIdentity(ctx context.Context, tx *sql.Tx, expected Device, tokenHash string) error {
	present, err := recoverySchemaPresent(ctx, tx)
	if err != nil || !present {
		return err
	}
	_, err = tx.ExecContext(ctx, `UPDATE recovery_pairings SET token_hash=?,token_version=?,previous_version=?
WHERE device_id=? AND token_hash=? AND token_version=?`, tokenHash, expected.TokenVersion+1, expected.TokenVersion,
		expected.DeviceID, expected.TokenHash, expected.TokenVersion)
	return err
}
