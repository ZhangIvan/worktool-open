package sqlite

import (
	"context"
	"database/sql"
	"os"
	"reflect"
	"testing"
)

func TestCaptureSchemaDefaultOffAndDowngradeFence(t *testing.T) {
	db := openTestDB(t)
	ctx := context.Background()
	q, e := db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = q.ConfigureCapture(ctx, false, ""); e != nil {
		t.Fatal(e)
	}
	var n int
	db.sql.QueryRow(`SELECT count(*) FROM sqlite_schema WHERE name GLOB 'd2_message_capture_*'`).Scan(&n)
	if n != 0 {
		t.Fatal("default created private capture schema")
	}
	before, e := db.QueryDump(ctx, `SELECT cohort_start,hex(digest_key) FROM d2_runtime_v1`)
	if e != nil {
		t.Fatal(e)
	}
	if e = q.ConfigureCapture(ctx, true, CapturePolicy); e != nil {
		t.Fatal(e)
	}
	after, e := db.QueryDump(ctx, `SELECT cohort_start,hex(digest_key) FROM d2_runtime_v1`)
	if e != nil || !reflect.DeepEqual(before, after) {
		t.Fatal("identity metadata changed")
	}
	var ddl string
	if e = db.sql.QueryRow(`SELECT sql FROM sqlite_schema WHERE name='d2_runtime_v1'`).Scan(&ddl); e != nil {
		t.Fatal(e)
	}
	if ddl == d2RuntimeSchema || ddl != d2RuntimeCaptureSchema {
		t.Fatal("old binary must reject the new exact DDL")
	}
	q, e = db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = q.ConfigureCapture(ctx, false, ""); e != nil {
		t.Fatal(e)
	}
}
func TestCaptureSchemaRefusesUnknownAndAtomicUpgrade(t *testing.T) {
	for _, mode := range []string{"partial", "runtime-trigger", "runtime-fk"} {
		t.Run(mode, func(t *testing.T) {
			db := openTestDB(t)
			ctx := context.Background()
			q, e := db.OpenRuntimeQueryRetention(ctx, true, "", "")
			if e != nil {
				t.Fatal(e)
			}
			stmt := captureConfigDDL
			if mode == "runtime-trigger" {
				stmt = `CREATE TRIGGER runtime_extra AFTER INSERT ON d2_runtime_v1 BEGIN SELECT 1;END`
			}
			if mode == "runtime-fk" {
				stmt = `CREATE TABLE incoming_capture(id INTEGER REFERENCES d2_runtime_v1(id))`
			}
			if _, e = db.Exec(ctx, stmt); e != nil {
				t.Fatal(e)
			}
			before, e := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema ORDER BY name`)
			if e != nil {
				t.Fatal(e)
			}
			if e = q.ConfigureCapture(ctx, true, CapturePolicy); e == nil {
				t.Fatal("unknown migration accepted")
			}
			after, e := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema ORDER BY name`)
			if e != nil || !reflect.DeepEqual(before, after) {
				t.Fatal("failed upgrade changed schema")
			}
		})
	}
}
func TestCaptureExportOfflineMigrationFixture(t *testing.T) {
	path := os.Getenv("WT_CAPTURE_MIGRATION_FIXTURE")
	if path == "" {
		t.Skip("explicit local export only")
	}
	db, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	q, e := db.OpenRuntimeQueryRetention(context.Background(), true, "", "")
	if e != nil {
		t.Fatal(e)
	}
	if e = q.ConfigureCapture(context.Background(), true, CapturePolicy); e != nil {
		t.Fatal(e)
	}
}

