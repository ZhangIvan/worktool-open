package main

import (
	"context"
	"io"
	"net"
	"path/filepath"
	"testing"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// TestRunIssueTokensDoesNotRunCrashRecovery（2026-11-26 独立审计发现）：
// 签发管理/审批令牌是一次性的管理动作，运维会在服务在线时执行（infra/prod/install.sh issue-tokens）。
// 修前签发进程照常跑完整启动序列里的崩溃恢复，把在途指令（dispatched/acked/running）当成
// 「服务端重启遗留」迁入 execution_unknown，并令同风险级 L1/L2 新指令被 FR-53 冻结。
//
// 库里放一条已派发（E03）的指令 → 依次签发两枚令牌 → 该指令必须仍是 dispatched；
// 随后一次**正常**启动仍要做崩溃恢复（证明修复没有把恢复本身关掉）。
func TestRunIssueTokensDoesNotRunCrashRecovery(t *testing.T) {
	ctx := context.Background()
	dbPath := filepath.Join(t.TempDir(), "wt.db")
	db, err := sqlite.Open(dbPath)
	if err != nil {
		t.Fatal(err)
	}
	svc := scheduler.New(db, statemachine.Default())
	res, err := svc.Submit(ctx, scheduler.SubmitRequest{
		Target: "synthetic-device", CommandType: 203, RiskClass: "L0", Payload: `{"type":203}`,
	})
	if err != nil {
		t.Fatalf("提交夹具指令失败: %v", err)
	}
	id := res.CommandID
	if err := svc.MarkDispatched(ctx, id, 1, 1, wire.NewUUID()); err != nil {
		t.Fatalf("E03 失败: %v", err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}

	state := func() string {
		d, err := sqlite.Open(dbPath)
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = d.Close() }()
		rows, err := d.QueryDump(ctx, `SELECT state FROM commands WHERE command_id=?`, id)
		if err != nil || len(rows) != 1 {
			t.Fatalf("读取指令状态失败: rows=%v err=%v", rows, err)
		}
		return rows[0][0]
	}

	if got := state(); got != "dispatched" {
		t.Fatalf("前置: 夹具指令应为 dispatched，实际 %s", got)
	}
	for _, flag := range []string{"-issue-admin-token", "-issue-approver-token"} {
		if err := run(ctx, []string{flag, "-db", dbPath}, nil, io.Discard, io.Discard, nil); err != nil {
			t.Fatalf("%s 应干净退出: %v", flag, err)
		}
		if got := state(); got != "dispatched" {
			t.Fatalf("%s 在服务在线时执行，不得把在途指令迁走: state=%s", flag, got)
		}
	}

	// 正常启动（不带签发旗标）仍然执行崩溃恢复。
	srvCtx, cancel := context.WithCancel(ctx)
	ready := make(chan struct{})
	errCh := make(chan error, 1)
	go func() {
		errCh <- run(srvCtx, []string{"-listen", "127.0.0.1:0", "-db", dbPath}, nil, io.Discard, io.Discard, func(_ net.Addr) { close(ready) })
	}()
	select {
	case <-ready:
	case err := <-errCh:
		t.Fatalf("正常启动失败: %v", err)
	}
	cancel()
	if err := <-errCh; err != nil {
		t.Fatalf("优雅关停后应返回 nil: %v", err)
	}
	if got := state(); got != "execution_unknown" {
		t.Fatalf("正常启动应执行崩溃恢复（E06）：state=%s", got)
	}
}

// TestRunIssueTokensDoesNotRunD2Recovery（2026-11-27 独立审计）：上一测试不带 -enable-query-retention，
// D2 那一处恢复根本没进——只删那一处的守卫它照样绿。这里直接往查询保留表放一条 inflight 行。
func TestRunIssueTokensDoesNotRunD2Recovery(t *testing.T) {
	ctx := context.Background()
	dbPath := filepath.Join(t.TempDir(), "d2.db")
	// 先带 D2 旗标签发一次：建表（也顺带验证 D2 模式下签发可用）。
	if err := run(ctx, []string{"-issue-admin-token", "-db", dbPath, "-enable-query-retention"}, nil, io.Discard, io.Discard, nil); err != nil {
		t.Fatalf("D2 模式签发管理令牌失败: %v", err)
	}
	seed := func() {
		db, err := sqlite.Open(dbPath)
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = db.Close() }()
		if _, err := db.Exec(ctx, `DELETE FROM query_retention_v1 WHERE command_id='synthetic-inflight'`); err != nil {
			t.Fatal(err)
		}
		if _, err := db.Exec(ctx, `INSERT INTO query_retention_v1(command_id,target,type,mode,policy_version,first_admit,
			body_expires,data_state,delivery_state,body,digest,ready)
			VALUES('synthetic-inflight','synthetic-device',506,'B',1,1,9999999999999,'observed','inflight','{}','deadbeef',1)`); err != nil {
			t.Fatal(err)
		}
	}
	deliveryState := func() string {
		db, err := sqlite.Open(dbPath)
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = db.Close() }()
		rows, err := db.QueryDump(ctx, `SELECT delivery_state FROM query_retention_v1 WHERE command_id='synthetic-inflight'`)
		if err != nil || len(rows) != 1 {
			t.Fatalf("读取 D2 行失败: rows=%v err=%v", rows, err)
		}
		return rows[0][0]
	}

	seed()
	for _, flag := range []string{"-issue-admin-token", "-issue-approver-token"} {
		if err := run(ctx, []string{flag, "-db", dbPath, "-enable-query-retention"}, nil, io.Discard, io.Discard, nil); err != nil {
			t.Fatalf("%s 应干净退出: %v", flag, err)
		}
		if got := deliveryState(); got != "inflight" {
			t.Fatalf("%s 在服务在线时执行，不得把 D2 在途行迁走: delivery_state=%s", flag, got)
		}
	}

	// 对照：正常启动（带 D2 旗标）必须执行 D2 恢复——证明上面的断言不是空过。
	srvCtx, cancel := context.WithCancel(ctx)
	ready := make(chan struct{})
	errCh := make(chan error, 1)
	go func() {
		errCh <- run(srvCtx, []string{"-listen", "127.0.0.1:0", "-db", dbPath, "-enable-query-retention"}, nil, io.Discard, io.Discard, func(_ net.Addr) { close(ready) })
	}()
	select {
	case <-ready:
	case err := <-errCh:
		t.Fatalf("带 D2 的正常启动失败: %v", err)
	}
	cancel()
	if err := <-errCh; err != nil {
		t.Fatalf("优雅关停后应返回 nil: %v", err)
	}
	if got := deliveryState(); got != "delivery_unknown" {
		t.Fatalf("正常启动应执行 D2 崩溃恢复：delivery_state=%s", got)
	}
}
