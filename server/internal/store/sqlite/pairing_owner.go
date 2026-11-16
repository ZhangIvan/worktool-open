package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"strings"
)

// PairingOwner is internal provenance, not a credential or a wire assertion.
// Only a real pairing creates an incarnation. Authenticated renewal preserves it.
// RobotID is the current routing boundary, not an identifier supplied by a frame.
type PairingOwner struct {
	Realm       string
	DeviceID    string
	Incarnation string
	RobotID     string
}

type pairingOwnerContextKey struct{}

// WithPairingOwner is for trusted server call sites after session authentication.
// Never populate this context from request metadata or a client recovery claim.
func WithPairingOwner(ctx context.Context, owner PairingOwner) context.Context {
	return context.WithValue(ctx, pairingOwnerContextKey{}, owner)
}

func PairingOwnerFromContext(ctx context.Context) (PairingOwner, bool) {
	owner, ok := ctx.Value(pairingOwnerContextKey{}).(PairingOwner)
	return owner, ok && validPairingOwner(owner)
}

var ErrPairingOwner = errors.New("pairing owner unavailable or changed; fresh pairing required")

// This private namespace is deliberately independent of optional client recovery
// negotiation. It is created only by a real pair, with no enrollment/backfill of
// existing devices or sessions and no upgrade of an unknown schema.
const pairingOwnerSchema = `CREATE TABLE IF NOT EXISTS pairing_owner_authority_v1(id INTEGER PRIMARY KEY CHECK(id=1),version INTEGER NOT NULL CHECK(version=1),realm TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS pairing_owner_devices_v1(device_id TEXT PRIMARY KEY REFERENCES devices(device_id) ON DELETE CASCADE,realm TEXT NOT NULL,incarnation TEXT NOT NULL,ed25519_public_key TEXT NOT NULL,device_x25519_public TEXT NOT NULL,token_hash TEXT NOT NULL,token_version INTEGER NOT NULL CHECK(token_version>0),paired_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS pairing_owner_sessions_v1(session_id TEXT PRIMARY KEY REFERENCES device_sessions(session_id) ON DELETE CASCADE,device_id TEXT NOT NULL,realm TEXT NOT NULL,incarnation TEXT NOT NULL);`

func validPairingOwner(owner PairingOwner) bool {
	return owner.DeviceID != "" && validRecoveryIdentifier(owner.Realm) && validRecoveryIdentifier(owner.Incarnation)
}

// Reject partial tables, future names, altered constraints, extra indexes and
// triggers, and temporary objects shadowing the namespace before owner writes.
func pairingOwnerSchemaPresent(ctx context.Context, tx *sql.Tx) (bool, error) {
	expected := map[string]string{}
	for _, ddl := range strings.Split(pairingOwnerSchema, ";") {
		ddl = strings.TrimSpace(ddl)
		if ddl != "" {
			name := strings.SplitN(strings.Fields(ddl)[5], "(", 2)[0]
			expected[name] = strings.Replace(ddl, " IF NOT EXISTS ", " ", 1)
		}
	}
	rows, err := tx.QueryContext(ctx, `SELECT name,sql,0 FROM sqlite_master WHERE lower(name) GLOB 'pairing_owner_*' OR (lower(tbl_name) GLOB 'pairing_owner_*' AND sql IS NOT NULL)
UNION ALL SELECT name,COALESCE(sql,''),1 FROM sqlite_temp_master WHERE lower(name) GLOB 'pairing_owner_*' OR lower(tbl_name) GLOB 'pairing_owner_*'`)
	if err != nil {
		return false, err
	}
	defer rows.Close()
	count := 0
	for rows.Next() {
		var name, ddl string
		var temporary int
		if err := rows.Scan(&name, &ddl, &temporary); err != nil {
			return false, err
		}
		want, ok := expected[name]
		if temporary != 0 || !ok || strings.TrimSpace(ddl) != want {
			return false, errors.New("unsupported pairing owner schema; no repair")
		}
		count++
	}
	if err := rows.Err(); err != nil {
		return false, err
	}
	if count != 0 && count != len(expected) {
		return false, errors.New("partial pairing owner schema; no repair")
	}
	return count != 0, nil
}

