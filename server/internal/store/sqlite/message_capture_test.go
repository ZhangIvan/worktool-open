package sqlite

import (
	"context"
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
