package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// These are STORE-object tests. The fixed fixture IDs are row data, not a
// replacement UUID provider. No scheduler, HTTP handler, server or transport is
// invoked, and no claim of endpoint/scheduler success follows from this suite.
var creationTestNow = time.Date(2030, 1, 2, 3, 4, 5, 0, time.UTC)
var creationTestOwner = strings.Repeat("a", 64)
var creationTestDigest = strings.Repeat("b", 64)

func creationTestKey(at time.Time, n int) string {
	return fmt.Sprintf("cc1.%d.%032x", at.UnixMilli(), n)
}
func creationStoreDB(t *testing.T) (*DB, string) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "synthetic-creation.db")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	if err := db.InsertAPIToken(context.Background(), creationTestOwner, ReservedAdminScopeRobotID, "synthetic-tenant", creationTestNow); err != nil {
		t.Fatal(err)
	}
	return db, path
}
func creationStoreInsert(db *DB, id string) func(*sql.Tx, time.Time) (CronJob, error) {
	return func(tx *sql.Tx, now time.Time) (CronJob, error) {
		j := CronJob{JobID: id, Name: "synthetic-plan", Tenant: "default", Actor: "synthetic-actor", Target: "synthetic-no-device", CommandType: 503, Payload: `{"type":503}`, CronExpr: "0 * * * *", RiskClass: "L0", Enabled: true, CreatedAt: now, NextFireAt: now.Add(time.Hour)}
		ctx := context.Background()
		if err := db.InsertCronJobTx(ctx, tx, j); err != nil {
			return CronJob{}, err
		}
		for _, kind := range []string{"cron_job_created", "admin_cron_job_created"} {
			if err := db.InsertAudit(ctx, tx, kind, id, "synthetic store test", now); err != nil {
				return CronJob{}, err
			}
		}
		return j, nil
	}
}
func creationCounts(t *testing.T, db *DB, jobs, receipts, audits int) {
	t.Helper()
	for table, want := range map[string]int{"cron_jobs": jobs, "cron_creation_receipts": receipts, "audit_log": audits} {
		var got int
		if err := db.sql.QueryRow("SELECT count(*) FROM " + table).Scan(&got); err != nil || got != want {
			t.Fatalf("%s: got=%d want=%d err=%v", table, got, want, err)
		}
	}
}

func TestCronCreationStoreKeyFormat(t *testing.T) {
	key := creationTestKey(creationTestNow, 1)
	if got, err := ParseCronCreationKey(key); err != nil || got != creationTestNow.UnixMilli() {
		t.Fatal(got, err)
	}
	for _, key := range []string{"", " " + key, key + " ", strings.ToUpper(key), "cc1.0." + strings.Repeat("0", 32), "cc1.10000000000000." + strings.Repeat("0", 32), "cc1.99999999999999999999." + strings.Repeat("0", 32), key + "|other"} {
		if _, err := ParseCronCreationKey(key); !errors.Is(err, ErrCronCreationKeyInvalid) {
			t.Fatalf("accepted %q: %v", key, err)
		}
	}
}

