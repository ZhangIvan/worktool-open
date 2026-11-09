package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"
)

// These tests use real store transactions and isolated synthetic hashes, never
// credentials usable by a running service, a device, or a production database.
func recoveryFixture(t *testing.T) (*DB, Device, Session) {
	t.Helper()
	db, err := OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	d := Device{DeviceID: "synthetic-recovery", Ed25519PublicKey: "synthetic-key", DeviceX25519Public: "synthetic-x",
		TokenHash: "synthetic-hash-1", TokenVersion: 1, Status: "active", PairedAt: time.Unix(100, 0)}
	s := Session{SessionID: "synthetic-session-1", DeviceID: d.DeviceID, CreatedAt: time.Unix(100, 0)}
	return db, d, s
}

func TestRecoveryIdentityFreshPairAndRePair(t *testing.T) {
	db, d, s := recoveryFixture(t)
	ctx := context.Background()
	first, err := db.RegisterRecoveryPair(ctx, d, s)
	if err != nil {
		t.Fatal(err)
	}
	if first.TokenVersion != 1 || first.PreviousTokenVersion != 0 || !validRecoveryIdentifier(first.Realm) || !validRecoveryIdentifier(first.PairingIncarnation) {
		t.Fatal(first)
	}
	s.SessionID = "synthetic-session-repair"
	d.TokenHash = "synthetic-hash-repair"
	second, err := db.RegisterRecoveryPair(ctx, d, s)
	if err != nil {
		t.Fatal(err)
	}
	if second.Realm != first.Realm || second.PairingIncarnation == first.PairingIncarnation {
		t.Fatal("re-pair inherited identity")
	}
	old, err := db.RecoveryIdentityFor(ctx, d.DeviceID, "synthetic-hash-1", 1)
	if err != nil || old != nil {
		t.Fatalf("stale pairing accepted: %+v %v", old, err)
	}
}

func TestRecoveryIdentityLegacyNeverEnrolled(t *testing.T) {
	db, d, s := recoveryFixture(t)
	ctx := context.Background()
	if err := db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	if err := db.RenewSession(ctx, d, "synthetic-renew", s); err != nil {
		t.Fatal(err)
	}
	id, err := db.RecoveryIdentityFor(ctx, d.DeviceID, "synthetic-renew", 2)
	if err != nil || id != nil {
		t.Fatalf("legacy enrolled: %+v %v", id, err)
	}
	present, err := recoverySchemaPresent(ctx, db.sql)
	if err != nil || present {
		t.Fatal("legacy created authority")
	}
}

func TestRecoveryIdentityRenewalCASAndFailureAtomicity(t *testing.T) {
	db, d, s := recoveryFixture(t)
	ctx := context.Background()
	first, err := db.RegisterRecoveryPair(ctx, d, s)
	if err != nil {
		t.Fatal(err)
	}
	// A duplicate session fails after the credential/identity UPDATEs. Both roll back.
	if err := db.RenewSession(ctx, d, "synthetic-failed", s); err == nil {
		t.Fatal("duplicate session unexpectedly committed")
	}
	unchanged, err := db.RecoveryIdentityFor(ctx, d.DeviceID, d.TokenHash, 1)
	if err != nil || unchanged == nil || *unchanged != first {
		t.Fatalf("partial commit: %+v %v", unchanged, err)
	}
	s.SessionID = "synthetic-session-2"
	if err := db.RenewSession(ctx, d, "synthetic-hash-2", s); err != nil {
		t.Fatal(err)
	}
	renewed, err := db.RecoveryIdentityFor(ctx, d.DeviceID, "synthetic-hash-2", 2)
	if err != nil || renewed == nil || renewed.PairingIncarnation != first.PairingIncarnation || renewed.PreviousTokenVersion != 1 {
		t.Fatalf("lost continuity: %+v %v", renewed, err)
	}
	s.SessionID = "synthetic-stale"
	if err := db.RenewSession(ctx, d, "synthetic-stale", s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatalf("stale CAS: %v", err)
	}
	if id, err := db.RecoveryIdentityFor(ctx, "wrong-device", "synthetic-hash-2", 2); err != nil || id != nil {
		t.Fatal("wrong device accepted")
	}
	if id, err := db.RecoveryIdentityFor(ctx, d.DeviceID, "synthetic-hash-2", 1); err != nil || id != nil {
		t.Fatal("version rollback accepted")
	}
}