func pairingOwnerRealmTx(ctx context.Context, tx *sql.Tx) (string, error) {
	var realm string
	var count int
	if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM pairing_owner_authority_v1`).Scan(&count); err != nil {
		return "", err
	}
	if count != 1 {
		return "", ErrPairingOwner
	}
	if err := tx.QueryRowContext(ctx, `SELECT realm FROM pairing_owner_authority_v1 WHERE id=1 AND version=1`).Scan(&realm); err != nil {
		return "", err
	}
	if !validRecoveryIdentifier(realm) {
		return "", ErrPairingOwner
	}
	return realm, nil
}

// PairingOwnerNamespacePresent reports whether the internal pairing-owner
// namespace is fully present. Boot assembly of the production reliable plane
// requires it: a negotiated pairing always writes both halves (recovery_pairings
// assertions and pairing_owner_* provenance) atomically, so a missing or partial
// namespace is a database anomaly and must fail closed rather than be repaired.
func (db *DB) PairingOwnerNamespacePresent(ctx context.Context) (bool, error) {
	var present bool
	err := db.withTx(ctx, func(tx *sql.Tx) error {
		var e error
		present, e = pairingOwnerSchemaPresent(ctx, tx)
		return e
	})
	if err != nil {
		return false, err
	}
	return present, nil
}

// CurrentPairingOwnerTx verifies the persisted owner against current device
// credentials. Missing ownership is legacy, never a request to create ownership.
// A nil transaction opens a consistent read snapshot and performs no writes.
func (db *DB) CurrentPairingOwnerTx(ctx context.Context, tx *sql.Tx, deviceID string) (owner PairingOwner, found bool, err error) {
	if tx == nil {
		err = db.withTx(ctx, func(read *sql.Tx) error {
			owner, found, err = db.CurrentPairingOwnerTx(ctx, read, deviceID)
			return err
		})
		if err != nil {
			return PairingOwner{}, false, err
		}
		return
	}
	present, err := pairingOwnerSchemaPresent(ctx, tx)
	if err != nil || !present {
		return PairingOwner{}, false, err
	}
	realm, err := pairingOwnerRealmTx(ctx, tx)
	if err != nil {
		return PairingOwner{}, false, err
	}
	var valid int
	err = tx.QueryRowContext(ctx, `SELECT p.realm,p.device_id,p.incarnation,COALESCE(d.robot_id,''),
CASE WHEN d.device_id IS NOT NULL AND d.status IN ('active','paused') AND p.ed25519_public_key=d.ed25519_public_key
AND p.device_x25519_public=d.device_x25519_public AND p.token_hash=d.token_hash AND p.token_hash<>''
AND p.token_version=d.token_version AND p.token_version>0 AND p.paired_at=d.paired_at THEN 1 ELSE 0 END
FROM pairing_owner_devices_v1 p LEFT JOIN devices d ON d.device_id=p.device_id WHERE p.device_id=?`, deviceID).
		Scan(&owner.Realm, &owner.DeviceID, &owner.Incarnation, &owner.RobotID, &valid)
	if errors.Is(err, sql.ErrNoRows) {
		return PairingOwner{}, false, nil
	}
	if err != nil {
		return PairingOwner{}, false, err
	}
	if valid != 1 || !validPairingOwner(owner) || owner.Realm != realm {
		return PairingOwner{}, false, ErrPairingOwner
	}
	return owner, true, nil
}

// SessionPairingOwner checks persisted provenance, not client authentication.
// Gateway hello must still prove the client's credentials before using it.
// Same-pair renewal keeps old sessions valid: sessions bind the incarnation,
// while only the current device owner carries the rotating credential fence.
func (db *DB) SessionPairingOwner(ctx context.Context, sessionID, deviceID string) (owner PairingOwner, found bool, err error) {
	err = db.withTx(ctx, func(tx *sql.Tx) error {
		var sessionDevice string
		if err := tx.QueryRowContext(ctx, `SELECT s.device_id FROM device_sessions s JOIN devices d ON d.device_id=s.device_id WHERE s.session_id=?`, sessionID).Scan(&sessionDevice); err != nil {
			return err
		}
		if sessionDevice != deviceID {
			return ErrPairingOwner
		}
		var e error
		owner, found, e = db.CurrentPairingOwnerTx(ctx, tx, deviceID)
		if e != nil {
			return e
		}
		present, e := pairingOwnerSchemaPresent(ctx, tx)
		if e != nil || !present {
			return e
		}
		var bound PairingOwner
		e = tx.QueryRowContext(ctx, `SELECT realm,device_id,incarnation FROM pairing_owner_sessions_v1 WHERE session_id=?`, sessionID).
			Scan(&bound.Realm, &bound.DeviceID, &bound.Incarnation)
		if errors.Is(e, sql.ErrNoRows) && !found {
			return nil // Both device and session are genuinely unowned legacy rows.
		}
		if e != nil && !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		if e != nil || !found || !validPairingOwner(bound) || bound.Realm != owner.Realm ||
			bound.DeviceID != owner.DeviceID || bound.Incarnation != owner.Incarnation {
			return ErrPairingOwner
		}
		return nil
	})
	if err != nil {
		return PairingOwner{}, false, err
	}
	return
}

// A commit error can leave durable identity changed even if no response was
// published. Hold the attached retention owner until explicit reopen. A known
// validation failure with successful rollback must not poison unrelated work.
func (db *DB) withPairingOwnerTx(ctx context.Context, fn func(*sql.Tx) error) (err error) {
	q := db.queryRetention
	if q != nil {
		q.mu.Lock()
		defer q.mu.Unlock()
		if q.poisoned.Load() {
			return errors.New("query owner held after uncertain commit; reopen required")
		}
	}
	tx, err := db.Tx(ctx)
	if err != nil {
		return err
	}
	defer func() {
		if rollback := tx.Rollback(); rollback != nil && !errors.Is(rollback, sql.ErrTxDone) {
			if q != nil {
				q.poisoned.Store(true)
			}
			err = errors.Join(err, rollback)
		}
	}()
	if err = fn(tx); err != nil {
		return err
	}
	err = tx.Commit()
	if err != nil && q != nil {
		q.poisoned.Store(true)
	}
	return err
}

func validDevicePair(d Device, s Session) bool {
	return d.DeviceID != "" && d.DeviceID == s.DeviceID && s.SessionID != "" &&
		d.Status == "active" && d.TokenVersion == 1 && d.TokenHash != ""
}

// RegisterDevicePair is the ordinary, unnegotiated pairing path. Internal
// ownership does not opt a client into recoveryBinding or 203 history recovery.
func (db *DB) RegisterDevicePair(ctx context.Context, d Device, s Session) error {
	if !validDevicePair(d, s) {
		return ErrCredentialChanged
	}
	return db.withPairingOwnerTx(ctx, func(tx *sql.Tx) error {
		if err := db.upsertDevice(ctx, tx, d); err != nil {
			return err
		}
		if err := verifyPairedDeviceTx(ctx, tx, d); err != nil {
			return err
		}
		if err := db.createSession(ctx, tx, s); err != nil {
			return err
		}
		if err := db.installPairingOwnerTx(ctx, tx, d.DeviceID, s.SessionID); err != nil {
			return err
		}
		// A new unnegotiated pair must not inherit an older negotiated assertion,
		// even in synthetic tests that deliberately reuse the exact token hash.
		present, err := recoverySchemaPresent(ctx, tx)
		if err != nil || !present {
			return err
		}
		_, err = tx.ExecContext(ctx, `DELETE FROM recovery_pairings WHERE device_id=?`, d.DeviceID)
		return err
	})
}

func verifyPairedDeviceTx(ctx context.Context, tx *sql.Tx, d Device) error {
	var matches int
	if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM devices WHERE device_id=? AND ed25519_public_key=?
AND device_x25519_public=? AND token_hash=? AND token_version=? AND status='active'`,
		d.DeviceID, d.Ed25519PublicKey, d.DeviceX25519Public, d.TokenHash, d.TokenVersion).Scan(&matches); err != nil {
		return err
	}
	if matches != 1 {
		return ErrCredentialChanged
	}
	return nil
}

