package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// Isolated synthetic store coverage only. No running service or real identity.
func ownerFixture(t *testing.T) (*DB, Device, Session) {
	t.Helper()
	db := openTestDB(t)
	d := Device{DeviceID: "synthetic-owner-device", RobotID: "synthetic-owner-robot", Ed25519PublicKey: "synthetic-key",
		DeviceX25519Public: "synthetic-x", TokenHash: "synthetic-hash-1", TokenVersion: 1, Status: "active", PairedAt: time.Unix(100, 0)}
	s := Session{SessionID: "synthetic-owner-session-1", DeviceID: d.DeviceID, CreatedAt: d.PairedAt}
	return db, d, s
}

func requirePairingOwner(t *testing.T, db *DB, deviceID string) PairingOwner {
	t.Helper()
	owner, found, err := db.CurrentPairingOwnerTx(context.Background(), nil, deviceID)
	if err != nil || !found || !validPairingOwner(owner) {
		t.Fatalf("current owner: %+v, %v, %v", owner, found, err)
	}
	return owner
}

func requireSessionOwner(t *testing.T, db *DB, sessionID string, want PairingOwner) {
	t.Helper()
	owner, found, err := db.SessionPairingOwner(context.Background(), sessionID, want.DeviceID)
	if err != nil || !found || owner != want {
		t.Fatalf("session owner: %+v, %v, %v; want %+v", owner, found, err, want)
	}
}

func TestPairingOwnerEveryPairReplacesIncarnation(t *testing.T) {
	ctx := context.Background()
	db, d, s := ownerFixture(t)
	if err := db.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	first := requirePairingOwner(t, db, d.DeviceID)
	requireSessionOwner(t, db, s.SessionID, first)
	if first.RobotID != d.RobotID {
		t.Fatal("lost robot boundary")
	}
	if recovery, err := db.RecoveryIdentityFor(ctx, d.DeviceID, d.TokenHash, 1); err != nil || recovery != nil {
		t.Fatal("unnegotiated pair acquired client recovery", recovery, err)
	}
	if present, err := recoverySchemaPresent(ctx, db.sql); err != nil || present {
		t.Fatal("unnegotiated pair created recovery namespace", err)
	}
	// Identical key, timestamp, version and even synthetic hash must still replace
	// the internal owner. Real API pairing additionally generates a new token.
	oldSession := s.SessionID
	s.SessionID = "synthetic-owner-session-repair"
	if err := db.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	second := requirePairingOwner(t, db, d.DeviceID)
	if second.Realm != first.Realm || second.Incarnation == first.Incarnation {
		t.Fatal("re-pair inherited owner", first, second)
	}
	requireSessionOwner(t, db, s.SessionID, second)
	if _, found, err := db.SessionPairingOwner(ctx, oldSession, d.DeviceID); err == nil || found {
		t.Fatal("old session acquired replacement owner")
	}
	if _, found := PairingOwnerFromContext(ctx); found {
		t.Fatal("untrusted context acquired owner")
	}
	if actual, found := PairingOwnerFromContext(WithPairingOwner(ctx, first)); !found || actual != first {
		t.Fatal("trusted context lost owner")
	}
	if _, found := PairingOwnerFromContext(WithPairingOwner(ctx, PairingOwner{DeviceID: d.DeviceID})); found {
		t.Fatal("partial owner accepted")
	}
}

func TestPairingOwnerNegotiationDoesNotLeakToOrdinaryPair(t *testing.T) {
	ctx := context.Background()
	db, d, s := ownerFixture(t)
	if _, err := db.RegisterRecoveryPair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	first := requirePairingOwner(t, db, d.DeviceID)
	requireSessionOwner(t, db, s.SessionID, first)
	s.SessionID = "synthetic-ordinary-repair"
	if err := db.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	second := requirePairingOwner(t, db, d.DeviceID)
	if second.Incarnation == first.Incarnation {
		t.Fatal("ordinary re-pair retained negotiated incarnation")
	}
	if recovery, err := db.RecoveryIdentityFor(ctx, d.DeviceID, d.TokenHash, 1); err != nil || recovery != nil {
		t.Fatal("ordinary pair inherited recovery assertion", recovery, err)
	}
	s.SessionID = "synthetic-negotiated-again"
	if _, err := db.RegisterRecoveryPair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	third := requirePairingOwner(t, db, d.DeviceID)
	if third.Realm != first.Realm || third.Incarnation == second.Incarnation {
		t.Fatal("negotiated re-pair did not replace internal owner")
	}
}