func TestCronCreationStoreSingleReceiptAndOwnership(t *testing.T) {
	db, _ := creationStoreDB(t)
	ctx := context.Background()
	clock := func() time.Time { return creationTestNow }
	key := creationTestKey(creationTestNow, 1)
	first, err := db.CreateAuthorizedCronCreation(ctx, creationTestOwner, key, creationTestDigest, clock, creationStoreInsert(db, "synthetic-row-1"))
	if err != nil || first.Replayed || first.Job == nil || first.Receipt.JobID != "synthetic-row-1" {
		t.Fatal(first, err)
	}
	second, err := db.CreateAuthorizedCronCreation(ctx, creationTestOwner, key, creationTestDigest, clock, func(*sql.Tx, time.Time) (CronJob, error) {
		t.Fatal("repeated intent allocated a new job")
		return CronJob{}, nil
	})
	if err != nil || !second.Replayed || second.Receipt != first.Receipt {
		t.Fatal(second, err)
	}
	if _, err = db.CreateAuthorizedCronCreation(ctx, creationTestOwner, key, strings.Repeat("c", 64), clock, creationStoreInsert(db, "forbidden")); !errors.Is(err, ErrCronCreationConflict) {
		t.Fatal(err)
	}
	other := strings.Repeat("d", 64)
	if err = db.InsertAPIToken(ctx, other, ReservedAdminScopeRobotID, "synthetic-tenant", creationTestNow); err != nil {
		t.Fatal(err)
	}
	if _, err = db.CreateAuthorizedCronCreation(ctx, other, key, creationTestDigest, clock, creationStoreInsert(db, "forbidden")); !errors.Is(err, ErrCronCreationOwner) {
		t.Fatal(err)
	}
	if _, err = db.LookupAuthorizedCronCreation(ctx, other, key, clock); !errors.Is(err, ErrCronCreationUnresolved) {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `UPDATE api_tokens SET tenant='changed' WHERE token_hash=?`, creationTestOwner); err != nil {
		t.Fatal(err)
	}
	if _, err = db.CreateAuthorizedCronCreation(ctx, creationTestOwner, key, creationTestDigest, clock, creationStoreInsert(db, "forbidden")); !errors.Is(err, ErrCronCreationOwner) {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `UPDATE api_tokens SET tenant='synthetic-tenant' WHERE token_hash=?`, creationTestOwner); err != nil {
		t.Fatal(err)
	}
	// A consciously distinct intent may create an identical plan.
	if _, err = db.CreateAuthorizedCronCreation(ctx, creationTestOwner, creationTestKey(creationTestNow, 2), creationTestDigest, clock, creationStoreInsert(db, "synthetic-row-2")); err != nil {
		t.Fatal(err)
	}
	creationCounts(t, db, 2, 2, 4)
	var tenant string
	if err = db.sql.QueryRow(`SELECT tenant FROM cron_jobs WHERE job_id='synthetic-row-1'`).Scan(&tenant); err != nil || tenant != "default" {
		t.Fatal("job tenant changed", tenant, err)
	}
}

func TestCronCreationStoreDisabledDeletedNoResurrection(t *testing.T) {
	db, _ := creationStoreDB(t)
	ctx := context.Background()
	clock := func() time.Time { return creationTestNow }
	key := creationTestKey(creationTestNow, 1)
	first, err := db.CreateAuthorizedCronCreation(ctx, creationTestOwner, key, creationTestDigest, clock, creationStoreInsert(db, "synthetic-row"))
	if err != nil {
		t.Fatal(err)
	}
	if err = db.SetCronJobEnabled(ctx, "synthetic-row", false); err != nil {
		t.Fatal(err)
	}
	result, err := db.CreateAuthorizedCronCreation(ctx, creationTestOwner, key, creationTestDigest, clock, creationStoreInsert(db, "forbidden"))
	if err != nil || result.Job == nil || result.Job.Enabled || result.Receipt != first.Receipt {
		t.Fatal(result, err)
	}
	if _, err = db.DeleteCronJob(ctx, "synthetic-row"); err != nil {
		t.Fatal(err)
	}
	result, err = db.CreateAuthorizedCronCreation(ctx, creationTestOwner, key, creationTestDigest, clock, creationStoreInsert(db, "forbidden"))
	if err != nil || result.Job != nil || result.Receipt != first.Receipt {
		t.Fatal(result, err)
	}
	result, err = db.LookupAuthorizedCronCreation(ctx, creationTestOwner, key, clock)
	if err != nil || result.Job != nil || result.Receipt != first.Receipt {
		t.Fatal(result, err)
	}
	if _, err = db.Exec(ctx, `DELETE FROM cron_creation_receipts`); err == nil {
		t.Fatal("receipt deletion allowed")
	}
	if _, err = db.Exec(ctx, `UPDATE cron_creation_receipts SET request_digest=?`, strings.Repeat("f", 64)); err == nil {
		t.Fatal("receipt replacement allowed")
	}
	creationCounts(t, db, 0, 1, 2)
}

