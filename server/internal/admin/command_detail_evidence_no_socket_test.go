package admin

import (
	"context"
	"database/sql/driver"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"

	"cn.worktool.open/server/internal/store/sqlite"
	sqliteDriver "modernc.org/sqlite"
)

var detailProbeSequence atomic.Uint64

type detailEvidenceLogger struct{ lines []string }

func (l *detailEvidenceLogger) Printf(format string, args ...any) {
	l.lines = append(l.lines, fmt.Sprintf(format, args...))
}

// All SQL, including fault-injecting views, is confined to a newly created
// synthetic temporary database. Direct handler dispatch never opens a socket.
func TestCommandDetailEvidenceNoSocket(t *testing.T) {
	for _, tc := range []struct {
		name                        string
		failTable                   int
		failAt                      int
		empty, missing, invalidJSON bool
		status                      int
		calls                       [3]int
	}{
		{name: "empty arrays", empty: true, status: 200, calls: [3]int{1, 0, 0}},
		{name: "complete evidence", status: 200, calls: [3]int{1, 2, 2}},
		{name: "invalid outbox JSON remains skipped", invalidJSON: true, status: 200, calls: [3]int{1, 2, 2}},
		{name: "command missing stops child reads", missing: true, status: 404},
		{name: "command failure stops child reads", failTable: 0, failAt: 1, status: 500, calls: [3]int{1, 0, 0}},
		{name: "events failure stops results read", failTable: 1, failAt: 1, status: 500, calls: [3]int{1, 1, 0}},
		{name: "events failure after a row", failTable: 1, failAt: 2, status: 500, calls: [3]int{1, 2, 0}},
		{name: "results failure discards command and events", failTable: 2, failAt: 1, status: 500, calls: [3]int{1, 2, 1}},
		{name: "results failure after a row", failTable: 2, failAt: 2, status: 500, calls: [3]int{1, 2, 2}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var calls [3]int
			names := [3]string{}
			const privateError = "synthetic SELECT private_payload FROM private_table at C:/synthetic/private.db driver-detail"
			// Register before Open: the driver installs these functions on new connections.
			for i := range names {
				i := i
				names[i] = fmt.Sprintf("detail_probe_%d", detailProbeSequence.Add(1))
				if err := sqliteDriver.RegisterScalarFunction(names[i], 1, func(_ *sqliteDriver.FunctionContext, args []driver.Value) (driver.Value, error) {
					calls[i]++
					if tc.failAt > 0 && tc.failTable == i && calls[i] == tc.failAt {
						return nil, errors.New(privateError)
					}
					return args[0], nil
				}); err != nil {
					t.Fatal(err)
				}
			}
			db, err := sqlite.Open(filepath.Join(t.TempDir(), "synthetic.db"))
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = db.Close() })
			exec := func(q string, args ...any) {
				t.Helper()
				if _, err := db.Exec(context.Background(), q, args...); err != nil {
					t.Fatal(err)
				}
			}
			log := &detailEvidenceLogger{}
			s := New(Deps{DB: db, Log: log})
			token, err := s.IssueAdminToken(context.Background())
			if err != nil {
				t.Fatal(err)
			}
			exec(`INSERT INTO commands(command_id,target,command_type,payload,state,created_at) VALUES('synthetic-command','synthetic-target',1,'private-command-payload','queued',100)`)
			if !tc.empty {
				for i := 1; i <= 2; i++ {
					exec(`INSERT INTO command_events(command_id,edge_id,from_state,to_state,event,detail,at) VALUES('synthetic-command',?,'queued','running','synthetic-event','private-event-detail',?)`, fmt.Sprintf("E%d", i), i)
					payload := fmt.Sprintf(`{"syntheticResult":%d}`, i)
					if tc.invalidJSON && i == 2 {
						payload = "invalid-json-preserve-skip-policy"
					}
					exec(`INSERT INTO outbox(command_id,kind,payload,created_at,updated_at) VALUES('synthetic-command','exec_result',?,?,1)`, payload, i)
				}
			}
			// Probes are in selected columns so a query reaching each evidence table
			// is observed. The second-row cases exercise rows.Err after partial reads.
			exec(`ALTER TABLE commands RENAME TO synthetic_commands`)
			exec(fmt.Sprintf(`CREATE VIEW commands AS SELECT command_id,target,command_type,%s(payload) AS payload,state,risk_class,dry_run,created_at,dispatched_at,ack_deadline,terminal_at,terminal_state,epoch,seq FROM synthetic_commands`, names[0]))
			exec(`ALTER TABLE command_events RENAME TO synthetic_events`)
			exec(fmt.Sprintf(`CREATE VIEW command_events AS SELECT id,command_id,edge_id,from_state,to_state,event,%s(detail) AS detail,at FROM synthetic_events`, names[1]))
			exec(`ALTER TABLE outbox RENAME TO synthetic_outbox`)
			exec(fmt.Sprintf(`CREATE VIEW outbox AS SELECT id,command_id,kind,status,attempts,last_error,%s(payload) AS payload,created_at FROM synthetic_outbox`, names[2]))
			id := "synthetic-command"
			if tc.missing {
				id = "synthetic-missing"
			}
			req := httptest.NewRequest(http.MethodGet, "/api/v1/admin/commands/"+id, nil)
			req.SetPathValue("commandId", id)
			req.Header.Set("Authorization", "Bearer "+token)
			w := httptest.NewRecorder()
			s.handleCommandDetail(w, req)
			var body map[string]any
			if err := json.Unmarshal(w.Body.Bytes(), &body); err != nil {
				t.Fatal(err)
			}
			if w.Code != tc.status {
				t.Errorf("status=%d want=%d body=%s", w.Code, tc.status, w.Body.String())
			}
			if calls != tc.calls {
				t.Errorf("query row reads=%v want=%v", calls, tc.calls)
			}
			if w.Header().Get("Content-Type") != "application/json" {
				t.Error("JSON content type changed")
			}
			if tc.status == 500 {
				// Compare with the existing STORE error writer to preserve its fixed,
				// localized contract, and require exactly the two public error fields.
				expected := httptest.NewRecorder()
				s.storeError(expected, errors.New("synthetic reference"))
				if w.Body.String() != expected.Body.String() || len(body) != 2 || body["error"] != "STORE" {
					t.Errorf("unsafe/partial error body: %s", w.Body.String())
				}
				if !strings.Contains(strings.Join(log.lines, "\n"), privateError) {
					t.Error("query fault not retained in server log")
				}
			} else if tc.status == 404 {
				if len(body) != 2 || body["error"] != "COMMAND_NOT_FOUND" {
					t.Errorf("missing command contract: %#v", body)
				}
			} else {
				command, ok := body["command"].(map[string]any)
				if !ok {
					t.Fatalf("missing command: %#v", body)
				}
				if command["commandId"] != id || command["payload"] != "private-command-payload" || len(command) != 14 || len(body) != 3 {
					t.Errorf("command contract changed: %#v", body)
				}
				events, eok := body["events"].([]any)
				results, rok := body["results"].([]any)
				count := 2
				if tc.empty {
					count = 0
				}
				resultCount := count
				if tc.invalidJSON {
					resultCount = 1
				}
				if !eok || !rok || len(events) != count || len(results) != resultCount {
					t.Fatalf("array contract changed: %#v", body)
				}
				for i, item := range events {
					want := map[string]any{"edge": fmt.Sprintf("E%d", i+1), "fromState": "queued", "toState": "running", "event": "synthetic-event", "detail": "private-event-detail", "atMs": float64(i + 1)}
					if !reflect.DeepEqual(item, want) {
						t.Errorf("event ordering/fields: %#v", item)
					}
				}
				for i, item := range results {
					want := map[string]any{"id": float64(i + 1), "kind": "exec_result", "status": "pending", "attempts": float64(0), "lastError": "", "payload": map[string]any{"syntheticResult": float64(i + 1)}, "createdAtMs": float64(i + 1)}
					if !reflect.DeepEqual(item, want) {
						t.Errorf("result ordering/fields: %#v", item)
					}
				}
			}
			// Errors close the rows and leave the synthetic DB usable, not locked.
			if _, err := db.QueryDump(context.Background(), "SELECT 1"); err != nil {
				t.Errorf("database unusable after response: %v", err)
			}
		})
	}
}
