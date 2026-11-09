package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

func reliableStore(t *testing.T) (*DB, *ReliableInbox) {
	t.Helper()
	db, e := OpenMem()
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { db.Close() })
	in, e := db.OpenSyntheticReliableInbox(context.Background(), DefaultReliableLimits())
	if e != nil {
		t.Fatal(e)
	}
	return db, in
}
func syntheticRecord(id string) ReliableRecord {
	return ReliableRecord{LogicalBytes: 128, Scope: "synthetic", DeviceID: "synthetic-device", EventID: id, Identity: "immutable " + id, Payload: `[{"type":301}]`, Receipt: "durable " + id}
}
func noValidation(*sql.Tx) error { return nil }
func TestReliableStoreCapacityConflictConcurrent(t *testing.T) {
	ctx := context.Background()
	db, in := reliableStore(t)
	in.limits.MaxRows = 2
	in.limits.MaxDeviceRows = 2
	var wg sync.WaitGroup
	errs := make(chan error, 16)
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, e := in.Admit(ctx, syntheticRecord("same"), time.Now(), noValidation)
			errs <- e
		}()
	}
	wg.Wait()
	close(errs)
	for e := range errs {
		if e != nil {
			t.Fatal(e)
		}
	}
	bad := syntheticRecord("same")
	bad.Payload = `[{"type":302}]`
	if ack, e := in.Admit(ctx, bad, time.Now(), noValidation); !errors.Is(e, ErrReliableConflict) || ack != "" {
		t.Fatalf("conflict ack=%q e=%v", ack, e)
	}
	if _, e := in.Admit(ctx, syntheticRecord("two"), time.Now(), noValidation); e != nil {
		t.Fatal(e)
	}
	if ack, e := in.Admit(ctx, syntheticRecord("three"), time.Now(), noValidation); !errors.Is(e, ErrReliableFull) || ack != "" {
		t.Fatalf("capacity ack=%q e=%v", ack, e)
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM reliable_inbox_v1`)
	if e != nil || rows[0][0] != "2" {
		t.Fatal(rows, e)
	}
	if _, e := in.Admit(ctx, syntheticRecord("same"), time.Now(), noValidation); e != nil {
		t.Fatal("existing receipt unavailable at capacity", e)
	}
}
func TestReliableStoreFileReopenAndDefaultDisabled(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "synthetic.db")
	db, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM sqlite_master WHERE name LIKE 'reliable_%'`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal("default changed namespace", rows, e)
	}
	in, e := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
	if e != nil {
		t.Fatal(e)
	}
	r := syntheticRecord("retained")
	if _, e = in.Admit(ctx, r, time.Now(), noValidation); e != nil {
		t.Fatal(e)
	}
	if e = db.Close(); e != nil {
		t.Fatal(e)
	}
	db, e = Open(path)
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	rows, e = db.QueryDump(ctx, `SELECT state,payload,receipt FROM reliable_inbox_v1`)
	if e != nil || rows[0][0] != "PENDING" || rows[0][1] != r.Payload || rows[0][2] != r.Receipt {
		t.Fatal(rows, e)
	}
	in, e = db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
	if e != nil {
		t.Fatal(e)
	}
	if ack, e := in.Admit(ctx, r, time.Now(), noValidation); e != nil || ack != r.Receipt {
		t.Fatal(ack, e)
	}
	if _, e = in.ProcessOne(ctx, time.Now(), func(tx *sql.Tx, r ReliableRecord) error {
		return db.InsertAudit(ctx, tx, "synthetic", r.EventID, "effect", time.Now())
	}); e != nil {
		t.Fatal(e)
	}
	if ok, e := in.ProcessOne(ctx, time.Now(), noApply); e != nil || ok {
		t.Fatal("repeated done", ok, e)
	}
}
func noApply(*sql.Tx, ReliableRecord) error { return nil }
func TestReliableStoreCommitFailurePoisonsOwner(t *testing.T) {
	ctx := context.Background()
	db, in := reliableStore(t)
	if _, e := db.Exec(ctx, `PRAGMA foreign_keys=ON; CREATE TABLE synthetic_parent(id INTEGER PRIMARY KEY); CREATE TABLE synthetic_child(id INTEGER REFERENCES synthetic_parent(id) DEFERRABLE INITIALLY DEFERRED); CREATE TRIGGER synthetic_commit_fault AFTER INSERT ON reliable_inbox_v1 BEGIN INSERT INTO synthetic_child(id) VALUES(123); END;`); e != nil {
		t.Fatal(e)
	}
	if ack, e := in.Admit(ctx, syntheticRecord("uncertain"), time.Now(), noValidation); e == nil || ack != "" {
		t.Fatal("commit failure ACK", ack, e)
	}
	if _, e := in.Admit(ctx, syntheticRecord("later"), time.Now(), noValidation); e == nil {
		t.Fatal("uncertain owner reused")
	}
	if ok, e := in.ProcessOne(ctx, time.Now(), noApply); e == nil || ok {
		t.Fatal("uncertain worker reused", ok, e)
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM reliable_inbox_v1`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal(rows, e)
	}
}
func TestReliableStoreZeroRowsAndSyncFailClosed(t *testing.T) {
	ctx := context.Background()
	db, in := reliableStore(t)
	r := syntheticRecord("zero")
	if _, e := in.Admit(ctx, r, time.Now(), noValidation); e != nil {
		t.Fatal(e)
	}
	if _, e := db.Exec(ctx, `CREATE TRIGGER synthetic_ignore BEFORE UPDATE ON reliable_inbox_v1 WHEN NEW.state='DONE' BEGIN SELECT RAISE(IGNORE); END;`); e != nil {
		t.Fatal(e)
	}
	if _, e := in.ProcessOne(ctx, time.Now(), func(tx *sql.Tx, r ReliableRecord) error {
		return db.InsertAudit(ctx, tx, "synthetic", r.EventID, "must roll back", time.Now())
	}); e == nil {
		t.Fatal("zero row done succeeded")
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE kind='synthetic'`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal(rows, e)
	}
	if _, e = db.Exec(ctx, `PRAGMA synchronous=NORMAL`); e != nil {
		t.Fatal(e)
	}
	if ack, e := in.Admit(ctx, r, time.Now(), noValidation); e == nil || ack != "" {
		t.Fatal("NORMAL accepted", ack, e)
	}
}
func TestReliableStoreRejectsWrongSchema(t *testing.T) {
	db, e := OpenMem()
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	ctx := context.Background()
	if _, e = db.Exec(ctx, `CREATE TABLE reliable_inbox_v1(scope,device_id,event_id,identity,payload,receipt,state,attempts,next_attempt,created_at,last_error)`); e != nil {
		t.Fatal(e)
	}
	if _, e = db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits()); e == nil {
		t.Fatal("unknown shape accepted")
	}
}

