package sqlite

import (
	"context"
	"database/sql"
	"path/filepath"
	"testing"
	"time"
)

func TestCronRevisionSurvivesABAAndRecreation(t *testing.T) {
	db := openTestDB(t)
	ctx := context.Background()
	j := CronJob{JobID: "synthetic-revision", Target: "synthetic", CommandType: 203, Payload: `{"type":203}`, CronExpr: "* * * * *", Enabled: true, NextFireAt: time.Now(), CreatedAt: time.Now()}
	if e := db.InsertCronJobTx(ctx, nil, j); e != nil {
		t.Fatal(e)
	}
	revision := func() string {
		rows, e := db.QueryDump(ctx, `SELECT revision FROM cron_job_versions WHERE job_id='synthetic-revision'`)
		if e != nil {
			t.Fatal(e)
		}
		return rows[0][0]
	}
	if revision() != "1" {
		t.Fatal("initial revision")
	}
	if e := db.SetCronJobEnabled(ctx, j.JobID, false); e != nil {
		t.Fatal(e)
	}
	if e := db.SetCronJobEnabled(ctx, j.JobID, true); e != nil {
		t.Fatal(e)
	}
	if revision() != "3" {
		t.Fatal("ABA revision")
	}
	if _, e := db.DeleteCronJob(ctx, j.JobID); e != nil {
		t.Fatal(e)
	}
	if e := db.InsertCronJobTx(ctx, nil, j); e != nil {
		t.Fatal(e)
	}
	if revision() != "5" {
		t.Fatal("recreated revision reset")
	}
}
func TestCronFutureSchemaRejectedWithoutMigrationWrites(t *testing.T) {
	path := filepath.Join(t.TempDir(), "future.db")
	db, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = db.Exec(context.Background(), `INSERT INTO schema_migrations VALUES(99,123); DROP TRIGGER cron_revision_insert`); e != nil {
		t.Fatal(e)
	}
	db.Close()
	if reopened, e := Open(path); e == nil {
		reopened.Close()
		t.Fatal("future schema accepted")
	}
	// Raw connection inspection verifies Open did not recreate the removed trigger.
	// Open cannot be used for the future version by design.
	raw, e := openRawCronDB(path)
	if e != nil {
		t.Fatal(e)
	}
	defer raw.Close()
	var n int
	if e = raw.QueryRow(`SELECT count(*) FROM sqlite_master WHERE type='trigger' AND name='cron_revision_insert'`).Scan(&n); e != nil || n != 0 {
		t.Fatalf("future schema mutated %d %v", n, e)
	}
}

func openRawCronDB(path string) (*sql.DB, error) { return sql.Open("sqlite", path) }

func TestCronMigrationOriginDistinguishesNewJobs(t *testing.T) {
	path := filepath.Join(t.TempDir(), "legacy.db")
	raw, e := openRawCronDB(path)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = raw.Exec(schema); e != nil {
		t.Fatal(e)
	}
	if _, e = raw.Exec(`INSERT INTO schema_migrations VALUES(4,1); INSERT INTO cron_jobs(job_id,target,command_type,payload,cron_expr,next_fire_ms,created_ms) VALUES('old','synthetic',203,'{"type":203}','* * * * *',1,1)`); e != nil {
		t.Fatal(e)
	}
	raw.Close()
	db, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	j := CronJob{JobID: "new", Target: "synthetic", CommandType: 203, Payload: `{"type":203}`, CronExpr: "* * * * *", Enabled: true, NextFireAt: time.UnixMilli(1), CreatedAt: time.UnixMilli(1)}
	if e = db.InsertCronJobTx(context.Background(), nil, j); e != nil {
		t.Fatal(e)
	}
	db.Close()
	db, e = Open(path)
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	rows, e := db.QueryDump(context.Background(), `SELECT job_id,legacy_origin FROM cron_job_versions ORDER BY job_id`)
	if e != nil || len(rows) != 2 || rows[0][0] != "new" || rows[0][1] != "0" || rows[1][0] != "old" || rows[1][1] != "1" {
		t.Fatalf("origin not preserved %+v %v", rows, e)
	}
}

