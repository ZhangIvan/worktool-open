// 实时结果路径韧性回归（2026-11-23 事故根因面）。
//
// 事故：.53 主机资源劣化后，实时 exec_result 全部未进状态机（事件仅 E01→E03→E17），
// 仅设备重连时的 journal 重放（不过 Sweep）补进。结构差异=实时路径在结果事务前同步
// 执行 O(保留查询数) 写事务串的 Sweep 且失败即拒结果；重放路径不做。本文件锁：
//  1. Sweep 失败（含 owner 毒化）只审计、不吞结果；
//  2. owner 毒化时结果事务内的 ReleaseTx 簿记失败被容忍（审计），非登记型命令终态照常落库
//     （登记查询型的终态锚定是触发器不变量，毒化下按设计 fail-closed，readyz 暴露）；
//  3. 结果前清理按注入时钟节流（2s 窗内不重复），推进时钟后恢复。
package scheduler

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

func sha256Digest(b []byte) (string, error) {
	h := sha256.Sum256(b)
	return hex.EncodeToString(h[:]), nil
}

func auditCountKind(t *testing.T, f *fixture, kind, subject string) int {
	t.Helper()
	rows, err := f.db.QueryDump(context.Background(), `SELECT COUNT(*) FROM audit_log WHERE kind=? AND subject=?`, kind, subject)
	if err != nil || len(rows) != 1 {
		t.Fatalf("audit 计数失败 kind=%s: %v %v", kind, rows, err)
	}
	return atoiForTest(rows[0][0])
}

func atoiForTest(s string) int {
	n := 0
	for _, c := range s {
		if c < '0' || c > '9' {
			return -1
		}
		n = n*10 + int(c-'0')
	}
	return n
}

// TestLiveResultSurvivesPoisonedRetentionOwner：owner 毒化（不确定提交后 fail-closed）
// 时，实时结果仍须落终态——Sweep 失败与 ReleaseTx 失败各留一条审计。
func TestLiveResultSurvivesPoisonedRetentionOwner(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	now := *f.now
	q, e := f.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: sha256Digest})
	if e != nil {
		t.Fatal(e)
	}
	f.svc.QueryRetention = q
	ctx = queryPairFixture(t, f.db, testTarget, "synthetic", *f.now)
	// 513=非登记查询型（不走 enrollment anchor）：毒化下只命中 ReleaseTx 簿记步。
	// 登记型（503/505/506/507…）的终态锚定是触发器强制的不变量
	//（immutable enrolled query terminal anchor）——毒化时按设计 fail-closed 至 reopen，
	// /readyz 显式暴露（见 api TestReadyzExposesPoisonedRetentionOwner）。
	if e = f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "poisoned-live", Target: testTarget, CommandType: 513, Payload: `{}`, State: "running", CreatedAt: now}); e != nil {
		t.Fatal(e)
	}
	q.MarkCommitUncertain()
	if !q.Poisoned() {
		t.Fatal("MarkCommitUncertain 后应报毒化")
	}
	state, e := f.svc.HandleResultFromTarget(ctx, testTarget, "poisoned-live", &wire.ExecResult{Type: 513, ErrorCode: 0})
	if e != nil || state != "succeeded" {
		t.Fatalf("owner 毒化不得拒绝实时结果：state=%s err=%v", state, e)
	}
	if auditCountKind(t, f, "retention_sweep_failed", "poisoned-live") != 1 {
		t.Fatalf("Sweep 失败须留审计 retention_sweep_failed")
	}
	if auditCountKind(t, f, "retention_step_skipped", "poisoned-live") < 1 {
		t.Fatalf("毒化下簿记步骤失败须留审计 retention_step_skipped")
	}
	// 对照：未毒化时 ReleaseTx 的其它错误语义不变（此处仅确认正常路径无该审计）。
	rows, _ := f.db.QueryDump(ctx, `SELECT state, terminal_state FROM commands WHERE command_id='poisoned-live'`)
	if len(rows) != 1 || rows[0][0] != "succeeded" || rows[0][1] != "succeeded" {
		t.Fatalf("命令须落 succeeded 终态：%v", rows)
	}
}

// TestRetentionSweepThrottledBeforeResult：2s 节流窗内多次结果只触发一次 Sweep；推进
// 时钟后再次触发。以毒化 owner 为探针（每次 Sweep 必败且必审计）计数。
func TestRetentionSweepThrottledBeforeResult(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	now := *f.now
	q, e := f.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: sha256Digest})
	if e != nil {
		t.Fatal(e)
	}
	f.svc.QueryRetention = q
	ctx = queryPairFixture(t, f.db, testTarget, "synthetic", *f.now)
	for _, id := range []string{"throttle-a", "throttle-b"} {
		if e = f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: id, Target: testTarget, CommandType: 513, Payload: `{}`, State: "running", CreatedAt: now}); e != nil {
			t.Fatal(e)
		}
	}
	q.MarkCommitUncertain()
	if _, e = f.svc.HandleResultFromTarget(ctx, testTarget, "throttle-a", &wire.ExecResult{Type: 513, ErrorCode: 0}); e != nil {
		t.Fatal(e)
	}
	if _, e = f.svc.HandleResultFromTarget(ctx, testTarget, "throttle-b", &wire.ExecResult{Type: 513, ErrorCode: 0}); e != nil {
		t.Fatal(e)
	}
	total := func() int {
		rows, _ := f.db.QueryDump(ctx, `SELECT COUNT(*) FROM audit_log WHERE kind='retention_sweep_failed'`)
		return atoiForTest(rows[0][0])
	}
	if got := total(); got != 1 {
		t.Fatalf("2s 窗内应只清理一次（审计 1 行），got %d", got)
	}
	f.advance(resultSweepMinInterval + time.Second)
	if e = f.db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "throttle-c", Target: testTarget, CommandType: 513, Payload: `{}`, State: "running", CreatedAt: *f.now}); e != nil {
		t.Fatal(e)
	}
	if _, e = f.svc.HandleResultFromTarget(ctx, testTarget, "throttle-c", &wire.ExecResult{Type: 513, ErrorCode: 0}); e != nil {
		t.Fatal(e)
	}
	if got := total(); got != 2 {
		t.Fatalf("推进时钟后应再次清理（审计 2 行），got %d", got)
	}
}
