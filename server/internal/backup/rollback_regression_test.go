// X12 回滚倒退风险验证（V2 合同 §十二.X12：「回滚旧快照可能使撤销记录、
// receipt、去重和旧 pending 倒退」）。四个确定性场景把「恢复旧快照后的行为」
// 逐项钉住——倒退不是静默数据损坏，而是**可见的、可对账的状态回退**；其重放
// 副作用只在隔离副本（无回调/无设备会话）中验证，符合「恢复演练须隔离对外
// 传输」。生产含义与恢复前置检查清单见 docs/ops/BACKUP-RESTORE.md。
package backup_test

import (
	"context"
	"fmt"
	"path/filepath"
	"testing"
	"time"

	"cn.worktool.open/server/internal/backup"
	"cn.worktool.open/server/internal/store/sqlite"
)

func openDB(t *testing.T, path string) *sqlite.DB {
	t.Helper()
	db, err := sqlite.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = db.Close() })
	return db
}

func snapshotTo(t *testing.T, srcPath string) string {
	t.Helper()
	snap := filepath.Join(t.TempDir(), "snap.db")
	if _, err := backup.Snapshot(srcPath, snap); err != nil {
		t.Fatal(err)
	}
	return snap
}

func restoreFresh(t *testing.T, snap string) string {
	t.Helper()
	dest := filepath.Join(t.TempDir(), "worktool.db")
	if err := backup.RestoreCopy(snap, dest, ""); err != nil {
		t.Fatal(err)
	}
	return dest
}

// scanOne 以 store 只读原语取单行多列（字符串投影，与 QueryDump 同形态）。
func scanOne(t *testing.T, db *sqlite.DB, query string, ptrs ...any) {
	t.Helper()
	rows, err := db.QueryDump(context.Background(), query)
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 {
		t.Fatalf("scanOne: 期望恰 1 行，got %d (%q)", len(rows), query)
	}
	for i, p := range ptrs {
		switch target := p.(type) {
		case *string:
			*target = rows[0][i]
		case *int:
			fmt.Sscanf(rows[0][i], "%d", target)
		default:
			t.Fatalf("scanOne: 不支持的目标类型 %T", p)
		}
	}
}

// 场景 A（撤销倒退可见）：备份后吊销的设备在恢复副本中回到 active——倒退必须
// 可见（恢复清单要求恢复前重放撤销，否则旧令牌复活）。
func TestRollbackRevocationRegressionVisible(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	srcPath := filepath.Join(dir, "worktool.db")
	db := openDB(t, srcPath)
	now := time.Now().UTC()
	dev := sqlite.Device{DeviceID: "x12-dev-a", RobotID: "", DeviceName: "a",
		TokenHash: "aa", TokenVersion: 1, Status: "active", PairedAt: now, UpdatedAt: now}
	if err := db.UpsertDevice(ctx, dev); err != nil {
		t.Fatal(err)
	}
	snap := snapshotTo(t, srcPath)

	// 备份后生产侧执行吊销（撤销记录）。
	if _, err := db.Exec(ctx, `UPDATE devices SET status='revoked', updated_at=? WHERE device_id='x12-dev-a'`, now.UnixMilli()); err != nil {
		t.Fatal(err)
	}
	got, ok, err := db.GetDevice(ctx, "x12-dev-a")
	if err != nil || !ok || got.Status != "revoked" {
		t.Fatalf("源库吊销后应为 revoked: ok=%v status=%q err=%v", ok, got.Status, err)
	}

	restored := restoreFresh(t, snap)
	rdb := openDB(t, restored)
	rgot, ok, err := rdb.GetDevice(ctx, "x12-dev-a")
	if err != nil || !ok {
		t.Fatal(err)
	}
	if rgot.Status != "active" {
		t.Fatalf("恢复副本应回退到备份时点 active（倒退可见可对账），got %q", rgot.Status)
	}
}

// 场景 B（去重/幂等倒退）：备份后写入的幂等键在恢复副本缺失——重放同键提交
// 不再命中幂等（ok=false），会被当作新提交受理（同业务键两行指令）。倒退行为
// 钉在提交判定的确切分叉点（scheduler/pipeline.go Submit → IdempotencyGet）。
func TestRollbackMissingIdempotencyKeyDuplicateAccepted(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	srcPath := filepath.Join(dir, "worktool.db")
	db := openDB(t, srcPath)
	const idemKey = "default|actor-x|send.text|rk-1"
	const paramsHash = "deadbeef"
	now := time.Now().UTC()

	snap := snapshotTo(t, srcPath)

	// 备份后：原提交发生（幂等键 + 指令同事务落库——pipeline.go Submit 形态）。
	if err := db.IdempotencyPut(ctx, nil, idemKey, paramsHash, "cmd-original", "", now); err != nil {
		t.Fatal(err)
	}
	if err := db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "cmd-original", Target: "v1:robot-1",
		CommandType: 203, Payload: `{"type":203}`, State: "queued", CreatedAt: now}); err != nil {
		t.Fatal(err)
	}

	restored := restoreFresh(t, snap)
	rdb := openDB(t, restored)

	// 恢复副本：键缺失 → 幂等判定不命中（= 将按新提交受理）。
	if _, _, _, _, ok, err := rdb.IdempotencyGet(ctx, nil, idemKey); err != nil || ok {
		t.Fatalf("恢复副本应缺幂等键（ok=false, err=nil），got ok=%v err=%v", ok, err)
	}
	// 新提交受理成功（同业务键第二行指令——去重倒退的实际后果，可见可对账）。
	if err := rdb.IdempotencyPut(ctx, nil, idemKey, paramsHash, "cmd-duplicate", "", now); err != nil {
		t.Fatal(err)
	}
	if err := rdb.InsertCommand(ctx, nil, sqlite.Command{CommandID: "cmd-duplicate", Target: "v1:robot-1",
		CommandType: 203, Payload: `{"type":203}`, State: "queued", CreatedAt: now}); err != nil {
		t.Fatal(err)
	}
	var cmds int
	scanOne(t, rdb, `SELECT count(*) FROM commands WHERE command_id IN ('cmd-original','cmd-duplicate')`, &cmds)
	if cmds != 1 {
		t.Fatalf("恢复副本仅应含重放受理的 1 行（源库的另一行属备份后写入、不在副本），got %d", cmds)
	}
}