func (db *DB) installPairingOwnerTx(ctx context.Context, tx *sql.Tx, deviceID, sessionID string) error {
	present, err := pairingOwnerSchemaPresent(ctx, tx)
	if err != nil {
		return err
	}
	if !present {
		realm, err := newRecoveryIdentifier()
		if err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, pairingOwnerSchema); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO pairing_owner_authority_v1(id,version,realm) VALUES(1,1,?)`, realm); err != nil {
			return err
		}
	}
	realm, err := pairingOwnerRealmTx(ctx, tx)
	if err != nil {
		return err
	}
	incarnation, err := newRecoveryIdentifier()
	if err != nil {
		return err
	}
	res, err := tx.ExecContext(ctx, `INSERT INTO pairing_owner_devices_v1(device_id,realm,incarnation,ed25519_public_key,device_x25519_public,token_hash,token_version,paired_at)
SELECT device_id,?,?,ed25519_public_key,device_x25519_public,token_hash,token_version,paired_at FROM devices WHERE device_id=? AND status='active'
ON CONFLICT(device_id) DO UPDATE SET realm=excluded.realm,incarnation=excluded.incarnation,ed25519_public_key=excluded.ed25519_public_key,
device_x25519_public=excluded.device_x25519_public,token_hash=excluded.token_hash,token_version=excluded.token_version,paired_at=excluded.paired_at`, realm, incarnation, deviceID)
	if err := reliableOne(res, err); err != nil {
		return err
	}
	owner, found, err := db.CurrentPairingOwnerTx(ctx, tx, deviceID)
	if err != nil {
		return err
	}
	if !found || owner.Realm != realm || owner.Incarnation != incarnation {
		return ErrPairingOwner
	}
	return bindPairingOwnerSessionTx(ctx, tx, sessionID, owner)
}

func bindPairingOwnerSessionTx(ctx context.Context, tx *sql.Tx, sessionID string, owner PairingOwner) error {
	if !validPairingOwner(owner) {
		return ErrPairingOwner
	}
	res, err := tx.ExecContext(ctx, `INSERT INTO pairing_owner_sessions_v1(session_id,device_id,realm,incarnation)
SELECT session_id,device_id,?,? FROM device_sessions WHERE session_id=? AND device_id=?`, owner.Realm, owner.Incarnation, sessionID, owner.DeviceID)
	return reliableOne(res, err)
}

// CreateSessionForRegistration creates a pending session for precisely the
// registration snapshot read by the gateway. It is not proof of client access;
// the subsequent authenticated hello is required before the owner is trusted.
// Pause controls command submission/dispatch, not established ownership or
// ordinary communication. Active/paused transitions do not change the pairing.
// Real pairing always generates a new random token. An artificial caller that
// reuses every credential and timestamp cannot be distinguished by this Device
// snapshot; even then, persisted older sessions retain their old incarnation.
func (db *DB) CreateSessionForRegistration(ctx context.Context, expected Device, session Session) error {
	if expected.DeviceID != session.DeviceID || (expected.Status != "active" && expected.Status != "paused") || session.SessionID == "" {
		return ErrCredentialChanged
	}
	return db.withPairingOwnerTx(ctx, func(tx *sql.Tx) error {
		var matches int
		if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM devices WHERE device_id=? AND ed25519_public_key=?
AND device_x25519_public=? AND token_hash=? AND token_version=? AND paired_at=? AND status IN ('active','paused')`,
			expected.DeviceID, expected.Ed25519PublicKey, expected.DeviceX25519Public, expected.TokenHash, expected.TokenVersion, expected.PairedAt.UnixMilli()).Scan(&matches); err != nil {
			return err
		}
		if matches != 1 {
			return ErrCredentialChanged
		}
		owner, found, err := db.CurrentPairingOwnerTx(ctx, tx, expected.DeviceID)
		if err != nil {
			return err
		}
		if err := db.createSession(ctx, tx, session); err != nil {
			return err
		}
		if found {
			return bindPairingOwnerSessionTx(ctx, tx, session.SessionID, owner)
		}
		return nil // Legacy communications continue, without D2 ownership.
	})
}

// Mirror only the existing closed-session cutoff. Explicit deletion keeps
// ownership lifetime coupled to sessions even on connections with FK disabled;
// it does not sweep historical orphans or change pending/open retention.
func cleanupClosedSessionOwnersTx(ctx context.Context, tx *sql.Tx, cutoff int64) error {
	present, err := pairingOwnerSchemaPresent(ctx, tx)
	if err != nil || !present {
		return err
	}
	_, err = tx.ExecContext(ctx, `DELETE FROM pairing_owner_sessions_v1 WHERE session_id IN (
SELECT session_id FROM device_sessions WHERE state='closed' AND COALESCE(closed_at,created_at)<=?)`, cutoff)
	return err
}