func TestCronDraftV5MissingOriginRejectedWithoutWrites(t *testing.T) {
	path := filepath.Join(t.TempDir(), "draft.db")
	raw, e := openRawCronDB(path)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = raw.Exec(schema); e != nil {
		t.Fatal(e)
	}
	if _, e = raw.Exec(`INSERT INTO schema_migrations VALUES(5,1); CREATE TABLE cron_job_versions(job_id TEXT PRIMARY KEY,revision INTEGER NOT NULL)`); e != nil {
		t.Fatal(e)
	}
	raw.Close()
	if db, e := Open(path); e == nil {
		db.Close()
		t.Fatal("draft v5 accepted")
	}
	raw, e = openRawCronDB(path)
	if e != nil {
		t.Fatal(e)
	}
	defer raw.Close()
	var count int
	if e = raw.QueryRow(`SELECT count(*) FROM sqlite_master WHERE name='cron_occurrences'`).Scan(&count); e != nil || count != 0 {
		t.Fatalf("draft was rewritten %d %v", count, e)
	}
}
func TestCronLegacyOriginSurvivesSameIDRecreation(t *testing.T) {
	db := openTestDB(t)
	ctx := context.Background()
	j := CronJob{JobID: "legacy-origin", Target: "synthetic", CommandType: 203, Payload: `{"type":203}`, CronExpr: "* * * * *", Enabled: true, NextFireAt: time.Now(), CreatedAt: time.Now()}
	if e := db.InsertCronJobTx(ctx, nil, j); e != nil {
		t.Fatal(e)
	}
	if _, e := db.Exec(ctx, `UPDATE cron_job_versions SET legacy_origin=1 WHERE job_id='legacy-origin'`); e != nil {
		t.Fatal(e)
	}
	if _, e := db.DeleteCronJob(ctx, j.JobID); e != nil {
		t.Fatal(e)
	}
	if e := db.InsertCronJobTx(ctx, nil, j); e != nil {
		t.Fatal(e)
	}
	rows, e := db.QueryDump(ctx, `SELECT revision,legacy_origin FROM cron_job_versions WHERE job_id='legacy-origin'`)
	if e != nil || rows[0][0] != "3" || rows[0][1] != "1" {
		t.Fatalf("origin/revision reset %+v %v", rows, e)
	}
}
func TestCronDraftV5UnsafeOriginTriggerRejected(t *testing.T) {
	path := filepath.Join(t.TempDir(), "draft-trigger.db")
	db, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = db.Exec(context.Background(), `DROP TRIGGER cron_revision_insert; CREATE TRIGGER cron_revision_insert AFTER INSERT ON cron_jobs BEGIN INSERT INTO cron_job_versions VALUES(NEW.job_id,1,0) ON CONFLICT(job_id) DO UPDATE SET revision=revision+1,legacy_origin=0; END`); e != nil {
		t.Fatal(e)
	}
	db.Close()
	if db, e = Open(path); e == nil {
		db.Close()
		t.Fatal("unsafe draft trigger accepted")
	}
}

