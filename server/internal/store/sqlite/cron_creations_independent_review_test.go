package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"testing"
	"time"
)

// Independent store-only review checks. These never call scheduler preparation,
// the production UUID allocator, an HTTP handler, a server, or a transport.
func TestCronCreationStoreIndependentWriterLockBeforeClock(t *testing.T) {
	db, path := creationStoreDB(t)
	other, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer other.Close()
	// The second handle has one connection. Bound both SQLite lock waiting and
	// the context; the test does not rely on a goroutine-start or sleep barrier.
	if _, err = other.Exec(context.Background(), `PRAGMA busy_timeout=50`); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	blocker, err := db.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer blocker.Rollback()
	if _, err = blocker.ExecContext(ctx, `UPDATE api_tokens SET last_used_ms=last_used_ms WHERE token_hash=?`, creationTestOwner); err != nil {
		t.Fatal(err)
	}
	clockCalls, createCalls := 0, 0
	clock := func() time.Time {
		clockCalls++
		return creationTestNow
	}
	result, err := other.CreateAuthorizedCronCreation(ctx, creationTestOwner,
		creationTestKey(creationTestNow, 7), creationTestDigest, clock,
		func(*sql.Tx, time.Time) (CronJob, error) {
			createCalls++
			return CronJob{}, errors.New("independent review callback must not run")
		})
	if err == nil || result.Receipt.JobID != "" {
		t.Fatal("blocked writer returned success", result, err)
	}
	if !errors.Is(err, context.DeadlineExceeded) && !strings.Contains(strings.ToLower(err.Error()), "locked") && !strings.Contains(err.Error(), "SQLITE_BUSY") {
		t.Fatal("expected a bounded writer-lock failure", err)
	}
	if clockCalls != 0 || createCalls != 0 {
		t.Fatalf("sampled before writer lock: clock=%d create=%d", clockCalls, createCalls)
	}
	if err = blocker.Rollback(); err != nil {
		t.Fatal(err)
	}
	creationCounts(t, db, 0, 0, 0)
	// After the real lock is released, the same authenticated store boundary
	// can sample time. This remains a capability/store call, never creation.
	unblocked, cancelUnblocked := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancelUnblocked()
	if _, err = other.AuthorizedCronCreationTime(unblocked, creationTestOwner, clock); err != nil || clockCalls != 1 {
		t.Fatal("store did not resume after lock release", clockCalls, err)
	}
}

func creationReviewSchema(t *testing.T, db *DB) string {
	t.Helper()
	rows, err := db.sql.Query(`SELECT type,name,tbl_name,COALESCE(sql,'') FROM sqlite_master ORDER BY type,name`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var objects []string
	for rows.Next() {
		var kind, name, table, ddl string
		if err = rows.Scan(&kind, &name, &table, &ddl); err != nil {
			t.Fatal(err)
		}
		objects = append(objects, strings.Join([]string{kind, name, table, ddl}, "\x00"))
	}
	if err = rows.Err(); err != nil {
		t.Fatal(err)
	}
	return strings.Join(objects, "\n")
}

func TestCronCreationStoreIndependentMigrationRollback(t *testing.T) {
	for _, point := range []string{"version-marker", "object-conflict"} {
		t.Run(point, func(t *testing.T) {
			db, _ := creationStoreDB(t)
			// Only this newly allocated synthetic fixture is converted to its
			// v5 baseline. No production database or executable is involved.
			// v7+（及后续）登记一并回退：基线必须停在纯 v5，migrateCronCreations
			// 才从 v5 起步走完整迁移+回滚路径。
			_, err := db.Exec(context.Background(), `
DROP TRIGGER cron_creation_receipt_no_update;
DROP TRIGGER cron_creation_receipt_no_delete;
DROP TRIGGER cron_creation_clock_no_delete;
DROP TRIGGER cron_creation_clock_no_rewind;
DROP TABLE cron_creation_receipts;
DROP TABLE cron_creation_clock;
DELETE FROM schema_migrations WHERE version IN (6,7,8,9,10,11);`)
			if err != nil {
				t.Fatal(err)
			}
			if point == "version-marker" {
				_, err = db.Exec(context.Background(), `CREATE TRIGGER independent_fail_v6 BEFORE INSERT ON schema_migrations WHEN NEW.version=6 BEGIN SELECT RAISE(ABORT,'independent v6 marker failure'); END`)
			} else {
				_, err = db.Exec(context.Background(), `CREATE TABLE cron_creation_clock(fixture TEXT)`)
			}
			if err != nil {
				t.Fatal(err)
			}
			before := creationReviewSchema(t, db)
			if err = db.migrateCronCreations(); err == nil {
				t.Fatal("v6 failure was silently accepted")
			}
			if point == "version-marker" && !strings.Contains(err.Error(), "independent v6 marker failure") {
				t.Fatal("did not reach injected marker failure", err)
			}
			var version, markerCount int
			if err = db.sql.QueryRow(`SELECT MAX(version),sum(CASE WHEN version=6 THEN 1 ELSE 0 END) FROM schema_migrations`).Scan(&version, &markerCount); err != nil || version != 5 || markerCount != 0 {
				t.Fatal("partial migration marker", version, markerCount, err)
			}
			if after := creationReviewSchema(t, db); after != before {
				t.Fatal("migration changed the preexisting schema after failure")
			}
			// Assert the complete v6 object set, not only one table or marker.
			for _, name := range []string{"cron_creation_receipts", "cron_creation_clock", "cron_creation_receipt_no_update", "cron_creation_receipt_no_delete", "cron_creation_clock_no_delete", "cron_creation_clock_no_rewind"} {
				var got int
				want := 0
				if point == "object-conflict" && name == "cron_creation_clock" {
					want = 1 // The original conflicting fixture must be preserved.
				}
				if err = db.sql.QueryRow(`SELECT count(*) FROM sqlite_master WHERE name=?`, name).Scan(&got); err != nil || got != want {
					t.Fatal("partial v6 object", name, got, want, err)
				}
			}
		})
	}
}

func TestCronCreationStoreIndependentReopenReceipt(t *testing.T) {
	db, path := creationStoreDB(t)
	ctx := context.Background()
	key := creationTestKey(creationTestNow, 8)
	clock := func() time.Time { return creationTestNow }
	first, err := db.CreateAuthorizedCronCreation(ctx, creationTestOwner, key,
		creationTestDigest, clock, creationStoreInsert(db, "independent-synthetic-row"))
	if err != nil {
		t.Fatal(err)
	}
	if err = db.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	called := false
	second, err := reopened.CreateAuthorizedCronCreation(ctx, creationTestOwner,
		key, creationTestDigest, clock, func(*sql.Tx, time.Time) (CronJob, error) {
			called = true
			return CronJob{}, errors.New("reopened receipt must not allocate")
		})
	if err != nil || called || !second.Replayed || second.Receipt != first.Receipt {
		t.Fatal("reopen lost creation identity", second, called, err)
	}
	creationCounts(t, reopened, 1, 1, 2)
}
