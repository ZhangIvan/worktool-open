package admin

import (
	"context"
	"net/http"
	"testing"
)

func TestApprovalDecisionAuditFailureRollsBackHTTP(t *testing.T) {
	for _, decision := range []string{"approve", "reject"} {
		t.Run(decision, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			ap := newApprovalDirect(t, f, "synthetic-requester", "synthetic-device")
			if _, err := f.db.Exec(ctx, `CREATE TRIGGER fail_approval_audit BEFORE INSERT ON audit_log WHEN NEW.kind='approval_decided' BEGIN SELECT RAISE(ABORT,'synthetic audit failure'); END`); err != nil {
				t.Fatal(err)
			}
			path := "/api/v1/admin/approvals/" + ap.ApprovalID + "/decision"
			body := `{"decision":"` + decision + `"}`
			if st, _ := f.callTok(t, http.MethodPost, path, body, f.approverToken); st != 500 {
				t.Fatalf("want fault response got %d", st)
			}
			got, ok, err := f.db.GetApproval(ctx, ap.ApprovalID)
			if err != nil || !ok || got.Status != "pending" || got.Approver != "" {
				t.Fatalf("failed HTTP must leave no effective decision: %+v %v", got, err)
			}
			if _, err = f.db.Exec(ctx, `DROP TRIGGER fail_approval_audit`); err != nil {
				t.Fatal(err)
			}
			if st, _ := f.callTok(t, http.MethodPost, path, body, f.approverToken); st != 200 {
				t.Fatalf("explicit retry after checking pending got %d", st)
			}
			if st, _ := f.callTok(t, http.MethodPost, path, body, f.approverToken); st != 409 {
				t.Fatalf("duplicate decision got %d", st)
			}
			rows, err := f.db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE kind='approval_decided'`)
			if err != nil || rows[0][0] != "1" {
				t.Fatal(rows, err)
			}
		})
	}
}
