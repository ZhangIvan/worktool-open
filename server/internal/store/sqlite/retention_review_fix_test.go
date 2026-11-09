package sqlite

import (
	"cn.worktool.open/server/internal/wire"
	"context"
	"database/sql"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestRetentionFixAdmissionDeadlineMatrix(t *testing.T) {
	for _, mode := range []string{"A", "B"} {
		for _, confirmed := range []bool{false, true} {
			for _, swept := range []bool{false, true} {
				t.Run(mode+map[bool]string{false: "-provisional", true: "-confirmed"}[confirmed]+map[bool]string{false: "-unswept", true: "-swept"}[swept], func(t *testing.T) {
					ctx := context.Background()
					db, q, now := queryRetentionFixture(t)
					queryRetentionConfig(t, q, mode, true, now)
					in, e := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
					if e != nil {
						t.Fatal(e)
					}
					if e = in.EnableSyntheticQueryRetention(ctx, q); e != nil {
						t.Fatal(e)
					}
					queryRetentionCommand(t, db, "deadline", now)
					if confirmed {
						queryRetentionTerminal(t, db, "deadline", "succeeded", now)
					}
					identity, _ := json.Marshal(wire.ReliableBinding{CommandID: "deadline", Purpose: "report"})
					r := ReliableRecord{Scope: "synthetic", DeviceID: "synthetic-device", EventID: "original", Identity: string(identity), Payload: `[{"type":506,"corpList":[]}]`, Receipt: "receipt", LogicalBytes: 1024}
					if _, e = in.Admit(ctx, r, now, noValidation); e != nil {
						t.Fatal(e)
					}
					ttl := 48 * time.Hour
					if mode == "A" {
						ttl = 24 * time.Hour
					} else if confirmed {
						ttl = 7 * 24 * time.Hour
					}
					r.EventID = "before"
					if _, e = in.Admit(ctx, r, now.Add(ttl-time.Millisecond), noValidation); e != nil {
						t.Fatal(e)
					}
					if swept {
						if e = in.SweepSyntheticQueryRetention(ctx, now.Add(ttl)); e != nil {
							t.Fatal(e)
						}
					}
					for _, delta := range []time.Duration{0, time.Hour} {
						r.EventID = "expired"
						ack, e := in.Admit(ctx, r, now.Add(ttl+delta), noValidation)
						if e == nil || ack != "" {
							t.Fatalf("expired new ACK %q %v", ack, e)
						}
					}
					rows, e := db.QueryDump(ctx, `SELECT event_id FROM reliable_inbox_v1 WHERE event_id='expired'`)
					if e != nil || len(rows) != 0 {
						t.Fatal(rows, e)
					}
					if e = in.SweepSyntheticQueryRetention(ctx, now.Add(ttl)); e != nil {
						t.Fatal(e)
					}
					rows, e = db.QueryDump(ctx, `SELECT payload,state FROM reliable_inbox_v1`)
					if e != nil {
						t.Fatal(e)
					}
					for _, row := range rows {
						if row[0] != "{}" || row[1] != "DONE" {
							t.Fatal(rows)
						}
					}
					r.EventID = "original"
					if ack, e := in.Admit(ctx, r, now.Add(ttl), noValidation); e != nil || ack != "receipt" {
						t.Fatal(ack, e)
					}
					rec, e := q.Record(ctx, r.DeviceID, "deadline", now.Add(ttl), true)
					if e != nil || rec.FirstAdmit != now.UnixMilli() || len(rec.Body) > 0 {
						t.Fatal(rec, e)
					}
				})
			}
		}
	}
}
func TestRetentionFixDispositionSchemaAndAssembly(t *testing.T) {
	for _, ddl := range []string{strings.Replace(retentionDispositionSchema, "reserved", "res erved", 1), strings.Replace(retentionDispositionSchema, "reserved", "RESERVED", 1), `CREATE TABLE d2_inbox_unknown_v2(x TEXT)`, `CREATE VIEW d2_inbox_disposition_v1 AS SELECT 'x' AS scope`, strings.Replace(retentionDispositionSchema, "event_id TEXT NOT NULL", "event_id INTEGER NOT NULL", 1), retentionDispositionSchema + `; CREATE TRIGGER surprise AFTER INSERT ON d2_inbox_disposition_v1 BEGIN SELECT 1; END`} {
		t.Run(ddl[:min(35, len(ddl))], func(t *testing.T) {
			ctx := context.Background()
			db, q, _ := queryRetentionFixture(t)
			in, e := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
			if e != nil {
				t.Fatal(e)
			}
			if _, e = db.Exec(ctx, ddl); e != nil {
				t.Fatal(e)
			}
			before, e := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_master WHERE name GLOB 'd2_inbox_*' OR name='surprise' ORDER BY name`)
			if e != nil {
				t.Fatal(e)
			}
			if e = in.EnableSyntheticQueryRetention(ctx, q); e == nil {
				t.Fatal("accepted unknown shape")
			}
			after, e := db.QueryDump(ctx, `SELECT name,sql FROM sqlite_master WHERE name GLOB 'd2_inbox_*' OR name='surprise' ORDER BY name`)
			if e != nil || len(before) != len(after) {
				t.Fatal(before, after, e)
			}
			for i := range before {
				if strings.Join(before[i], "|") != strings.Join(after[i], "|") {
					t.Fatal("schema modified")
				}
			}
			if _, e = db.OpenSyntheticQueryRetention(ctx, q.options); e == nil {
				t.Fatal("query opener accepted malformed disposition")
			}
		})
	}
	ctx := context.Background()
	db, q, _ := queryRetentionFixture(t)
	in, e := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
	if e != nil {
		t.Fatal(e)
	}
	_, other, _ := queryRetentionFixture(t)
	if in.EnableSyntheticQueryRetention(ctx, other) == nil {
		t.Fatal("accepted foreign DB owner")
	}
	if e = in.EnableSyntheticQueryRetention(ctx, q); e != nil {
		t.Fatal(e)
	}
	next, e := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
	if e != nil {
		t.Fatal(e)
	}
	if e = next.EnableSyntheticQueryRetention(ctx, q); e != nil {
		t.Fatal("exact schema reopen", e)
	}
}
func TestRetentionFixCrossOwnerUncertainCommit(t *testing.T) {
	for _, owner := range []string{"inbox", "query"} {
		t.Run(owner, func(t *testing.T) {
			ctx := context.Background()
			db, q, now := queryRetentionFixture(t)
			in, e := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
			if e != nil {
				t.Fatal(e)
			}
			if e = in.EnableSyntheticQueryRetention(ctx, q); e != nil {
				t.Fatal(e)
			}
			queryRetentionCommand(t, db, "poison", now)
			if owner == "inbox" {
				e = in.withTx(ctx, func(tx *sql.Tx) error { return tx.Commit() })
				if e == nil {
					t.Fatal("missing synthetic final-commit error")
				}
			} else {
				q.MarkCommitUncertain()
			}
			if _, _, e = q.AcquirePermit(ctx, "poison", now); e == nil {
				t.Fatal("query owner did not stop")
			}
			r := ReliableRecord{Scope: "s", DeviceID: "d", EventID: "e", Identity: `{"purpose":"result"}`, Payload: `[]`, Receipt: "r", LogicalBytes: 5}
			if ack, e := in.Admit(ctx, r, now, noValidation); e == nil || ack != "" {
				t.Fatal("inbox did not stop", ack, e)
			}
			if _, e = in.ProcessOne(ctx, now, func(*sql.Tx, ReliableRecord) error { return nil }); e == nil {
				t.Fatal("processor did not stop")
			}
			reopened, e := db.OpenSyntheticQueryRetention(ctx, q.options)
			if e != nil {
				t.Fatal(e)
			}
			fresh, e := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
			if e != nil {
				t.Fatal(e)
			}
			if e = fresh.EnableSyntheticQueryRetention(ctx, reopened); e != nil {
				t.Fatal(e)
			}
			if _, e = fresh.Admit(ctx, r, now, noValidation); e != nil {
				t.Fatal("explicit reopen failed", e)
			}
		})
	}
}
func TestRetentionFixStrictListElements(t *testing.T) {
	for _, field := range []string{"corpList", "nameList"} {
		typ := "506"
		if field == "nameList" {
			typ = "507"
		}
		for _, bad := range []string{`[null]`, `["ok",null]`, `[1]`, `[{}]`, `[[]]`, `[true]`, `null`} {
			if ValidateRetentionBody([]byte(`{"type":`+typ+`,"`+field+`":`+bad+`}`)) == nil {
				t.Fatal(field, bad)
			}
		}
		for _, good := range []string{`[]`, `[""]`, `["synthetic"]`} {
			if e := ValidateRetentionBody([]byte(`{"type":` + typ + `,"` + field + `":` + good + `}`)); e != nil {
				t.Fatal(e)
			}
		}
	}
	if ValidateRetentionBody([]byte(`{"type":506,"corpList":[],"messageId":null}`)) == nil {
		t.Fatal("null messageId")
	}
}

func TestRetentionFixExpiryMaintenanceAtEntry(t *testing.T) {
	for _, entry := range []string{"same-event", "new-event", "process"} {
		t.Run(entry, func(t *testing.T) {
			ctx := context.Background()
			db, q, now := queryRetentionFixture(t)
			in, e := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
			if e != nil {
				t.Fatal(e)
			}
			if e = in.EnableSyntheticQueryRetention(ctx, q); e != nil {
				t.Fatal(e)
			}
			queryRetentionCommand(t, db, "entry-expiry", now)
			identity, _ := json.Marshal(wire.ReliableBinding{CommandID: "entry-expiry", Purpose: "report"})
			r := ReliableRecord{Scope: "synthetic", DeviceID: "synthetic-device", EventID: "first", Identity: string(identity), Payload: `[{"type":506,"corpList":[]}]`, Receipt: "receipt", LogicalBytes: 1024}
			if _, e = in.Admit(ctx, r, now, noValidation); e != nil {
				t.Fatal(e)
			}
			at := now.Add(48 * time.Hour)
			switch entry {
			case "same-event":
				if ack, e := in.Admit(ctx, r, at, noValidation); e != nil || ack != "receipt" {
					t.Fatal(ack, e)
				}
			case "new-event":
				r.EventID = "second"
				if ack, e := in.Admit(ctx, r, at, noValidation); e == nil || ack != "" {
					t.Fatal(ack, e)
				}
			case "process":
				called := false
				_, e = in.ProcessOne(ctx, at, func(tx *sql.Tx, r ReliableRecord) error {
					called = true
					_, e := q.AdmitTx(ctx, tx, r.DeviceID, "entry-expiry", json.RawMessage(`{"type":506,"corpList":[]}`), at, at)
					return e
				})
				if e != nil {
					t.Errorf("expiry processing: %v", e)
				}
				if called {
					t.Error("expired body reached business processor")
				}
			}
			rows, e := db.QueryDump(ctx, `SELECT payload,state FROM reliable_inbox_v1`)
			if e != nil {
				t.Fatal(e)
			}
			if len(rows) != 1 || rows[0][0] != "{}" || rows[0][1] != "DONE" {
				t.Fatalf("entry retained expired raw copy: %v", rows)
			}
		})
	}
}

func TestRetentionFixSchemaCaseAndLiteralBoundaries(t *testing.T) {
	ctx := context.Background()
	t.Run("uppercase-disposition", func(t *testing.T) {
		db, q, _ := queryRetentionFixture(t)
		in, e := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
		if e != nil {
			t.Fatal(e)
		}
		if _, e = db.Exec(ctx, `CREATE TABLE D2_INBOX_DISPOSITION_V1(scope TEXT)`); e != nil {
			t.Fatal(e)
		}
		if in.EnableSyntheticQueryRetention(ctx, q) == nil {
			t.Fatal("uppercase partial namespace bypassed validation")
		}
	})
	for _, mode := range []string{"uppercase-unknown", "changed-literal"} {
		t.Run(mode, func(t *testing.T) {
			db := openTestDB(t)
			if mode == "uppercase-unknown" {
				if _, e := db.Exec(ctx, `CREATE TABLE QUERY_RETENTION_UNKNOWN_V2(x TEXT)`); e != nil {
					t.Fatal(e)
				}
			} else {
				schema := strings.Replace(querySchema, "'A','B'", "'a','B'", 1)
				if _, e := db.Exec(ctx, schema); e != nil {
					t.Fatal(e)
				}
				for _, ddl := range queryEnrollmentGuards {
					if _, e := db.Exec(ctx, ddl); e != nil {
						t.Fatal(e)
					}
				}
			}
			_, e := db.OpenSyntheticQueryRetention(ctx, QueryRetentionOptions{CohortStart: time.Unix(1800000000, 0), Digest: func([]byte) (string, error) { return "synthetic-only", nil }})
			if e == nil {
				t.Fatal("unsupported schema accepted")
			}
		})
	}
}
