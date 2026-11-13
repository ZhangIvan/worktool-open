// wt-backup CLI 端到端（进程内 run()）：三种模式互斥校验、快照→核验→恢复
// 全链退出码与产物。
package main

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

func buildSource(t *testing.T, path string) {
	t.Helper()
	db, err := sqlite.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := db.InsertCommand(context.Background(), nil, sqlite.Command{
		CommandID: "cli-c-1", Target: "cli-dev", CommandType: 303,
		Payload: `{"type":303}`, State: "queued", CreatedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatal(err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
}

func TestCLIInvalidUsage(t *testing.T) {
	var stdout, stderr bytes.Buffer
	for _, args := range [][]string{{}, {"-db", "x"}, {"-verify"}, {"-restore", "s"}, {"-verify", "a", "-restore", "b"}, {"extra"}} {
		if err := run(context.Background(), args, &stdout, &stderr); err == nil {
			t.Fatalf("参数 %v 应报用法错误", args)
		}
	}
}

func TestCLISnapshotVerifyRestore(t *testing.T) {
	dir := t.TempDir()
	src := filepath.Join(dir, "worktool.db")
	buildSource(t, src)
	snap := filepath.Join(dir, "snap.db")

	var out, errBuf bytes.Buffer
	if err := run(context.Background(), []string{"-db", src, "-out", snap}, &out, &errBuf); err != nil {
		t.Fatalf("快照模式失败: %v (%s)", err, errBuf.String())
	}
	if !strings.Contains(out.String(), "snapshot") {
		t.Fatalf("快照输出异常: %q", out.String())
	}
	if _, err := os.Stat(snap + ".manifest.json"); err != nil {
		t.Fatal("清单旁车文件应存在")
	}

	out.Reset()
	if err := run(context.Background(), []string{"-verify", snap}, &out, &errBuf); err != nil {
		t.Fatalf("核验模式失败: %v", err)
	}
	if !strings.Contains(out.String(), `"sha256Ok": true`) {
		t.Fatalf("核验报告异常: %q", out.String())
	}

	dest := filepath.Join(t.TempDir(), "worktool.db")
	out.Reset()
	if err := run(context.Background(), []string{"-restore", snap, "-to", dest}, &out, &errBuf); err != nil {
		t.Fatalf("恢复模式失败: %v", err)
	}
	// 恢复目标已存在 → 拒绝。
	out.Reset()
	if err := run(context.Background(), []string{"-restore", snap, "-to", dest}, &out, &errBuf); err == nil {
		t.Fatal("恢复目标已存在应拒绝")
	}
}

func TestCLIVerifyFailsOnTamper(t *testing.T) {
	dir := t.TempDir()
	src := filepath.Join(dir, "worktool.db")
	buildSource(t, src)
	snap := filepath.Join(dir, "snap.db")
	var out, errBuf bytes.Buffer
	if err := run(context.Background(), []string{"-db", src, "-out", snap}, &out, &errBuf); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(snap)
	if err != nil {
		t.Fatal(err)
	}
	raw[len(raw)-64] ^= 0x01
	if err := os.WriteFile(snap, raw, 0o644); err != nil {
		t.Fatal(err)
	}
	out.Reset()
	if err := run(context.Background(), []string{"-verify", snap}, &out, &errBuf); err == nil {
		t.Fatal("篡改后核验应失败（退出非零）")
	}
	if strings.Contains(out.String(), `"sha256Ok": true`) {
		t.Fatalf("篡改后报告不应为 sha256Ok: %q", out.String())
	}
}
