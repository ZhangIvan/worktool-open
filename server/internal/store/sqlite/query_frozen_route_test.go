package sqlite

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestFrozenQuerySchemaUpgradePreservesLegacyAndNoBackfill(t *testing.T) {
	ctx := context.Background()
	db, q, now := recentRetentionFixture(t)
	recentRetentionCommand(t, db, "legacy-bound", now)
	recentRetentionTerminal(t, db, "legacy-bound", "succeeded", now)
	if _, e := q.Admit(ctx, "synthetic-device", "legacy-bound", json.RawMessage(`{"type":505,"messageList":[]}`), now); e != nil {
		t.Fatal(e)
	}
	if _, e := db.Exec(ctx, `DROP TABLE query_retention_route_v1`); e != nil {
		t.Fatal(e)
	}
	before, e := db.QueryDump(ctx, `SELECT * FROM query_retention_enrollment_v1`)
	if e != nil {
		t.Fatal(e)
	}
	q, e = db.OpenSyntheticQueryRetention(ctx, q.options)
	if e != nil {
		t.Fatal(e)
	}
	after, e := db.QueryDump(ctx, `SELECT * FROM query_retention_enrollment_v1`)
	a, _ := json.Marshal(before)
	b, _ := json.Marshal(after)
	if e != nil || string(a) != string(b) {
		t.Fatal("old enrollment changed")
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM query_retention_route_v1`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal("route backfill", rows, e)
	}
	if _, ok, e := q.AcquirePermit(ctx, "legacy-bound", now); e != nil || ok {
		t.Fatal("legacy bound adopted", ok, e)
	}
	recentRetentionCommand(t, db, "new", now)
	rows, e = db.QueryDump(ctx, `SELECT mode FROM query_retention_route_v1 WHERE command_id='new'`)
	if e != nil || len(rows) != 1 || rows[0][0] != "global505" {
		t.Fatal("new enrollment not routed", rows, e)
	}
}
func TestFrozenQuerySchemaRejectsUnknownAndPartial(t *testing.T) {
	for _, bad := range []string{
		`CREATE TRIGGER route_extra BEFORE INSERT ON query_retention_route_v1 BEGIN SELECT 1; END`,
		`DROP TABLE query_retention_route_v1; CREATE TABLE query_retention_route_v1(command_id TEXT PRIMARY KEY)`,
		`DROP TRIGGER query_retention_command_binding_v1`,
	} {
		t.Run(bad, func(t *testing.T) {
			ctx := context.Background()
			db, q, _ := recentRetentionFixture(t)
			if _, e := db.Exec(ctx, bad); e != nil {
				t.Fatal(e)
			}
			before, e := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%' ORDER BY name`)
			if e != nil {
				t.Fatal(e)
			}
			if _, e = db.OpenSyntheticQueryRetention(ctx, q.options); e == nil {
				t.Fatal("invalid schema accepted")
			}
			after, _ := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%' ORDER BY name`)
			a, _ := json.Marshal(before)
			b, _ := json.Marshal(after)
			if string(a) != string(b) {
				t.Fatal("rejected migration changed schema")
			}
		})
	}
}
func TestFrozenQueryInsertRollbackAndBoundedReservation(t *testing.T) {
	ctx := context.Background()
	db, q, now := recentRetentionFixture(t)
	if _, e := db.Exec(ctx, `CREATE TRIGGER synthetic_route_failure BEFORE INSERT ON query_retention_route_v1 BEGIN SELECT RAISE(ABORT,'synthetic'); END`); e != nil {
		t.Fatal(e)
	}
	queryRetentionOwnedDevice(t, db, "synthetic-device", now)
	e := db.InsertCommand(ctx, nil, Command{CommandID: "failed-route", Target: "synthetic-device", CommandType: 505, Payload: `{}`, State: "queued", CreatedAt: now})
	if e == nil {
		t.Fatal("route insert failure ignored")
	}
	for _, table := range []string{"commands", "query_retention_enrollment_v1", "query_retention_route_v1"} {
		rows, e := db.QueryDump(ctx, "SELECT count(*) FROM "+table+" WHERE command_id='failed-route'")
		if e != nil || rows[0][0] != "0" {
			t.Fatal("partial command", table, rows, e)
		}
	}
	if _, e = db.Exec(ctx, `DROP TRIGGER synthetic_route_failure`); e != nil {
		t.Fatal(e)
	}
	q.options.MaxDeviceBytes = 4096
	e = db.InsertCommand(ctx, nil, Command{CommandID: "over-budget", Target: "synthetic-device", CommandType: 505, Payload: `{}`, State: "queued", CreatedAt: now})
	if e != ErrQueryRetentionFull {
		t.Fatal("route reservation omitted", e)
	}
}
func TestFrozenQueryRuntimeMetadataAndExtensionMigration(t *testing.T) {
	for _, legacy := range []bool{false, true} {
		t.Run(map[bool]string{false: "already-frozen", true: "legacy"}[legacy], func(t *testing.T) {
			ctx := context.Background()
			path := filepath.Join(t.TempDir(), "route.db")
			db, e := Open(path)
			if e != nil {
				t.Fatal(e)
			}
			defer db.Close()
			if _, e = db.OpenRuntimeQueryRetention(ctx, true, "", ""); e != nil {
				t.Fatal(e)
			}
			before, e := db.QueryDump(ctx, `SELECT cohort_start,hex(digest_key) FROM d2_runtime_v1`)
			if e != nil {
				t.Fatal(e)
			}
			if legacy {
				if _, e = db.Exec(ctx, `DROP TABLE query_retention_route_v1`); e != nil {
					t.Fatal(e)
				}
			}
			if _, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", true, true, true); e != nil {
				t.Fatal("route/extended upgrade", e)
			}
			after, _ := db.QueryDump(ctx, `SELECT cohort_start,hex(digest_key) FROM d2_runtime_v1`)
			a, _ := json.Marshal(before)
			b, _ := json.Marshal(after)
			if string(a) != string(b) {
				t.Fatal("original runtime authority changed")
			}
			if _, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", true, true, true); e != nil {
				t.Fatal("reopen", e)
			}
		})
	}
}