func reopenCaptureRuntimeDDL(t *testing.T, db *DB, ddl string) {
	t.Helper()
	ctx := context.Background()
	err := db.withTx(ctx, func(tx *sql.Tx) error {
		for _, statement := range []string{
			"CREATE TEMP TABLE capture_migration_fixture AS SELECT id,cohort_start,digest_key FROM d2_runtime_v1",
			"DROP TABLE d2_runtime_v1",
			ddl,
			"INSERT INTO d2_runtime_v1(id,cohort_start,digest_key) SELECT id,cohort_start,digest_key FROM capture_migration_fixture",
			"DROP TABLE capture_migration_fixture",
		} {
			if _, err := tx.ExecContext(ctx, statement); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
}

func legacyCaptureBudgetDB(t *testing.T) (*DB, *QueryRetention) {
	t.Helper()
	db := openTestDB(t)
	ctx := context.Background()
	q, err := db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if err != nil {
		t.Fatal(err)
	}
	for _, stmt := range []string{captureConfigDDL, captureGrantLegacyDDL, captureObservationDDL} {
		if _, err = db.Exec(ctx, stmt); err != nil {
			t.Fatal(err)
		}
	}
	if _, err = db.Exec(ctx, `INSERT INTO d2_message_capture_config_v1 VALUES(1,100,?)`, CapturePolicy); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `INSERT INTO d2_message_capture_grants_v1 VALUES('legacy-grant','fake-device','fake-realm','fake-owner','fake-robot',1,11,'http://127.0.0.1','fake-profile','fake-hash','synthetic(1)',1,'fake-title',100,1000,'fake-reference','display_title_class',1,0)`); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `INSERT INTO d2_message_capture_observations_v1(target,event_id,grant_id,digest,body,observed_at,received_at,body_expires,message_count,data_state,delivery_state,policy_version,permit) VALUES('fake-device','fake-event','legacy-grant','frozen-digest','{"synthetic":true}',101,102,1000,1,'observed','delivered',1,2)`); err != nil {
		t.Fatal(err)
	}
	reopenCaptureRuntimeDDL(t, db, d2RuntimeLegacyCaptureSchema)
	return db, q
}

func TestCaptureBudgetMigrationPreservesExistingDataAndRollback(t *testing.T) {
	db, q := legacyCaptureBudgetDB(t)
	ctx := context.Background()
	read := func(query string) [][]string {
		t.Helper()
		rows, err := db.QueryDump(ctx, query)
		if err != nil {
			t.Fatal(err)
		}
		return rows
	}
	const keyQuery = `SELECT cohort_start,hex(digest_key) FROM d2_runtime_v1`
	const captureQuery = `SELECT * FROM d2_message_capture_observations_v1`
	const cohortQuery = `SELECT cohort_start FROM d2_message_capture_config_v1`
	const grantQuery = `SELECT id,target,realm,incarnation,profile_id,title,valid_until,approval_ref FROM d2_message_capture_grants_v1`
	beforeKey, beforeCapture, beforeCohort, beforeGrant := read(keyQuery), read(captureQuery), read(cohortQuery), read(grantQuery)
	if _, err := db.Exec(ctx, `CREATE TRIGGER migration_failure AFTER INSERT ON d2_runtime_v1 BEGIN SELECT 1; END`); err != nil {
		t.Fatal(err)
	}
	withTrigger := read(`SELECT name,sql FROM sqlite_schema ORDER BY name`)
	if err := q.ConfigureCapture(ctx, true, CapturePolicy); err == nil {
		t.Fatal("migration accepted unknown runtime attachment after ALTER")
	}
	if !reflect.DeepEqual(withTrigger, read(`SELECT name,sql FROM sqlite_schema ORDER BY name`)) {
		t.Fatal("failed migration changed legacy schema")
	}
	if _, err := db.Exec(ctx, `DROP TRIGGER migration_failure`); err != nil {
		t.Fatal(err)
	}
	q, err := db.OpenRuntimeQueryRetention(ctx, true, "", "")
	if err != nil {
		t.Fatal(err)
	}
	if err = q.ConfigureCapture(ctx, true, CapturePolicy); err != nil {
		t.Fatal(err)
	}
	for _, check := range []struct {
		query  string
		before [][]string
	}{
		{keyQuery, beforeKey}, {captureQuery, beforeCapture}, {cohortQuery, beforeCohort}, {grantQuery, beforeGrant},
	} {
		if !reflect.DeepEqual(check.before, read(check.query)) {
			t.Fatal("migration changed known legacy data")
		}
	}
	if want := [][]string{{"", ""}}; !reflect.DeepEqual(want, read(`SELECT capture_mode,spent_event FROM d2_message_capture_grants_v1`)) {
		t.Fatal("legacy grant was upgraded to one-shot")
	}
	if !reflect.DeepEqual([][]string{{"1"}}, read(`SELECT capture_budget_version FROM d2_runtime_v1`)) {
		t.Fatal("persisted bounded-capture downgrade fence missing")
	}
	if _, err = db.OpenRuntimeQueryRetention(ctx, true, "", ""); err != nil {
		t.Fatal(err)
	}
}

func TestCaptureBudgetRejectsMixedOrUnknownSchema(t *testing.T) {
	for _, variant := range []string{"old-fence-one-column", "old-fence-new-grant", "new-fence-old-grant", "attached-trigger"} {
		t.Run(variant, func(t *testing.T) {
			db, _ := legacyCaptureBudgetDB(t)
			ctx := context.Background()
			switch variant {
			case "old-fence-one-column":
				if _, err := db.Exec(ctx, "ALTER TABLE d2_message_capture_grants_v1 ADD COLUMN "+captureModeColumn); err != nil {
					t.Fatal(err)
				}
			case "old-fence-new-grant":
				for _, column := range []string{captureModeColumn, captureSpentColumn} {
					if _, err := db.Exec(ctx, "ALTER TABLE d2_message_capture_grants_v1 ADD COLUMN "+column); err != nil {
						t.Fatal(err)
					}
				}
			case "new-fence-old-grant":
				reopenCaptureRuntimeDDL(t, db, d2RuntimeCaptureSchema)
			case "attached-trigger":
				if _, err := db.Exec(ctx, `CREATE TRIGGER capture_extra AFTER INSERT ON d2_message_capture_grants_v1 BEGIN SELECT 1; END`); err != nil {
					t.Fatal(err)
				}
			}
			before, err := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema ORDER BY name`)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := db.OpenRuntimeQueryRetention(ctx, true, "", ""); err == nil {
				t.Fatal("mixed or unrecognized schema opened")
			}
			after, err := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema ORDER BY name`)
			if err != nil || !reflect.DeepEqual(before, after) {
				t.Fatal("rejected schema was altered")
			}
		})
	}
}