func TestCronCreationStoreExpiryAndClock(t *testing.T) {
	db, _ := creationStoreDB(t)
	ctx := context.Background()
	now := creationTestNow
	clock := func() time.Time { return now }
	key := creationTestKey(now, 1)
	if _, err := db.CreateAuthorizedCronCreation(ctx, creationTestOwner, key, creationTestDigest, clock, creationStoreInsert(db, "synthetic-row")); err != nil {
		t.Fatal(err)
	}
	now = now.Add(24 * time.Hour)
	for _, k := range []string{key, creationTestKey(creationTestNow, 2)} {
		if _, err := db.CreateAuthorizedCronCreation(ctx, creationTestOwner, k, creationTestDigest, clock, creationStoreInsert(db, "forbidden")); !errors.Is(err, ErrCronCreationExpired) {
			t.Fatal(err)
		}
	}
	got, err := db.LookupAuthorizedCronCreation(ctx, creationTestOwner, key, clock)
	if err != nil || !got.Expired {
		t.Fatal(got, err)
	}
	// Expiry decisions committed the watermark even though no job was created.
	now = creationTestNow.Add(23 * time.Hour)
	if _, err = db.CreateAuthorizedCronCreation(ctx, creationTestOwner, creationTestKey(creationTestNow, 3), creationTestDigest, clock, creationStoreInsert(db, "forbidden")); !errors.Is(err, ErrCronCreationTime) {
		t.Fatal(err)
	}
	now = creationTestNow.Add(25 * time.Hour)
	if _, err = db.CreateAuthorizedCronCreation(ctx, creationTestOwner, creationTestKey(now.Add(time.Millisecond), 4), creationTestDigest, clock, creationStoreInsert(db, "forbidden")); !errors.Is(err, ErrCronCreationTime) {
		t.Fatal(err)
	}
	now = now.Add(-time.Millisecond)
	if _, err = db.AuthorizedCronCreationTime(ctx, creationTestOwner, clock); !errors.Is(err, ErrCronCreationTime) {
		t.Fatal("future rejection lost watermark", err)
	}
	creationCounts(t, db, 1, 1, 2)
}

func TestCronCreationStoreAtomicWrites(t *testing.T) {
	for _, point := range []string{"job", "first-audit", "second-audit", "receipt", "commit"} {
		t.Run(point, func(t *testing.T) {
			db, _ := creationStoreDB(t)
			ctx := context.Background()
			now := creationTestNow
			clock := func() time.Time { return now }
			triggers := map[string]string{
				"job":          `CREATE TRIGGER synthetic_fail BEFORE INSERT ON cron_jobs BEGIN SELECT RAISE(ABORT,'synthetic failure'); END`,
				"first-audit":  `CREATE TRIGGER synthetic_fail BEFORE INSERT ON audit_log WHEN NEW.kind='cron_job_created' BEGIN SELECT RAISE(ABORT,'synthetic failure'); END`,
				"second-audit": `CREATE TRIGGER synthetic_fail BEFORE INSERT ON audit_log WHEN NEW.kind='admin_cron_job_created' BEGIN SELECT RAISE(ABORT,'synthetic failure'); END`,
				"receipt":      `CREATE TRIGGER synthetic_fail BEFORE INSERT ON cron_creation_receipts BEGIN SELECT RAISE(ABORT,'synthetic failure'); END`,
			}
			if q := triggers[point]; q != "" {
				if _, err := db.Exec(ctx, q); err != nil {
					t.Fatal(err)
				}
			}
			insert := creationStoreInsert(db, "synthetic-row")
			if point == "commit" {
				if _, err := db.Exec(ctx, `CREATE TABLE synthetic_parent(id INTEGER PRIMARY KEY); CREATE TABLE synthetic_child(id INTEGER REFERENCES synthetic_parent(id) DEFERRABLE INITIALLY DEFERRED)`); err != nil {
					t.Fatal(err)
				}
				base := insert
				insert = func(tx *sql.Tx, at time.Time) (CronJob, error) {
					j, err := base(tx, at)
					if err == nil {
						_, err = tx.ExecContext(ctx, `INSERT INTO synthetic_child VALUES(1)`)
					}
					return j, err
				}
			}
			result, err := db.CreateAuthorizedCronCreation(ctx, creationTestOwner, creationTestKey(now, 1), creationTestDigest, clock, insert)
			if err == nil || result.Receipt.JobID != "" {
				t.Fatal("failure reported a receipt", result, err)
			}
			creationCounts(t, db, 0, 0, 0)
			if point != "commit" {
				now = now.Add(-time.Millisecond)
				if _, err = db.AuthorizedCronCreationTime(ctx, creationTestOwner, clock); !errors.Is(err, ErrCronCreationTime) {
					t.Fatal("failed callback lost watermark", err)
				}
			}
		})
	}
}

