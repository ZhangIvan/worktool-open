package admin

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"testing"
)

func independentBatch(t *testing.T, f *fixture, typ int) string {
	t.Helper()
	st, b := batchCreate(f, t, fmt.Sprintf(`{"rows":[{"childKey":"same-row","target":"synthetic-target","type":%d,"params":{"groupName":"synthetic-group"}}]}`, typ))
	if st != 201 {
		t.Fatal(st, b)
	}
	return b["batchId"].(string)
}
func independentSubmit(t *testing.T, f *fixture, id string) map[string]any {
	t.Helper()
	st, b := f.call(t, "POST", "/api/v1/admin/batches/"+id+"/submit", "", true)
	if st != 200 {
		t.Fatal(st, b)
	}
	return b["results"].([]any)[0].(map[string]any)
}
func TestIndependentBatchRejectsClientReceipt(t *testing.T) {
	f := newFixture(t)
	st, b := batchCreate(f, t, `{"rows":[{"childKey":"injected","target":"synthetic","type":303,"receipt":{"commandId":"foreign","state":"succeeded"}}]}`)
	if st != http.StatusBadRequest {
		t.Fatal("client receipt accepted", st, b)
	}
}
func TestIndependentBatchIdenticalChildKeysAreIsolated(t *testing.T) {
	f := newFixture(t)
	a := independentBatch(t, f, 303)
	b := independentBatch(t, f, 303)
	ra := independentSubmit(t, f, a)
	rb := independentSubmit(t, f, b)
	if ra["commandId"] == nil || rb["commandId"] == nil || ra["commandId"] == rb["commandId"] {
		t.Fatal("cross batch reuse", ra, rb)
	}
	cmds, err := f.db.BatchCommands(context.Background(), b)
	if err != nil || len(cmds) != 1 {
		t.Fatal(cmds, err)
	}
}
func TestIndependentBatchApprovalCanContinue(t *testing.T) {
	f := newFixture(t)
	id := independentBatch(t, f, 219)
	a := independentSubmit(t, f, id)
	if a["state"] != "awaiting_approval" {
		t.Fatal(a)
	}
	approval := a["approvalId"].(string)
	st, b := f.callTok(t, "POST", "/api/v1/admin/approvals/"+approval+"/decision", `{"decision":"approve"}`, f.approverToken)
	if st != 200 {
		t.Fatal(st, b)
	}
	got := independentSubmit(t, f, id)
	if got["commandId"] == nil || got["commandId"] == "" {
		t.Fatal("approved row stuck", got)
	}
}

