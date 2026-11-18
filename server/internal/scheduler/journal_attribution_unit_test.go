package scheduler

import (
	"context"
	"errors"
	"testing"
)

// 归属门单元级断言：身份只来自调用方传入的会话 deviceID；空身份与他方身份
// 均拒绝且零持久副作用（状态、终态、审计、outbox）。与网关层真实会话复现
// （gateway/journal_attribution_test.go）互为补充。
func TestReconcileJournalRequiresAuthenticatedTarget(t *testing.T) {
	for _, tc := range []struct {
		name string
		caller string
	}{
		{"empty-identity", ""},
		{"foreign-identity", "device-attacker-0000"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			id := f.seed(t, "running")
			auditsBefore, _ := f.db.QueryDump(ctx, "SELECT COUNT(*) FROM audit_log WHERE subject='"+id+"'")
			err := f.svc.ReconcileJournal(ctx, tc.caller, []JournalEntry{{CommandID: id, Epoch: 1, Started: true, Outcome: "success", Source: "local"}})
			if !errors.Is(err, ErrResultSourceTarget) {
				t.Fatalf("应拒绝并返回 ErrResultSourceTarget，实际 %v", err)
			}
			if st := f.state(t, id); st != "running" {
				t.Fatalf("被拒条目不得迁移状态，实际 %s", st)
			}
			audits, _ := f.db.QueryDump(ctx, "SELECT COUNT(*) FROM audit_log WHERE subject='"+id+"'")
			if len(audits) != 1 || audits[0][0] != auditsBefore[0][0] {
				t.Fatalf("被拒条目在他方任务上不得新增审计（before=%s after=%s）", auditsBefore[0][0], audits[0][0])
			}
			outbox, _ := f.db.QueryDump(ctx, "SELECT COUNT(*) FROM outbox WHERE command_id='" + id + "'")
			if len(outbox) != 1 || outbox[0][0] != "0" {
				t.Fatalf("被拒条目不得产生回调，实际 %v", outbox)
			}
		})
	}
}