func TestCronCreationStoreConcurrentHandles(t *testing.T) {
	db, path := creationStoreDB(t)
	other, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer other.Close()
	clock := func() time.Time { return creationTestNow }
	key := creationTestKey(creationTestNow, 1)
	ctx := context.Background()
	var wg sync.WaitGroup
	wg.Add(2)
	start := make(chan struct{})
	results := make(chan CronCreationResult, 2)
	errs := make(chan error, 2)
	for i, d := range []*DB{db, other} {
		go func(d *DB, n int) {
			defer wg.Done()
			<-start
			r, e := d.CreateAuthorizedCronCreation(ctx, creationTestOwner, key, creationTestDigest, clock, creationStoreInsert(d, fmt.Sprintf("synthetic-row-%d", n)))
			results <- r
			errs <- e
		}(d, i)
	}
	close(start)
	wg.Wait()
	close(results)
	close(errs)
	for e := range errs {
		if e != nil {
			t.Fatal(e)
		}
	}
	ids := map[string]bool{}
	replayed := 0
	for r := range results {
		ids[r.Receipt.JobID] = true
		if r.Replayed {
			replayed++
		}
	}
	if len(ids) != 1 || replayed != 1 {
		t.Fatal(ids, replayed)
	}
	creationCounts(t, db, 1, 1, 2)
}

func TestCronCreationStoreSchemaIntegrity(t *testing.T) {
	for _, damage := range []string{`DROP TABLE cron_creation_receipts`, `DROP TRIGGER cron_creation_clock_no_delete; DELETE FROM cron_creation_clock`, `DROP TRIGGER cron_creation_receipt_no_delete`} {
		t.Run(damage, func(t *testing.T) {
			db, path := creationStoreDB(t)
			if _, err := db.Exec(context.Background(), damage); err != nil {
				t.Fatal(err)
			}
			if err := db.Close(); err != nil {
				t.Fatal(err)
			}
			opened, err := Open(path)
			if err == nil {
				opened.Close()
				t.Fatal("v6 corruption silently repaired")
			}
		})
	}
}

func TestCronCreationStoreRevocation(t *testing.T) {
	db, path := creationStoreDB(t)
	ctx := context.Background()
	other, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer other.Close()
	tx, err := db.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, `UPDATE api_tokens SET status='revoked' WHERE token_hash=?`, creationTestOwner); err != nil {
		t.Fatal(err)
	}
	ready := make(chan struct{})
	done := make(chan error, 1)
	go func() {
		close(ready)
		_, e := other.CreateAuthorizedCronCreation(ctx, creationTestOwner, creationTestKey(creationTestNow, 1), creationTestDigest, func() time.Time { return creationTestNow }, creationStoreInsert(other, "forbidden"))
		done <- e
	}()
	<-ready
	if err = tx.Commit(); err != nil {
		t.Fatal(err)
	}
	select {
	case err = <-done:
		if !errors.Is(err, ErrAdminMutationUnauthorized) {
			t.Fatal(err)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("writer did not finish")
	}
	creationCounts(t, db, 0, 0, 0)
}