func TestPairingOwnerRenewalPreservesEstablishedSessions(t *testing.T) {
	ctx := context.Background()
	db, d, s := ownerFixture(t)
	if err := db.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	owner := requirePairingOwner(t, db, d.DeviceID)
	firstSession := s.SessionID
	s.SessionID = "synthetic-owner-renewed"
	if err := db.RenewSession(ctx, d, "synthetic-hash-2", s); err != nil {
		t.Fatal(err)
	}
	if current := requirePairingOwner(t, db, d.DeviceID); current != owner {
		t.Fatal("authenticated renewal replaced owner", current)
	}
	requireSessionOwner(t, db, firstSession, owner)
	requireSessionOwner(t, db, s.SessionID, owner)
	current, found, err := db.GetDevice(ctx, d.DeviceID)
	if err != nil || !found {
		t.Fatal(err)
	}
	s.SessionID = "synthetic-owner-pending"
	if err := db.CreateSessionForRegistration(ctx, current, s); err != nil {
		t.Fatal(err)
	}
	requireSessionOwner(t, db, s.SessionID, owner)
	pending, found, err := db.GetSession(ctx, s.SessionID)
	if err != nil || !found || pending.State != "pending" {
		t.Fatal("registration creation claimed authentication", pending, err)
	}
	s.SessionID = "synthetic-owner-stale-snapshot"
	if err := db.CreateSessionForRegistration(ctx, d, s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatal("stale registration accepted", err)
	}
	if err := db.RenewSession(ctx, d, "synthetic-stale-hash", s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatal("stale renewal accepted", err)
	}
	if _, found, err := db.GetSession(ctx, s.SessionID); err != nil || found {
		t.Fatal("stale CAS left session", err)
	}
}

