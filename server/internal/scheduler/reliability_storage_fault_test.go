package scheduler

import (
	"context"
	"testing"
	"time"
)

// Real SQLite failures after transition work must not publish partial state or receipts.
func TestReliabilityStorageFaultRollback(t *testing.T) {
	for _, scenario := range []string{"queued-expiry-outbox", "ack-expiry-audit", "restart-recovery-audit"} {
		t.Run(scenario, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			state := "dispatched"
			if scenario == "queued-expiry-outbox" {
				state = "queued"
			}
			id := f.seed(t, state)
			f.advance(25 * time.Hour)
			count := func(table string) string {
				r, e := f.db.QueryDump(ctx, "SELECT count(*) FROM "+table)
				if e != nil {
					t.Fatal(e)
				}
				return r[0][0]
			}
			before := map[string]string{}
			for _, table := range []string{"command_events", "audit_log", "outbox"} {
				before[table] = count(table)
			}
			table := "audit_log"
			if scenario == "queued-expiry-outbox" {
				table = "outbox"
			}
			if _, e := f.db.Exec(ctx, "CREATE TRIGGER synthetic_storage_failure BEFORE INSERT ON "+table+" BEGIN SELECT RAISE(ABORT,'synthetic storage failure'); END"); e != nil {
				t.Fatal(e)
			}
			run := func() ([]string, error) {
				switch scenario {
				case "queued-expiry-outbox":
					return f.svc.ScanQueuedTTL(ctx, QueuedTTLDefault)
				case "ack-expiry-audit":
					return f.svc.ScanAckTTL(ctx)
				default:
					return f.svc.RecoverInflight(ctx)
				}
			}
			changed, e := run()
			if e == nil || len(changed) != 0 {
				t.Fatal("fault reported as applied", changed, e)
			}
			if got := f.state(t, id); got != state {
				t.Fatal("state escaped rollback", got)
			}
			for table, n := range before {
				if count(table) != n {
					t.Fatal("partial durable side effect", table)
				}
			}
			if _, e = f.db.Exec(ctx, `DROP TRIGGER synthetic_storage_failure`); e != nil {
				t.Fatal(e)
			}
			changed, e = run()
			if e != nil || len(changed) != 1 || changed[0] != id {
				t.Fatal("recovery did not apply once", changed, e)
			}
			want := "execution_unknown"
			if state == "queued" {
				want = "cancelled"
			}
			if f.state(t, id) != want {
				t.Fatal("invented terminal state")
			}
			for _, table := range []string{"command_events", "audit_log", "outbox"} {
				before[table] = count(table)
			}
			changed, e = run()
			if e != nil || len(changed) != 0 {
				t.Fatal("duplicate recovery", changed, e)
			}
			for table, n := range before {
				if count(table) != n {
					t.Fatal("duplicate durable side effect", table)
				}
			}
			queued, e := f.svc.QueuedForTarget(ctx, testTarget, 64)
			if e != nil || len(queued) != 0 {
				t.Fatal("unknown/cancelled command became dispatchable", e)
			}
		})
	}
}
