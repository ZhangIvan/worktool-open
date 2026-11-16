package main

import (
	"context"
	"io"
	"net"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

// W11 Q2：-enable-reliable 的 boot 期装配行为（run() 级）。
// 全部使用临时 SQLite 文件与 127.0.0.1 回环监听，无真实网段。

// bootOnce 以给定参数启动 run()，等待就绪地址；返回取消函数与结束通道。
func bootOnce(t *testing.T, ctx context.Context, args []string) (net.Addr, func(), <-chan error) {
	t.Helper()
	ready := make(chan net.Addr, 1)
	done := make(chan error, 1)
	go func() {
		done <- run(ctx, args, nil, io.Discard, io.Discard, func(a net.Addr) { ready <- a })
	}()
	var addr net.Addr
	select {
	case addr = <-ready:
	case err := <-done:
		t.Fatalf("boot 提前退出: %v", err)
	case <-time.After(8 * time.Second):
		t.Fatal("boot 超时")
	}
	cancel := func() {
		select {
		case err := <-done:
			if err != nil {
				t.Errorf("关闭异常: %v", err)
			}
		case <-time.After(8 * time.Second):
			t.Error("关闭超时")
		}
	}
	return addr, cancel, done
}

func TestReliableFlagDefaultOffZeroAssembly(t *testing.T) {
	path := filepath.Join(t.TempDir(), "reliable-off.sqlite")
	ctx, cancelCtx := context.WithCancel(context.Background())
	defer cancelCtx()
	// 初始化库 schema（一次性运维入口运行即退出）。
	if err := run(context.Background(), []string{"-db", path, "-issue-admin-token"}, nil, io.Discard, io.Discard, nil); err != nil {
		t.Fatal(err)
	}
	ctxBoot, cancelBoot := context.WithCancel(ctx)
	_, waitShutdown, _ := bootOnce(t, ctxBoot, []string{"-db", path, "-listen=127.0.0.1:0", "-enable-query-retention"})
	db, err := sqlite.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	rows, err := db.QueryDump(context.Background(), `SELECT count(*) FROM sqlite_master WHERE name LIKE 'reliable_%'`)
	if err != nil || len(rows) != 1 || rows[0][0] != "0" {
		t.Fatalf("flag 空不得打开 reliable 命名空间: %v %v", rows, err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	cancelBoot()
	waitShutdown()
}

func TestReliableFlagRejectsBootWithoutAuthenticatedRealm(t *testing.T) {
	path := filepath.Join(t.TempDir(), "reliable-missing.sqlite")
	if err := run(context.Background(), []string{"-db", path, "-issue-admin-token"}, nil, io.Discard, io.Discard, nil); err != nil {
		t.Fatal(err)
	}
	// 库内从未协商配对（无 recovery_authority）⇒ 拒启 fail-closed。
	err := run(context.Background(), []string{"-db", path, "-listen=127.0.0.1:0", "-enable-query-retention",
		"-enable-reliable=" + strings.Repeat("ab", 32)}, nil, io.Discard, io.Discard, nil)
	if err == nil || !strings.Contains(err.Error(), "production reliable assembly") {
		t.Fatalf("无权威库未被拒启: %v", err)
	}
	// scope 形状非法同样在配置层拒启。
	err = run(context.Background(), []string{"-db", path, "-listen=127.0.0.1:0", "-enable-query-retention",
		"-enable-reliable=worktool-prod-v1"}, nil, io.Discard, io.Discard, nil)
	if err == nil || !strings.Contains(err.Error(), "-enable-reliable") {
		t.Fatalf("自由标签未被拒启: %v", err)
	}
}

func TestReliableFlagBootsWithAuthenticatedRealm(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "reliable-prod.sqlite")
	if err := run(ctx, []string{"-db", path, "-issue-admin-token"}, nil, io.Discard, io.Discard, nil); err != nil {
		t.Fatal(err)
	}
	db, err := sqlite.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	// 直接在库内完成一次协商配对（与 api pair 同一权威事务），取 realm。
	now := time.Now().UTC()
	identity, err := db.RegisterRecoveryPair(ctx, sqlite.Device{
		DeviceID: "device-boot-0001", DeviceName: "boot fixture", Status: "active",
		TokenHash: "synthetic-boot-hash", TokenVersion: 1,
		Ed25519PublicKey: "synthetic-boot-ed", DeviceX25519Public: "synthetic-boot-x",
		PairedAt: now, UpdatedAt: now,
	}, sqlite.Session{SessionID: "synthetic-boot-session", DeviceID: "device-boot-0001", CreatedAt: now})
	if err != nil {
		t.Fatal(err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	// realm 精确相等 ⇒ 装配成功（reliable 命名空间在场 = 打开了 inbox），worker 随 ctx 退出。
	ctxBoot, cancelBoot := context.WithCancel(ctx)
	_, waitShutdown, _ := bootOnce(t, ctxBoot, []string{"-db", path, "-listen=127.0.0.1:0",
		"-enable-query-retention", "-enable-reliable=" + identity.Realm})
	check, err := sqlite.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	rows, err := check.QueryDump(context.Background(), `SELECT count(*) FROM sqlite_master WHERE name='reliable_inbox_v1'`)
	if err != nil || len(rows) != 1 || rows[0][0] != "1" {
		t.Fatalf("生产装配未打开 inbox: %v %v", rows, err)
	}
	if err := check.Close(); err != nil {
		t.Fatal(err)
	}
	cancelBoot()
	waitShutdown()
	// 错误 realm（同库）⇒ 拒启。
	wrong := strings.Repeat("cd", 32)
	if wrong == identity.Realm {
		wrong = strings.Repeat("ef", 32)
	}
	if err := run(ctx, []string{"-db", path, "-listen=127.0.0.1:0", "-enable-query-retention",
		"-enable-reliable=" + wrong}, nil, io.Discard, io.Discard, nil); err == nil || !strings.Contains(err.Error(), "scope does not match") {
		t.Fatalf("错误 realm 未被拒启: %v", err)
	}
}