func TestPairingOwnerLegacyIsNeverBackfilled(t *testing.T) {
	ctx := context.Background()
	db, d, s := ownerFixture(t)
	if err := db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	if err := db.CreateSessionForRegistration(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	firstSession := s.SessionID
	s.SessionID = "synthetic-legacy-renewed"
	if err := db.RenewSession(ctx, d, "synthetic-legacy-next", s); err != nil {
		t.Fatal(err)
	}
	checkLegacy := func() {
		t.Helper()
		if _, found, err := db.CurrentPairingOwnerTx(ctx, nil, d.DeviceID); err != nil || found {
			t.Fatal("legacy device acquired owner", err)
		}
		for _, id := range []string{firstSession, s.SessionID} {
			if _, found, err := db.SessionPairingOwner(ctx, id, d.DeviceID); err != nil || found {
				t.Fatal("legacy session acquired owner", id, err)
			}
		}
	}
	checkLegacy()
	var count int
	if err := db.sql.QueryRow(`SELECT count(*) FROM sqlite_master WHERE name LIKE 'pairing_owner_%'`).Scan(&count); err != nil || count != 0 {
		t.Fatal("legacy operation created owner schema", count, err)
	}
	other := d
	other.DeviceID, other.RobotID = "synthetic-other-device", "synthetic-other-robot"
	if err := db.RegisterDevicePair(ctx, other, Session{SessionID: "synthetic-other-session", DeviceID: other.DeviceID, CreatedAt: s.CreatedAt}); err != nil {
		t.Fatal(err)
	}
	checkLegacy()
}

func TestPairingOwnerCredentialAndSessionFences(t *testing.T) {
	for _, mutation := range []string{
		"token_hash='synthetic-unsupported'", "token_version=2", "ed25519_public_key='synthetic-other-key'",
		"device_x25519_public='synthetic-other-x'", "paired_at=paired_at+1", "status='revoked'",
	} {
		t.Run(strings.Split(mutation, "=")[0], func(t *testing.T) {
			ctx := context.Background()
			db, d, s := ownerFixture(t)
			if err := db.RegisterDevicePair(ctx, d, s); err != nil {
				t.Fatal(err)
			}
			if _, err := db.Exec(ctx, "UPDATE devices SET "+mutation+" WHERE device_id=?", d.DeviceID); err != nil {
				t.Fatal(err)
			}
			if _, found, err := db.CurrentPairingOwnerTx(ctx, nil, d.DeviceID); err == nil || found {
				t.Fatal("unsupported registration mutation retained owner")
			}
			if _, found, err := db.SessionPairingOwner(ctx, s.SessionID, d.DeviceID); err == nil || found {
				t.Fatal("session crossed changed credential fence")
			}
		})
	}
	ctx := context.Background()
	db, d, s := ownerFixture(t)
	if err := db.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	s.SessionID = "synthetic-unbound-session"
	if err := db.CreateSession(ctx, s); err != nil {
		t.Fatal(err)
	}
	if _, found, err := db.SessionPairingOwner(ctx, s.SessionID, d.DeviceID); err == nil || found {
		t.Fatal("unbound session borrowed current owner")
	}
	if _, found, err := db.SessionPairingOwner(ctx, s.SessionID, "synthetic-wrong-device"); err == nil || found {
		t.Fatal("session device mismatch accepted")
	}
}

func TestPairingOwnerRePairFencesStaleRegistrationAndRenewal(t *testing.T) {
	ctx := context.Background()
	db, d, s := ownerFixture(t)
	if err := db.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	replacement := d // Same key, timestamp, tokenVersion=1, but a new real-pair token.
	replacement.TokenHash = "synthetic-replacement-token"
	s.SessionID = "synthetic-replacement-session"
	if err := db.RegisterDevicePair(ctx, replacement, s); err != nil {
		t.Fatal(err)
	}
	owner := requirePairingOwner(t, db, d.DeviceID)
	s.SessionID = "synthetic-obsolete-session"
	if err := db.CreateSessionForRegistration(ctx, d, s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatal("stale pair snapshot created session", err)
	}
	if err := db.RenewSession(ctx, d, "synthetic-obsolete-renewal", s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatal("stale pair snapshot renewed owner", err)
	}
	if current := requirePairingOwner(t, db, d.DeviceID); current != owner {
		t.Fatal("failed CAS damaged replacement owner")
	}
}

func TestPairingOwnerRollbackDoesNotPoisonRetention(t *testing.T) {
	ctx := context.Background()
	db, d, s := ownerFixture(t)
	q := &QueryRetention{db: db}
	db.queryRetention = q
	if err := db.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	owner := requirePairingOwner(t, db, d.DeviceID)
	d.TokenHash = "synthetic-failing-repair"
	if err := db.RegisterDevicePair(ctx, d, s); err == nil {
		t.Fatal("duplicate session committed")
	}
	if q.poisoned.Load() {
		t.Fatal("known rollback poisoned retention")
	}
	if current := requirePairingOwner(t, db, d.DeviceID); current != owner {
		t.Fatal("failed pairing changed owner")
	}
	current, found, err := db.GetDevice(ctx, d.DeviceID)
	if err != nil || !found || current.TokenHash == d.TokenHash {
		t.Fatal("failed pairing changed credentials", err)
	}
	if err := db.RenewSession(ctx, current, "synthetic-failed-renewal", s); err == nil {
		t.Fatal("duplicate renewal session committed")
	}
	if q.poisoned.Load() {
		t.Fatal("failed renewal poisoned retention")
	}
	requireSessionOwner(t, db, s.SessionID, owner)
}

func TestPairingOwnerRejectsUnknownAndPartialSchemas(t *testing.T) {
	for name, setup := range map[string]string{
		"partial":          `CREATE TABLE pairing_owner_authority_v1(id INTEGER)`,
		"future":           `CREATE TABLE pairing_owner_future_v2(id INTEGER)`,
		"empty_authority":  pairingOwnerSchema,
		"wrong_shape":      strings.Replace(pairingOwnerSchema, "CHECK(version=1)", "CHECK(version=2)", 1),
		"extra_trigger":    pairingOwnerSchema + `CREATE TRIGGER pairing_owner_extra AFTER INSERT ON pairing_owner_devices_v1 BEGIN SELECT 1; END;`,
		"temporary_shadow": `CREATE TEMP TABLE pairing_owner_authority_v1(id INTEGER)`,
	} {
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			db, d, s := ownerFixture(t)
			if _, err := db.Exec(ctx, setup); err != nil {
				t.Fatal(err)
			}
			if _, found, err := db.CurrentPairingOwnerTx(ctx, nil, d.DeviceID); err == nil || found {
				t.Fatal("unknown owner namespace read as legacy")
			}
			if err := db.RegisterDevicePair(ctx, d, s); err == nil {
				t.Fatal("unknown owner namespace repaired by pairing")
			}
			if _, found, err := db.GetDevice(ctx, d.DeviceID); err != nil || found {
				t.Fatal("failed schema validation left device", err)
			}
			if _, found, err := db.GetSession(ctx, s.SessionID); err != nil || found {
				t.Fatal("failed schema validation left session", err)
			}
		})
	}
}

