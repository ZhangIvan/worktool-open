package sqlite

import (
	"bytes"
	"compress/gzip"
	"context"
	"encoding/base64"
	"encoding/json"
	"reflect"
	"testing"
)

func log514TestBody(t *testing.T, plain []byte) map[string]any {
	t.Helper()
	var b bytes.Buffer
	w := gzip.NewWriter(&b)
	if _, e := w.Write(plain); e != nil {
		t.Fatal(e)
	}
	if e := w.Close(); e != nil {
		t.Fatal(e)
	}
	encoded := base64.StdEncoding.EncodeToString(b.Bytes())
	meta, _ := json.Marshal(map[string]any{"compression": "gzip", "encoding": "base64", "charset": "utf-8", "originalBytes": len(plain), "compressedBytes": b.Len(), "payloadBytes": len(encoded), "truncated": false, "excludedSensitiveLines": 2})
	return map[string]any{"type": 514, "errorCode": 0, "timeCost": 10, "runTime": "2026-11-10", "log": encoded, "metaJson": string(meta)}
}
func TestLog514BoundedPrivateMetadata(t *testing.T) {
	for _, kind := range []string{"valid", "path", "truncated", "size", "zipbomb", "code", "cost", "nullmeta", "duplicate", "unknown"} {
		t.Run(kind, func(t *testing.T) {
			plain := []byte("safe redacted local log")
			if kind == "zipbomb" {
				plain = bytes.Repeat([]byte("a"), 256*1024+1)
			}
			b := log514TestBody(t, plain)
			var m map[string]any
			json.Unmarshal([]byte(b["metaJson"].(string)), &m)
			switch kind {
			case "path":
				m["logFilePath"] = "PRIVATE_SENTINEL"
			case "truncated":
				m["truncated"] = true
			case "size":
				m["originalBytes"] = 0
			case "code":
				b["errorCode"] = 1
			case "cost":
				delete(b, "timeCost")
			case "nullmeta":
				m["excludedSensitiveLines"] = nil
			case "unknown":
				b["fileBase64"] = "not-original-contract"
			}
			meta, _ := json.Marshal(m)
			b["metaJson"] = string(meta)
			if kind == "duplicate" {
				b["metaJson"] = `{"compression":"gzip","compression":"gzip"}`
			}
			raw, _ := json.Marshal(b)
			e := ValidateRetentionBody(raw)
			if (e == nil) != (kind == "valid") {
				t.Fatalf("kind %s acceptance mismatch: %v", kind, e)
			}
		})
	}
}
func TestExtendedResultsMigrationOrderAndPreservation(t *testing.T) {
	for _, first239 := range []bool{false, true} {
		t.Run(map[bool]string{false: "results-first", true: "239-first"}[first239], func(t *testing.T) {
			db := openTestDB(t)
			ctx := context.Background()
			if _, e := db.OpenRuntimeQueryRetention(ctx, true, "", "", first239); e != nil {
				t.Fatal(e)
			}
			if _, e := db.Exec(ctx, `INSERT INTO query_retention_v1(command_id,target,type,mode,policy_version,first_admit,body_expires,data_state,delivery_state,body,digest,ready) VALUES('old','device',503,'B',1,1,2,'expired','expired','','digest',0)`); e != nil {
				t.Fatal(e)
			}
			before, e := db.QueryDump(ctx, `SELECT * FROM query_retention_v1`)
			if e != nil {
				t.Fatal(e)
			}
			if _, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", first239, true, true); e != nil {
				t.Fatal(e)
			}
			if _, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", true, true, true); e != nil {
				t.Fatal(e)
			}
			after, e := db.QueryDump(ctx, `SELECT * FROM query_retention_v1`)
			if e != nil || !reflect.DeepEqual(before, after) {
				t.Fatal("migration changed old data", e)
			}
			var ddl string
			if e = db.sql.QueryRow(`SELECT sql FROM sqlite_schema WHERE name='query_retention_v1'`).Scan(&ddl); e != nil {
				t.Fatal(e)
			}
			if queryTypeCheck(ddl) != "(239,503,505,506,507,508,514)" {
				t.Fatal("lost supported types")
			}
		})
	}
}
func TestExtendedMigrationRejectsUnknownNamespaceAndRollsBack(t *testing.T) {
	for _, mode := range []string{"partial", "trigger", "foreign-key", "late-failure"} {
		t.Run(mode, func(t *testing.T) {
			db := openTestDB(t)
			ctx := context.Background()
			if _, e := db.OpenRuntimeQueryRetention(ctx, true, "", "", true); e != nil {
				t.Fatal(e)
			}
			stmt := extendedResultsConfigDDL
			switch mode {
			case "trigger":
				stmt = `CREATE TRIGGER unknown_guard AFTER INSERT ON query_retention_v1 BEGIN SELECT 1; END`
			case "foreign-key":
				stmt = `CREATE TABLE child(id TEXT REFERENCES query_retention_v1(command_id))`
			case "late-failure":
				stmt = `CREATE TABLE d2_extended_results_items_v1(unexpected INTEGER)`
			}
			if _, e := db.Exec(ctx, stmt); e != nil {
				t.Fatal(e)
			}
			before, e := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema ORDER BY name`)
			if e != nil {
				t.Fatal(e)
			}
			if _, e = db.OpenRuntimeQueryRetention(ctx, true, "", "", true, true, true); e == nil {
				t.Fatal("unknown migration accepted")
			}
			after, e := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_schema ORDER BY name`)
			if e != nil || !reflect.DeepEqual(before, after) {
				t.Fatal("failed upgrade altered schema", e)
			}
		})
	}
}