func TestIndependentBatchStaleEditorCannotOverwriteClaim(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	id := independentBatch(t, f, 303)
	original, _, e := f.db.GetBatch(ctx, id)
	if e != nil {
		t.Fatal(e)
	}
	rows, e := parseBatchRows(original.RowsJSON)
	if e != nil {
		t.Fatal(e)
	}
	rows[0].Receipt = &batchRowReceipt{State: "submitting"}
	if e = f.s.updateBatchRows(ctx, id, original.RowsJSON, rows, original.Status); e != nil {
		t.Fatal(e)
	}
	stale, _ := parseBatchRows(original.RowsJSON)
	stale[0].Target = "changed-target"
	if e = f.s.updateBatchRows(ctx, id, original.RowsJSON, stale, original.Status); !errors.Is(e, sqlite.ErrBatchRevisionConflict) {
		t.Fatal("stale edit not rejected", e)
	}
	current, _, e := f.db.GetBatch(ctx, id)
	if e != nil {
		t.Fatal(e)
	}
	saved, _ := parseBatchRows(current.RowsJSON)
	if saved[0].Target != "synthetic-target" || saved[0].Receipt.State != "submitting" {
		t.Fatal("claim overwritten", saved)
	}
	st, b := f.call(t, "PUT", "/api/v1/admin/batches/"+id+"/rows/same-row", `{"target":"changed","type":303}`, true)
	if st != 409 {
		t.Fatal(st, b)
	}
}
func TestIndependentBatchLostReceiptUsesOriginalCommand(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	id := independentBatch(t, f, 303)
	if _, e := f.db.Exec(ctx, `CREATE TRIGGER lose_batch_receipt BEFORE UPDATE OF rows_json ON batches WHEN NEW.rows_json LIKE '%"commandId"%' BEGIN SELECT RAISE(ABORT,'synthetic receipt failure'); END`); e != nil {
		t.Fatal(e)
	}
	st, _ := f.call(t, "POST", "/api/v1/admin/batches/"+id+"/submit", "", true)
	if st != 500 {
		t.Fatal(st)
	}
	cmds, e := f.db.BatchCommands(ctx, id)
	if e != nil || len(cmds) != 1 {
		t.Fatal(cmds, e)
	}
	st, view := f.call(t, "GET", "/api/v1/admin/batches/"+id, "", true)
	if st != 200 {
		t.Fatal(st)
	}
	row := view["rows"].([]any)[0].(map[string]any)
	if row["commandId"] != cmds[0].CommandID || row["state"] != "queued" {
		t.Fatal("real command hidden", row)
	}
	if _, e = f.db.Exec(ctx, `DROP TRIGGER lose_batch_receipt`); e != nil {
		t.Fatal(e)
	}
	other, e := f.s.IssueAdminToken(ctx)
	if e != nil {
		t.Fatal(e)
	}
	st, res := f.callTok(t, "POST", "/api/v1/admin/batches/"+id+"/submit", "", other)
	if st != 200 {
		t.Fatal(st, res)
	}
	got := res["results"].([]any)[0].(map[string]any)
	if got["commandId"] != cmds[0].CommandID {
		t.Fatal("duplicate under another admin", got)
	}
	cmds, e = f.db.BatchCommands(ctx, id)
	if e != nil || len(cmds) != 1 {
		t.Fatal(cmds, e)
	}
}
func TestIndependentBatchAdmissionFailureStaysUnknownAndImmutable(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	id := independentBatch(t, f, 303)
	if _, e := f.db.Exec(ctx, `CREATE TRIGGER fail_batch_command BEFORE INSERT ON commands BEGIN SELECT RAISE(ABORT,'synthetic admission failure'); END`); e != nil {
		t.Fatal(e)
	}
	got := independentSubmit(t, f, id)
	if got["state"] != "submission_unknown" {
		t.Fatal(got)
	}
	st, b := f.call(t, "PUT", "/api/v1/admin/batches/"+id+"/rows/same-row", `{"target":"changed","type":303}`, true)
	if st != 409 {
		t.Fatal(st, b)
	}
	batch, _, e := f.db.GetBatch(ctx, id)
	if e != nil {
		t.Fatal(e)
	}
	var rows []batchRowDraft
	if e = json.Unmarshal([]byte(batch.RowsJSON), &rows); e != nil {
		t.Fatal(e)
	}
	if rows[0].Target != "synthetic-target" {
		t.Fatal("changed payload")
	}
	if _, e = f.db.Exec(ctx, `DROP TRIGGER fail_batch_command`); e != nil {
		t.Fatal(e)
	}
	again := independentSubmit(t, f, id)
	if again["state"] != "submission_unknown" {
		t.Fatal(again)
	}
	cmds, e := f.db.BatchCommands(ctx, id)
	if e != nil || len(cmds) != 0 {
		t.Fatal("unknown retried automatically", cmds, e)
	}
}

func TestIndependentBatchCancelPreservesUnresolvedRows(t *testing.T) {
	for _, state := range []string{"submitting", "submission_unknown", "awaiting_approval"} {
		t.Run(state, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			id := independentBatch(t, f, 303)
			b, _, e := f.db.GetBatch(ctx, id)
			if e != nil {
				t.Fatal(e)
			}
			rows, _ := parseBatchRows(b.RowsJSON)
			rows[0].Receipt = &batchRowReceipt{State: state, ApprovalID: "synthetic-approval"}
			if e = f.s.updateBatchRows(ctx, id, b.RowsJSON, rows, b.Status); e != nil {
				t.Fatal(e)
			}
			st, out := f.call(t, "POST", "/api/v1/admin/batches/"+id+"/cancel", "", true)
			if st != 200 {
				t.Fatal(st, out)
			}
			got := out["results"].([]any)[0].(map[string]any)
			want := state
			if want == "submitting" {
				want = "submission_unknown"
			}
			if got["state"] != want || got["cancelled"] != false || got["approvalId"] != "synthetic-approval" {
				t.Fatal("uncertainty erased", got)
			}
			cmds, e := f.db.BatchCommands(ctx, id)
			if e != nil || len(cmds) != 0 {
				t.Fatal(cmds, e)
			}
		})
	}
}