func TestReliableStoreRejectsFileNoJournal(t *testing.T) {
	for _, mode := range []string{"OFF", "MEMORY"} {
		t.Run(mode, func(t *testing.T) {
			ctx := context.Background()
			db, err := Open(filepath.Join(t.TempDir(), "synthetic.db"))
			if err != nil {
				t.Fatal(err)
			}
			defer db.Close()
			if _, err = db.Exec(ctx, "PRAGMA journal_mode="+mode); err != nil {
				t.Fatal(err)
			}
			if _, err = db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits()); err == nil {
				t.Fatal("unsafe file journal enabled")
			}
			rows, err := db.QueryDump(ctx, `SELECT count(*) FROM sqlite_master WHERE name LIKE 'reliable_%'`)
			if err != nil || rows[0][0] != "0" {
				t.Fatal("unsafe schema writes", rows, err)
			}
		})
	}
}
func TestReliableStoreDeviceByteCapAndHold(t *testing.T) {
	ctx := context.Background()
	db, in := reliableStore(t)
	r := syntheticRecord("first")
	in.limits.MaxDeviceBytes = int64(len(r.Identity) + len(r.Payload) + len(r.Receipt))
	in.limits.MaxAttempts = 1
	if _, err := in.Admit(ctx, r, time.Now(), noValidation); err != nil {
		t.Fatal(err)
	}
	if _, err := in.Admit(ctx, syntheticRecord("other"), time.Now(), noValidation); !errors.Is(err, ErrReliableFull) {
		t.Fatal(err)
	}
	if n, err := in.ProcessOne(ctx, time.Now(), func(*sql.Tx, ReliableRecord) error { return errors.New("synthetic failure") }); !n || err == nil {
		t.Fatal(n, err)
	}
	rows, err := db.QueryDump(ctx, `SELECT state,payload,receipt FROM reliable_inbox_v1`)
	if err != nil || rows[0][0] != "HELD" || rows[0][1] != r.Payload || rows[0][2] != r.Receipt {
		t.Fatal(rows, err)
	}
}

func TestReliableStoreRejectsFutureNamespaceAndCorruptRow(t *testing.T) {
	ctx := context.Background()
	db, in := reliableStore(t)
	if _, err := in.Admit(ctx, syntheticRecord("corrupt"), time.Now(), noValidation); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `UPDATE reliable_inbox_v1 SET attempts=-1`); err != nil {
		t.Fatal(err)
	}
	if _, err := in.ProcessOne(ctx, time.Now(), noApply); err == nil {
		t.Fatal("negative attempts became retryable")
	}
	if _, err := db.Exec(ctx, `CREATE TABLE reliable_inbox_v2(id INTEGER)`); err != nil {
		t.Fatal(err)
	}
	if _, err := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits()); err == nil {
		t.Fatal("future reliable namespace accepted")
	}
}