// 场景 C（receipt 倒退/重放）：备份后记录的入向帧 receipt 在恢复副本缺失——
// 设备重发同 eventId 被 RememberInboundEvent 当作新帧受理（dup=false，重新处理
// 并新写 receipt 行）。倒退行为钉在入向去重的确切分叉点（inbound_events 查询）。
func TestRollbackMissingInboundReceiptReplayAccepted(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	srcPath := filepath.Join(dir, "worktool.db")
	db := openDB(t, srcPath)
	now := time.Now().UTC()
	if err := db.UpsertDevice(ctx, sqlite.Device{DeviceID: "x12-dev-b", TokenHash: "bb",
		TokenVersion: 1, Status: "active", PairedAt: now, UpdatedAt: now}); err != nil {
		t.Fatal(err)
	}
	// 备份前已有事件 ev-1（含 receipt）——恢复副本内未倒退的对照组。
	if _, _, err := db.RememberInboundEvent(ctx, "x12-dev-b", "ev-1", "digest-1", "rcpt-1", now); err != nil {
		t.Fatal(err)
	}

	snap := snapshotTo(t, srcPath)

	// 备份后：设备上报事件 ev-2，receipt 落库（生产侧已消费该帧）。
	dup, conflict, err := db.RememberInboundEvent(ctx, "x12-dev-b", "ev-2", "digest-2", "rcpt-2", now)
	if err != nil || dup || conflict {
		t.Fatalf("源库首记 ev-2 应为新帧: dup=%v conflict=%v err=%v", dup, conflict, err)
	}

	restored := restoreFresh(t, snap)
	rdb := openDB(t, restored)

	// 恢复副本缺 ev-2 → 重放被当作新帧受理（receipt 倒退的重放后果；隔离副本
	// 内验证，无对外传输）。
	dup2, conflict2, err := rdb.RememberInboundEvent(ctx, "x12-dev-b", "ev-2", "digest-2", "rcpt-2b", now)
	if err != nil || dup2 || conflict2 {
		t.Fatalf("恢复副本重放 ev-2 应被当新帧受理（dup=false）：dup=%v conflict=%v err=%v", dup2, conflict2, err)
	}
	if _, ok, err := rdb.GetInboundReceipt(ctx, "x12-dev-b", "ev-2"); err != nil || !ok {
		t.Fatalf("重放后新 receipt 应在场: ok=%v err=%v", ok, err)
	}
	// 对照：未倒退的 ev-1（备份前已有）在恢复副本重放仍幂等命中（dup=true）。
	dup1, _, err := rdb.RememberInboundEvent(ctx, "x12-dev-b", "ev-1", "digest-1", "rcpt-1", now)
	if err != nil || !dup1 {
		t.Fatalf("恢复副本重放 ev-1 应幂等命中（receipt 在场不倒退）：dup=%v err=%v", dup1, err)
	}
}

// 场景 D（旧 pending 复活）：备份后已投递(delivered)的 outbox 行在恢复副本中
// 回到 pending——重新启用回调将重投（重复回调风险）。倒退可见：恢复副本内
// 该行状态 = pending 且 attempts 回退，恢复清单要求先对账再放开回调。
func TestRollbackDeliveredOutboxResurrectsPending(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	srcPath := filepath.Join(dir, "worktool.db")
	db := openDB(t, srcPath)
	now := time.Now().UTC()
	if err := db.EnqueueOutbox(ctx, nil, "exec_result", "cmd-s1", map[string]any{"k": 1}, now); err != nil {
		t.Fatal(err)
	}

	snap := snapshotTo(t, srcPath)

	// 备份后：worker 投递成功 → delivered（含 attempts/updated_at 推进）。
	if _, err := db.Exec(ctx, `UPDATE outbox SET status='delivered', attempts=1, http_status=200, updated_at=? WHERE command_id='cmd-s1'`, now.UnixMilli()); err != nil {
		t.Fatal(err)
	}

	restored := restoreFresh(t, snap)
	rdb := openDB(t, restored)
	var status string
	var attempts int
	scanOne(t, rdb, `SELECT status, attempts FROM outbox WHERE command_id='cmd-s1'`, &status, &attempts)
	if status != "pending" || attempts != 0 {
		t.Fatalf("恢复副本应回退到 pending/attempts=0（复活可见）：got status=%s attempts=%d", status, attempts)
	}
}
