package gateway_test

import (
	"context"
	"database/sql"
	"encoding/json"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

// W11 独立审计 F1 修复的锚定测试：StepReliableBatch 必须把「已被 inbox 持久
// 退避/HELD 吸收的记录级失败」（processed=true）与「批级故障」（processed=false
// 或装配/参数/sweep 层错误）分离为两个返回值——生产 worker 只对后者 fail-stop。

func TestStepReliableBatchRecordFailureIsNotFatal(t *testing.T) {
	ctx := context.Background()
	limits := sqlite.DefaultReliableLimits()
	limits.MaxAttempts = 2
	a, m, binding := productionFixtureWithReports(t, limits,
		func(a *testApp) func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error) {
			return a.apiSrv.HandleEventFrameItemsTx
		})
	c, sid, _ := openProductionSession(t, a, m, binding)
	e := productionEvent(t, m, binding, "", "report", `[{"type":301,"message":"step"}]`)
	sendReliable(t, c, sid, e, true)
	if _, err := a.db.Exec(ctx, `CREATE TRIGGER reliable_step_abort BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT,'synthetic fault'); END`); err != nil {
		t.Fatal(err)
	}
	// 记录级失败：n=1（已处理）、recordErrs 非空、fatal 必须为 nil——worker 继续。
	n, recordErrs, fatal := a.hub.StepReliableBatch(ctx, 1)
	if n != 1 || recordErrs == nil || fatal != nil {
		t.Fatalf("记录级失败分类不符 n=%d recordErrs=%v fatal=%v", n, recordErrs, fatal)
	}
	if got := reliableCount(t, a, `SELECT attempts||':'||state FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID); got != "1:PENDING" {
		t.Fatalf("退避态不符: %s", got)
	}
	a.hub.SetNow(func() time.Time { return time.Now().Add(3 * time.Second) })
	if n, recordErrs, fatal := a.hub.StepReliableBatch(ctx, 1); n != 1 || recordErrs == nil || fatal != nil {
		t.Fatalf("HELD 轮分类不符 n=%d recordErrs=%v fatal=%v", n, recordErrs, fatal)
	}
	if got := reliableCount(t, a, `SELECT attempts||':'||state FROM reliable_inbox_v1 WHERE event_id=?`, e.LogicalEventID); got != "2:HELD" {
		t.Fatalf("HELD 态不符: %s", got)
	}
}

func TestStepReliableBatchFatalClassification(t *testing.T) {
	ctx := context.Background()
	a, m, binding := productionFixtureWithReports(t, sqlite.DefaultReliableLimits(),
		func(a *testApp) func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error) {
			return a.apiSrv.HandleEventFrameItemsTx
		})
	_, _, _ = openProductionSession(t, a, m, binding)
	// 批级 1：非法 limit ⇒ fatal（worker 停机类）。
	if n, recordErrs, fatal := a.hub.StepReliableBatch(ctx, 0); n != 0 || recordErrs != nil || fatal == nil {
		t.Fatalf("非法 limit 应为 fatal n=%d recordErrs=%v fatal=%v", n, recordErrs, fatal)
	}
	// 批级 2：装配缺席 ⇒ fatal（worker 停机类）。
	bare := newTestApp(t)
	if _, _, fatal := bare.hub.StepReliableBatch(ctx, 4); fatal == nil {
		t.Fatal("未装配应返回 fatal")
	}
	// 兼容包装：ProcessReliableBatch 仍聚合两类错误（既有测试契约不变）。
	if n, err := a.hub.ProcessReliableBatch(ctx, 0); n != 0 || err == nil {
		t.Fatalf("兼容包装应聚合 fatal n=%d err=%v", n, err)
	}
}
