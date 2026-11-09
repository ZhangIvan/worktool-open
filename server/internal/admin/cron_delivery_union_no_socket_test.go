package admin

import (
	"context"
	"encoding/json"
	"errors"
	"net/http/httptest"
	"strings"
	"testing"
)

// Exercise the imported transaction cleanup and delivery read handlers against
// the same real synthetic database, without sockets, devices or external data.
func TestCronDeliveryReadAfterFailedMutationNoSocket(t *testing.T) {
	for _, fault := range []string{"audit", "commit"} {
		t.Run(fault, func(t *testing.T) {
			f := newMutationNoSocketFixture(t)
			exec := func(q string) {
				t.Helper()
				if _, err := f.db.Exec(context.Background(), q); err != nil {
					t.Fatal(err)
				}
			}
			exec(`INSERT INTO commands(command_id,target,command_type,payload,state,created_at) VALUES('synthetic-command','synthetic-target',503,'{}','queued',100),('synthetic-other','synthetic-target',503,'{}','queued',200)`)
			exec(`INSERT INTO command_events(command_id,edge_id,from_state,to_state,event,detail,at) VALUES('synthetic-command','E01','queued','running','synthetic-event','synthetic-detail',1)`)
			exec(`INSERT INTO outbox(command_id,kind,payload,created_at,updated_at) VALUES('synthetic-command','exec_result','{"syntheticResult":1}',1,1)`)
			before := cronAtomicSnapshot(t, f)
			if fault == "audit" {
				exec(`CREATE TRIGGER union_fault BEFORE INSERT ON audit_log WHEN NEW.kind='admin_cron_job_created' BEGIN SELECT RAISE(ABORT,'PRIVATE_UNION_SQL_FAILURE'); END`)
			} else {
				exec(`CREATE TABLE union_parent(id INTEGER PRIMARY KEY)`)
				exec(`CREATE TABLE union_child(parent_id INTEGER REFERENCES union_parent(id) DEFERRABLE INITIALLY DEFERRED)`)
				exec(`CREATE TRIGGER union_fault AFTER INSERT ON audit_log WHEN NEW.kind='admin_cron_job_created' BEGIN INSERT INTO union_child VALUES(42); END`)
			}
			assertReads := func() {
				t.Helper()
				w := f.record("GET", "/api/v1/admin/commands?state=queued&limit=1&offset=1", "")
				var page struct {
					Total    int `json:"total"`
					Count    int `json:"count"`
					Limit    int `json:"limit"`
					Offset   int `json:"offset"`
					Commands []struct {
						ID string `json:"commandId"`
					} `json:"commands"`
				}
				if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &page) != nil || page.Total != 2 || page.Count != 1 || page.Limit != 1 || page.Offset != 1 || len(page.Commands) != 1 || page.Commands[0].ID != "synthetic-command" {
					t.Fatalf("incorrect list after %s fault: %d %s", fault, w.Code, w.Body)
				}
				w = f.record("GET", "/api/v1/admin/commands/synthetic-command", "")
				var detail struct {
					Command struct {
						ID    string `json:"commandId"`
						State string `json:"state"`
					} `json:"command"`
					Events []struct {
						Detail string `json:"detail"`
					} `json:"events"`
					Results []struct {
						Payload struct {
							Value int `json:"syntheticResult"`
						} `json:"payload"`
					} `json:"results"`
				}
				if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &detail) != nil || detail.Command.ID != "synthetic-command" || detail.Command.State != "queued" || len(detail.Events) != 1 || detail.Events[0].Detail != "synthetic-detail" || len(detail.Results) != 1 || detail.Results[0].Payload.Value != 1 {
					t.Fatalf("incorrect detail after %s fault: %d %s", fault, w.Code, w.Body)
				}
			}
			assertReads()
			// Compare with a distinct reference error to check that the cron route
			// follows the existing fixed STORE response contract.
			expected := httptest.NewRecorder()
			f.s.storeError(expected, errors.New("synthetic reference unrelated to injected fault"))
			for i := 0; i < 2; i++ {
				w := f.record("POST", "/api/v1/admin/cron-jobs", cronAtomicBody)
				var body map[string]any
				if w.Code != 500 || w.Code != expected.Code || w.Body.String() != expected.Body.String() || json.Unmarshal(w.Body.Bytes(), &body) != nil || len(body) != 2 || body["error"] != "STORE" || strings.Contains(w.Body.String(), "PRIVATE_UNION") || strings.Contains(w.Body.String(), "FOREIGN") {
					t.Fatalf("unsafe failure: %d %s", w.Code, w.Body)
				}
				if got := cronAtomicSnapshot(t, f); got != before {
					t.Fatalf("failed mutation persisted: %s != %s", got, before)
				}
				if fault == "commit" && mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM union_child`) != "0" {
					t.Fatal("commit left transaction rows")
				}
				assertReads()
			}
			exec(`DROP TRIGGER union_fault`)
			w := f.record("POST", "/api/v1/admin/cron-jobs", cronAtomicBody)
			if w.Code != 201 {
				t.Fatalf("retry: %d %s", w.Code, w.Body)
			}
			if mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM cron_jobs`) != "1" || mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM audit_log WHERE kind IN ('cron_job_created','admin_cron_job_created')`) != "2" {
				t.Fatal("retry did not persist exactly one cron and its two audits")
			}
			assertReads()
		})
	}
}