func TestFrozenQueryExportMigratedRuntimeFixture(t *testing.T) {
	path := os.Getenv("WT_FROZEN_ROUTE_FIXTURE")
	if path == "" {
		t.Skip("explicit synthetic export only")
	}
	if _, e := os.Stat(path); !os.IsNotExist(e) {
		t.Fatal("fresh output required")
	}
	db, e := Open(path)
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	if _, e = db.OpenRuntimeQueryRetention(context.Background(), true, "", ""); e != nil {
		t.Fatal(e)
	}
	ddl, e := db.QueryDump(context.Background(), `SELECT sql FROM sqlite_schema WHERE name='query_retention_route_v1'`)
	if e != nil || len(ddl) != 1 || !strings.Contains(ddl[0][0], "ON DELETE CASCADE") {
		t.Fatal(ddl, e)
	}
}

func TestFrozenQueryRegistryFailureDoesNotFreezeNone(t *testing.T) {
	ctx := context.Background()
	db, q, now := recentRetentionFixture(t)
	queryRetentionOwnedDevice(t, db, "synthetic-device", now)
	// Malformed existing registry is a read error, never equivalent to absent registration.
	if _, e := db.Exec(ctx, `CREATE TABLE openapi_callbacks(robot_id TEXT,type INTEGER)`); e != nil {
		t.Fatal(e)
	}
	e := db.InsertCommand(ctx, nil, Command{CommandID: "bad-registry", Target: "synthetic-device", CommandType: 505, Payload: `{}`, State: "queued", CreatedAt: now})
	if e == nil {
		t.Fatal("registry read error degraded to none/global")
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM query_retention_route_v1`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal(rows, e)
	}
	if _, e = db.Exec(ctx, `DROP TABLE openapi_callbacks`); e != nil {
		t.Fatal(e)
	}
	q.options.durable503Receipts = true
	e = db.InsertCommand(ctx, nil, Command{CommandID: "missing-registry", Target: "synthetic-device", CommandType: 505, Payload: `{}`, State: "queued", CreatedAt: now})
	if e == nil || !strings.Contains(e.Error(), "registry missing") {
		t.Fatal("runtime missing registry accepted", e)
	}
}