func TestRecoveryIdentityPairFailureAndUnsupportedRotation(t *testing.T) {
	db, d, s := recoveryFixture(t)
	ctx := context.Background()
	first, err := db.RegisterRecoveryPair(ctx, d, s)
	if err != nil {
		t.Fatal(err)
	}
	d.TokenHash = "synthetic-repair"
	if _, err := db.RegisterRecoveryPair(ctx, d, s); err == nil {
		t.Fatal("duplicate session accepted")
	}
	id, err := db.RecoveryIdentityFor(ctx, d.DeviceID, "synthetic-hash-1", 1)
	if err != nil || id == nil || *id != first {
		t.Fatal("failed repair changed binding")
	}
	// A legacy writer is not continuity, even if it increases tokenVersion.
	d.TokenVersion = 2
	if err := db.UpsertDevice(ctx, d); err != nil {
		t.Fatal(err)
	}
	if id, err := db.RecoveryIdentityFor(ctx, d.DeviceID, d.TokenHash, 2); err != nil || id != nil {
		t.Fatal("unsupported rotation inherited binding")
	}
}

func TestRecoveryIdentityPersistedRealmAndSeparateDatabase(t *testing.T) {
	_, d, s := recoveryFixture(t)
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "synthetic-recovery.sqlite")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	first, err := db.RegisterRecoveryPair(ctx, d, s)
	if err != nil {
		t.Fatal(err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	db, err = Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	id, err := db.RecoveryIdentityFor(ctx, d.DeviceID, d.TokenHash, 1)
	if err != nil || id == nil || *id != first {
		t.Fatal("identity did not survive reopen")
	}
	other, _, _ := recoveryFixture(t)
	second, err := other.RegisterRecoveryPair(ctx, d, s)
	if err != nil {
		t.Fatal(err)
	}
	if second.Realm == first.Realm {
		t.Fatal("different database reused realm")
	}
}

func TestRecoveryIdentityOldSnapshotAfterRepair(t *testing.T) {
	db, d, s := recoveryFixture(t)
	ctx := context.Background()
	if _, err := db.RegisterRecoveryPair(ctx, d, s); err != nil {
		t.Fatal(err)
	}
	repaired := d
	repaired.TokenHash = "synthetic-repaired"
	s.SessionID = "synthetic-repaired-session"
	current, err := db.RegisterRecoveryPair(ctx, repaired, s)
	if err != nil {
		t.Fatal(err)
	}
	s.SessionID = "synthetic-old-snapshot"
	if err := db.RenewSession(ctx, d, "synthetic-obsolete", s); !errors.Is(err, ErrCredentialChanged) {
		t.Fatalf("old pair CAS accepted: %v", err)
	}
	id, err := db.RecoveryIdentityFor(ctx, d.DeviceID, repaired.TokenHash, 1)
	if err != nil || id == nil || *id != current {
		t.Fatal("stale renew damaged new pair")
	}
}

func TestRecoveryIdentityPartialSchemaDoesNotRepair(t *testing.T) {
	db, d, s := recoveryFixture(t)
	ctx := context.Background()
	if _, err := db.Exec(ctx, `CREATE TABLE recovery_authority(id INTEGER)`); err != nil {
		t.Fatal(err)
	}
	if _, err := db.RecoveryIdentityFor(ctx, d.DeviceID, d.TokenHash, 1); err == nil {
		t.Fatal("partial schema accepted")
	}
	if _, err := db.RegisterRecoveryPair(ctx, d, s); err == nil {
		t.Fatal("partial schema repaired by pairing")
	}
	var count int
	if err := db.sql.QueryRow(`SELECT count(*) FROM sqlite_master WHERE name='recovery_pairings'`).Scan(&count); err != nil || count != 0 {
		t.Fatal("partial schema was changed")
	}
}

func TestRecoveryIdentityUnknownCommitReturnsNoAssertion(t *testing.T) {
	_, d, s := recoveryFixture(t)
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "synthetic-unknown.sqlite")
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
	fail.Store(true)
	identity, err := db.RegisterRecoveryPair(ctx, d, s)
	if err == nil || identity != (RecoveryIdentity{}) {
		t.Fatal("uncertain commit published identity", identity, err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	// Inspection only, no automatic retry: the commit actually happened.
	db, err = Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	id, err := db.RecoveryIdentityFor(ctx, d.DeviceID, d.TokenHash, 1)
	if err != nil || id == nil {
		t.Fatal("lost actual committed identity", err)
	}
}