func TestPairingOwnerRealmPersistsAndSeparatesDatabases(t *testing.T) {
	ctx := context.Background()
	_, d, s := ownerFixture(t)
	path := filepath.Join(t.TempDir(), "synthetic-owner.sqlite")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := db.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	owner := requirePairingOwner(t, db, d.DeviceID)
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	db, err = Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	requireSessionOwner(t, db, s.SessionID, owner)
	other, _, _ := ownerFixture(t)
	if err := other.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	if separate := requirePairingOwner(t, other, d.DeviceID); separate.Realm == owner.Realm {
		t.Fatal("different databases shared owner realm")
	}
}

func TestPairingOwnerUnknownCommitPoisonsSharedRetention(t *testing.T) {
	ctx := context.Background()
	_, d, s := ownerFixture(t)
	path := filepath.Join(t.TempDir(), "synthetic-owner-unknown.sqlite")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	base := db.sql.Driver()
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	fail := &atomic.Bool{}
	db.sql = sql.OpenDB(commitCleanupConnector{base: reliableUnknownDriver{base, fail}, dsn: path})
	db.sql.SetMaxOpenConns(1)
	q := &QueryRetention{db: db}
	db.queryRetention = q
	fail.Store(true)
	if err := db.RegisterDevicePair(ctx, d, s); err == nil || !q.poisoned.Load() {
		t.Fatal("uncertain pair commit did not hold shared retention", err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	// Read-only verification of the actual outcome, never an automatic retry.
	db, err = Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	owner := requirePairingOwner(t, db, d.DeviceID)
	requireSessionOwner(t, db, s.SessionID, owner)
}

func TestPairingOwnerPausePreservesOrdinarySessionContinuity(t *testing.T) {
	ctx := context.Background()
	db, d, s := ownerFixture(t)
	if err := db.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	owner := requirePairingOwner(t, db, d.DeviceID)
	if _, err := db.Exec(ctx, `UPDATE devices SET status='paused' WHERE device_id=?`, d.DeviceID); err != nil {
		t.Fatal(err)
	}
	if paused := requirePairingOwner(t, db, d.DeviceID); paused != owner {
		t.Fatal("pause changed pairing owner")
	}
	requireSessionOwner(t, db, s.SessionID, owner)
	// Pause racing a prior active snapshot does not invalidate credentials.
	s.SessionID = "synthetic-paused-active-snapshot"
	if err := db.CreateSessionForRegistration(ctx, d, s); err != nil {
		t.Fatal("active snapshot rejected after pause", err)
	}
	requireSessionOwner(t, db, s.SessionID, owner)
	paused, found, err := db.GetDevice(ctx, d.DeviceID)
	if err != nil || !found || paused.Status != "paused" {
		t.Fatal("missing paused registration", err)
	}
	s.SessionID = "synthetic-paused-new-session"
	if err := db.CreateSessionForRegistration(ctx, paused, s); err != nil {
		t.Fatal("paused registration rejected", err)
	}
	requireSessionOwner(t, db, s.SessionID, owner)
	if pending, found, err := db.GetSession(ctx, s.SessionID); err != nil || !found || pending.State != "pending" {
		t.Fatal("paused session creation bypassed hello", pending, err)
	}
	// Authenticated renewal's existing active-only policy is unchanged.
	s.SessionID = "synthetic-paused-renewal-rejected"
	if err := db.RenewSession(ctx, paused, "synthetic-paused-new-token", s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatal("pause unexpectedly broadened renewal", err)
	}
	if _, err := db.Exec(ctx, `UPDATE devices SET status='active' WHERE device_id=?`, d.DeviceID); err != nil {
		t.Fatal(err)
	}
	s.SessionID = "synthetic-resumed-paused-snapshot"
	if err := db.CreateSessionForRegistration(ctx, paused, s); err != nil {
		t.Fatal("paused snapshot rejected after resume", err)
	}
	requireSessionOwner(t, db, s.SessionID, owner)
	if _, err := db.Exec(ctx, `UPDATE devices SET status='revoked' WHERE device_id=?`, d.DeviceID); err != nil {
		t.Fatal(err)
	}
	if _, found, err := db.CurrentPairingOwnerTx(ctx, nil, d.DeviceID); err == nil || found {
		t.Fatal("revoked registration retained current owner")
	}
	if _, found, err := db.SessionPairingOwner(ctx, s.SessionID, d.DeviceID); err == nil || found {
		t.Fatal("revoked registration retained session owner")
	}
	s.SessionID = "synthetic-revoked-stale-paused-snapshot"
	if err := db.CreateSessionForRegistration(ctx, paused, s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatal("revoked current state accepted paused snapshot", err)
	}
	paused.Status = "revoked"
	if err := db.CreateSessionForRegistration(ctx, paused, s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatal("revoked snapshot accepted", err)
	}
	if _, found, err := db.GetSession(ctx, s.SessionID); err != nil || found {
		t.Fatal("revocation failure created session", err)
	}
}

func TestPairingOwnerLegacyPausedSessionRemainsUnowned(t *testing.T) {
	ctx := context.Background()
	db, d, s := ownerFixture(t)
	d.Status = "paused"
	if err := db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	if err := db.CreateSessionForRegistration(ctx, d, s); err != nil {
		t.Fatal("paused legacy communication rejected", err)
	}
	if _, found, err := db.SessionPairingOwner(ctx, s.SessionID, d.DeviceID); err != nil || found {
		t.Fatal("paused legacy session was enrolled", err)
	}
}

func TestPairingOwnerStandardSessionForeignKeyCascade(t *testing.T) {
	ctx := context.Background()
	db, d, s := ownerFixture(t)
	var foreignKeys int
	if err := db.sql.QueryRow(`PRAGMA foreign_keys`).Scan(&foreignKeys); err != nil || foreignKeys != 1 {
		t.Fatal("standard file DB must enable foreign keys", foreignKeys, err)
	}
	if err := db.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `DELETE FROM device_sessions WHERE session_id=?`, s.SessionID); err != nil {
		t.Fatal(err)
	}
	var count int
	if err := db.sql.QueryRow(`SELECT count(*) FROM pairing_owner_sessions_v1 WHERE session_id=?`, s.SessionID).Scan(&count); err != nil || count != 0 {
		t.Fatal("session deletion did not cascade to owner", count, err)
	}
	_ = requirePairingOwner(t, db, d.DeviceID)
}

func TestPairingOwnerClosedSessionCleanupWithoutForeignKeys(t *testing.T) {
	ctx := context.Background()
	db, err := OpenMem() // Existing supported DSN does not enable FK enforcement.
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var foreignKeys int
	if err := db.sql.QueryRow(`PRAGMA foreign_keys`).Scan(&foreignKeys); err != nil || foreignKeys != 0 {
		t.Fatal("fixture expected default FK-off connection", foreignKeys, err)
	}
	now := time.Date(2026, 11, 8, 9, 0, 0, 0, time.UTC)
	old := now.Add(-31 * 24 * time.Hour)
	d := Device{DeviceID: "synthetic-cleanup-device", Ed25519PublicKey: "synthetic-cleanup-key", DeviceX25519Public: "synthetic-cleanup-x",
		TokenHash: "synthetic-cleanup-token", TokenVersion: 1, Status: "active", PairedAt: old}
	s := Session{SessionID: "synthetic-cleanup-old", DeviceID: d.DeviceID, CreatedAt: old}
	if err := db.RegisterDevicePair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	if err := db.CloseSession(ctx, s.SessionID, old); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"legacy-closed", "fresh-closed", "pending", "open"} {
		s.SessionID = "synthetic-cleanup-" + name
		if err := db.CreateSessionForRegistration(ctx, d, s); err != nil {
			t.Fatal(err)
		}
		switch name {
		case "legacy-closed":
			if _, err := db.Exec(ctx, `UPDATE device_sessions SET state='closed',closed_at=NULL WHERE session_id=?`, s.SessionID); err != nil {
				t.Fatal(err)
			}
		case "fresh-closed":
			if err := db.CloseSession(ctx, s.SessionID, now); err != nil {
				t.Fatal(err)
			}
		case "open":
			if err := db.OpenSession(ctx, s.SessionID, 0, 0, 0, old); err != nil {
				t.Fatal(err)
			}
		}
	}
	// A pre-existing orphan is outside this narrowly scoped cleanup. Do not
	// silently convert routine retention into historical identity migration.
	if _, err := db.Exec(ctx, `INSERT INTO pairing_owner_sessions_v1(session_id,device_id,realm,incarnation)
SELECT 'synthetic-cleanup-preexisting-orphan',device_id,realm,incarnation FROM pairing_owner_devices_v1 WHERE device_id=?`, d.DeviceID); err != nil {
		t.Fatal(err)
	}
	// Owner deletion and session deletion must roll back as one transaction.
	if _, err := db.Exec(ctx, `CREATE TEMP TRIGGER synthetic_reject_session_cleanup BEFORE DELETE ON device_sessions BEGIN SELECT RAISE(ABORT,'synthetic cleanup failure'); END`); err != nil {
		t.Fatal(err)
	}
	if deleted, err := db.CleanupClosedSessions(ctx, now, ClosedSessionRetain); err == nil || deleted != 0 {
		t.Fatal("cleanup fault was not atomic", deleted, err)
	}
	var count int
	if err := db.sql.QueryRow(`SELECT count(*) FROM pairing_owner_sessions_v1`).Scan(&count); err != nil || count != 6 {
		t.Fatal("failed cleanup removed owner rows", count, err)
	}
	if _, err := db.Exec(ctx, `DROP TRIGGER synthetic_reject_session_cleanup`); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `CREATE TEMP TRIGGER synthetic_ignore_session_cleanup BEFORE DELETE ON device_sessions BEGIN SELECT RAISE(IGNORE); END`); err != nil {
		t.Fatal(err)
	}
	if deleted, err := db.CleanupClosedSessions(ctx, now, ClosedSessionRetain); err == nil || deleted != 0 {
		t.Fatal("ignored session deletion lost atomicity", deleted, err)
	}
	if err := db.sql.QueryRow(`SELECT count(*) FROM pairing_owner_sessions_v1`).Scan(&count); err != nil || count != 6 {
		t.Fatal("ignored cleanup removed owner rows", count, err)
	}
	if _, err := db.Exec(ctx, `DROP TRIGGER synthetic_ignore_session_cleanup`); err != nil {
		t.Fatal(err)
	}
	if deleted, err := db.CleanupClosedSessions(ctx, now, ClosedSessionRetain); err != nil || deleted != 2 {
		t.Fatal("wrong cleanup cutoff", deleted, err)
	}
	for _, name := range []string{"old", "legacy-closed", "fresh-closed", "pending", "open", "preexisting-orphan"} {
		id := "synthetic-cleanup-" + name
		want := 1
		if name == "old" || name == "legacy-closed" {
			want = 0
		}
		if err := db.sql.QueryRow(`SELECT count(*) FROM pairing_owner_sessions_v1 WHERE session_id=?`, id).Scan(&count); err != nil || count != want {
			t.Fatal("incorrect owner retention", name, count, err)
		}
		if name != "preexisting-orphan" {
			if err := db.sql.QueryRow(`SELECT count(*) FROM device_sessions WHERE session_id=?`, id).Scan(&count); err != nil || count != want {
				t.Fatal("changed existing session retention", name, count, err)
			}
		}
	}
	if deleted, err := db.CleanupClosedSessions(ctx, now, ClosedSessionRetain); err != nil || deleted != 0 {
		t.Fatal("cleanup not idempotent", deleted, err)
	}
}
