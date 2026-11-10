package sqlite

import (
	"context"
	"os"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestQuery239MigrationExplicitPreservesOldRowsAndDisable(t *testing.T) {
	db := openTestDB(t)
	ctx := context.Background()
	if _, e := db.OpenRuntimeQueryRetention(ctx, true, "", ""); e != nil {
		t.Fatal(e)
	}
	if db.Query239Enabled() {
		t.Fatal("default enabled")
	}
	if _, e := db.Exec(ctx, `INSERT INTO query_retention_v1(command_id,target,type,mode,policy_version,first_admit,body_expires,data_state,delivery_state,body,digest,ready) VALUES('old','device',503,'B',1,1,2,'expired','expired','','digest',0)`); e != nil {
		t.Fatal(e)
	}
	before, e := db.QueryDump(ctx, `SELECT * FROM query_retention_v1`)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", true); e != nil {
		t.Fatal(e)
	}
	after, e := db.QueryDump(ctx, `SELECT * FROM query_retention_v1`)
	if e != nil || !reflect.DeepEqual(before, after) {
		t.Fatal("migration changed old row", e)
	}
	var ddl string
	if e = db.sql.QueryRow(`SELECT sql FROM sqlite_schema WHERE name='query_retention_v1'`).Scan(&ddl); e != nil {
		t.Fatal(e)
	}
	if !strings.Contains(ddl, "(239,503,505,506,507)") {
		t.Fatal("no239 schema")
	}
	q, e := db.OpenRuntimeQueryRetention(ctx, true, "", "", false)
	if e != nil || q.options.Enable239 || db.Query239Enabled() {
		t.Fatal("disabled restart", e)
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM query_retention_enrollment_v1`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal("old commands backfilled", e)
	}
}
func TestQuery239MigrationRejectsForeignKeysAndUnknownSchemaWithoutMutation(t *testing.T) {
	for _, mode := range []string{"foreign-key", "trigger", "partial-extension"} {
		t.Run(mode, func(t *testing.T) {
			db := openTestDB(t)
			ctx := context.Background()
			if _, e := db.OpenRuntimeQueryRetention(ctx, true, "", ""); e != nil {
				t.Fatal(e)
			}
			sql := `CREATE TABLE foreign_child(id TEXT REFERENCES query_retention_v1(command_id) ON DELETE CASCADE)`
			if mode == "trigger" {
				sql = `CREATE TRIGGER other_guard AFTER INSERT ON query_retention_v1 BEGIN SELECT 1;END`
			}
			if mode == "partial-extension" {
				sql = query239ConfigDDL
			}
			if _, e := db.Exec(ctx, sql); e != nil {
				t.Fatal(e)
			}
			before, e := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema ORDER BY name`)
			if e != nil {
				t.Fatal(e)
			}
			if _, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", true); e == nil {
				t.Fatal("unsafe migration accepted")
			}
			after, e := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema ORDER BY name`)
			if e != nil || !reflect.DeepEqual(before, after) {
				t.Fatal("failed migration mutated schema", e)
			}
		})
	}
}
func TestQuery239PreciseSourceAlias(t *testing.T) {
	cmd := Command{CommandID: "id", Target: "device", CommandType: 239, Payload: `{}`, CreatedAt: time.Now()}
	for _, tc := range []struct {
		body string
		pass bool
	}{{`{"type":504,"extraText":"239"}`, true}, {`{"type":504}`, false}, {`{"type":504,"extraText":"504"}`, false}, {`{"type":508,"extraText":"239"}`, false}} {
		e := ValidateQuerySource("device", "id", []byte(tc.body), cmd, true)
		if (e == nil) != tc.pass {
			t.Fatal(tc, e)
		}
	}
	cmd.CommandType = 504
	if ValidateQuerySource("device", "id", []byte(`{"type":504,"extraText":"239"}`), cmd, true) == nil {
		t.Fatal("ordinary504 impersonates239")
	}
}

func TestQuery239BuildOfflineMigrationFixture(t *testing.T) {
	path := os.Getenv("WT_QUERY239_MIGRATION_FIXTURE")
	if path == "" {
		t.Skip("explicit offline fixture output not requested")
	}
	db, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	if _, e = db.OpenRuntimeQueryRetention(context.Background(), true, "", "", true); e != nil {
		t.Fatal(e)
	}
}
func TestQuery239MigrationRollbackAfterDDL(t *testing.T) {
	db := openTestDB(t)
	ctx := context.Background()
	if _, e := db.OpenRuntimeQueryRetention(ctx, true, "", ""); e != nil {
		t.Fatal(e)
	}
	before, e := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema ORDER BY name`)
	if e != nil {
		t.Fatal(e)
	}
	tx, e := db.Tx(ctx)
	if e != nil {
		t.Fatal(e)
	}
	if e = prepareQuery239Schema(ctx, tx, true, time.Now()); e != nil {
		tx.Rollback()
		t.Fatal(e)
	}
	if e = tx.Rollback(); e != nil {
		t.Fatal(e)
	}
	after, e := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema ORDER BY name`)
	if e != nil || !reflect.DeepEqual(before, after) {
		t.Fatal("DDL rollback did not restore exact schema", e)
	}
	if db.Query239Enabled() {
		t.Fatal("rollback published capability")
	}
}

func TestQuery239ExtensionAttachedTriggerFailsClosed(t *testing.T) {
	db := openTestDB(t)
	ctx := context.Background()
	if _, e := db.OpenRuntimeQueryRetention(ctx, true, "", "", true); e != nil {
		t.Fatal(e)
	}
	if _, e := db.Exec(ctx, `CREATE TRIGGER unrelated_name AFTER INSERT ON d2_query239_route_v1 BEGIN SELECT 1;END`); e != nil {
		t.Fatal(e)
	}
	if _, e := db.OpenRuntimeQueryRetention(ctx, true, "", "", true); e == nil {
		t.Fatal("unrecognized extension trigger accepted")
	}
}