func TestCronV5CanonicalDefinitionsRejectAlteration(t *testing.T) {
	cases := map[string]string{
		"insert_uppercase": `DROP TRIGGER cron_revision_insert; CREATE TRIGGER cron_revision_insert AFTER INSERT ON cron_jobs BEGIN INSERT INTO cron_job_versions VALUES(NEW.job_id,1,0) ON CONFLICT(job_id) DO UPDATE SET revision=revision+1,LEGACY_ORIGIN=0; END`,
		"insert_extra":     `DROP TRIGGER cron_revision_insert; CREATE TRIGGER cron_revision_insert AFTER INSERT ON cron_jobs BEGIN INSERT INTO cron_job_versions VALUES(NEW.job_id,1,0) ON CONFLICT(job_id) DO UPDATE SET revision=revision+1; UPDATE cron_job_versions SET revision=1 WHERE job_id=NEW.job_id; END`,
		"update_reset":     `DROP TRIGGER cron_revision_update; CREATE TRIGGER cron_revision_update AFTER UPDATE ON cron_jobs BEGIN UPDATE cron_job_versions SET revision=1 WHERE job_id=NEW.job_id; END`,
		"delete_reset":     `DROP TRIGGER cron_revision_delete; CREATE TRIGGER cron_revision_delete AFTER DELETE ON cron_jobs BEGIN UPDATE cron_job_versions SET revision=1 WHERE job_id=OLD.job_id; END`,
		"literal_case": `DROP INDEX cron_one_pending_job; CREATE UNIQUE INDEX cron_one_pending_job ON cron_occurrences(job_id)
 WHERE state IN ('CLAIMED','retry_wait','manual_review');`,
		"literal_space": `DROP INDEX cron_one_pending_job; CREATE UNIQUE INDEX cron_one_pending_job ON cron_occurrences(job_id)
 WHERE state IN ('claimed ','retry_wait','manual_review');`,
		"pending_index": `DROP INDEX cron_one_pending_job; CREATE INDEX cron_one_pending_job ON cron_occurrences(job_id)`,
	}
	for kind, change := range cases {
		t.Run(kind, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "shape.db")
			db, e := Open(path)
			if e != nil {
				t.Fatal(e)
			}
			if _, e = db.Exec(context.Background(), change); e != nil {
				t.Fatal(e)
			}
			before, e := db.QueryDump(context.Background(), `SELECT type,name,sql FROM sqlite_master WHERE name LIKE 'cron_%' ORDER BY type,name`)
			if e != nil {
				t.Fatal(e)
			}
			db.Close()
			if reopened, e := Open(path); e == nil {
				reopened.Close()
				t.Fatal("noncanonical revision schema accepted")
			}
			raw, e := openRawCronDB(path)
			if e != nil {
				t.Fatal(e)
			}
			defer raw.Close()
			rows, e := raw.Query(`SELECT type,name,sql FROM sqlite_master WHERE name LIKE 'cron_%' ORDER BY type,name`)
			if e != nil {
				t.Fatal(e)
			}
			defer rows.Close()
			i := 0
			for rows.Next() {
				var typ, name, ddl string
				if e = rows.Scan(&typ, &name, &ddl); e != nil {
					t.Fatal(e)
				}
				if i >= len(before) || before[i][0] != typ || before[i][1] != name || before[i][2] != ddl {
					t.Fatal("rejected shape was rewritten")
				}
				i++
			}
			if e = rows.Err(); e != nil || i != len(before) {
				t.Fatalf("schema comparison %d %v", i, e)
			}
		})
	}
}

func TestCronV4MigrationRejectsPreexistingOwnedObject(t *testing.T) {
	for _, kind := range []string{"trigger", "index"} {
		t.Run(kind, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "v4-collision.db")
			db, err := Open(path)
			if err != nil {
				t.Fatal(err)
			}
			change := `DROP TRIGGER cron_revision_update; CREATE TRIGGER cron_revision_update AFTER UPDATE ON cron_jobs BEGIN UPDATE cron_job_versions SET revision=1 WHERE job_id=NEW.job_id; END;`
			if kind == "index" {
				change = `DROP INDEX cron_one_pending_job; CREATE INDEX cron_one_pending_job ON cron_occurrences(job_id);`
			}
			// Construct a v4-labelled synthetic database with a conflicting owned name.
			if _, err = db.Exec(context.Background(), change+` DELETE FROM schema_migrations WHERE version>=5; DROP INDEX cron_retry_due;`); err != nil {
				t.Fatal(err)
			}
			db.Close()
			if reopened, err := Open(path); err == nil {
				reopened.Close()
				t.Fatal("conflicting owned object registered as v5")
			}
			raw, err := openRawCronDB(path)
			if err != nil {
				t.Fatal(err)
			}
			defer raw.Close()
			var version, retryIndex int
			if err = raw.QueryRow(`SELECT MAX(version) FROM schema_migrations`).Scan(&version); err != nil {
				t.Fatal(err)
			}
			if err = raw.QueryRow(`SELECT count(*) FROM sqlite_master WHERE name='cron_retry_due'`).Scan(&retryIndex); err != nil {
				t.Fatal(err)
			}
			if version != 4 || retryIndex != 0 {
				t.Fatalf("migration partially committed: version=%d newIndex=%d", version, retryIndex)
			}
		})
	}
}
