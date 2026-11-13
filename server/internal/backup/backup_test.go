// backup 包核心属性测试（V2 合同 §十二.X12「主库+WAL/SHM 处理方案经核实的
// 接口」）：以 modernc.org/sqlite 实测锁定 VACUUM INTO 快照的五项性质——
// ① WAL 折叠：未 checkpoint 的已提交写入进快照；
// ② 自含：快照单文件在新目录可开，无需 -wal/-shm（只读打开也不产生副件）；
// ③ 时点一致：备份之后的写入不入快照（RPO 语义的机制面）；
// ④ schema 成套：schema_migrations 版本集逐项保留；
// ⑤ 篡改可检：字节篡改被 sha256 校验拦截。
package backup

import (
	"context"
	"database/sql"
	"os"
	"path/filepath"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

func openSeeded(t *testing.T, path string) *sqlite.DB {
	t.Helper()
	db, err := sqlite.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	return db
}

func insertCommandRow(t *testing.T, db *sqlite.DB, id string) {
	t.Helper()
	err := db.InsertCommand(context.Background(), nil, sqlite.Command{
		CommandID: id, Target: "x12-dev-1", CommandType: 303,
		Payload: `{"type":303}`, State: "queued", CreatedAt: time.Now().UTC(),
	})
	if err != nil {
		t.Fatal(err)
	}
}

func countRows(t *testing.T, path, table string) int64 {
	t.Helper()
	raw, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = raw.Close() }()
	var n int64
	if err := raw.QueryRow(`SELECT count(*) FROM ` + table).Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n
}

// ①+②：源库连接保持打开（WAL 未合并），快照折入已提交 WAL 帧且自含。
func TestSnapshotFoldsWALAndSelfContained(t *testing.T) {
	dir := t.TempDir()
	srcPath := filepath.Join(dir, "src.db")
	db := openSeeded(t, srcPath)
	defer func() { _ = db.Close() }()

	// 强制 WAL 先清零（TRUNCATE 合并既有帧），随后的两条写入只落未合并 WAL——
	// 若快照未折叠 WAL 帧就读不到这两行（排除自动 checkpoint 恰好合并的假阳性）。
	if _, err := db.Exec(context.Background(), `PRAGMA wal_checkpoint(TRUNCATE)`); err != nil {
		t.Fatal(err)
	}
	insertCommandRow(t, db, "x12-c-1")
	insertCommandRow(t, db, "x12-c-2")
	walFi, walErr := os.Stat(srcPath + "-wal")
	if walErr != nil {
		t.Logf("note: -wal 不在场（%v）；折叠断言仍以下方行数为准", walErr)
	} else if walFi.Size() == 0 {
		t.Log("note: -wal 为空（写入门叶页恰被即时合并）；折叠断言仍以下方行数为准")
	} else {
		t.Logf("evidence: 未合并 WAL %d bytes（快照须折叠该帧集）", walFi.Size())
	}

	snapPath := filepath.Join(dir, "snap.db")
	m, err := Snapshot(srcPath, snapPath)
	if err != nil {
		t.Fatal(err)
	}
	if got := countRows(t, snapPath, "commands"); got != 2 {
		t.Fatalf("快照应含 2 条已提交命令（WAL 折叠），got %d", got)
	}
	if m.Source.JournalMode != "wal" {
		t.Fatalf("源库 journal_mode 应为 wal（store.Open 固定），got %q", m.Source.JournalMode)
	}
	// 快照旁不得有副件（Snapshot 内部已拒；此处对文件系统再核一次）。
	for _, suffix := range []string{"-wal", "-shm"} {
		if _, err := os.Stat(snapPath + suffix); err == nil {
			t.Fatalf("快照旁不应存在 %s 副件", suffix)
		}
	}
	// 自含：把快照单独拷到全新目录，只读打开可用。
	fresh := filepath.Join(t.TempDir(), "copy.db")
	raw, err := os.ReadFile(snapPath)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(fresh, raw, 0o644); err != nil {
		t.Fatal(err)
	}
	if got := countRows(t, fresh, "commands"); got != 2 {
		t.Fatalf("自含快照副本应可独立读取 2 条命令，got %d", got)
	}
}

// ③：备份后的写入不入快照；Verify 对未变快照通过。
func TestSnapshotExcludesPostBackupWrites(t *testing.T) {
	dir := t.TempDir()
	srcPath := filepath.Join(dir, "src.db")
	db := openSeeded(t, srcPath)
	defer func() { _ = db.Close() }()
	insertCommandRow(t, db, "x12-c-1")

	snapPath := filepath.Join(dir, "snap.db")
	if _, err := Snapshot(srcPath, snapPath); err != nil {
		t.Fatal(err)
	}
	insertCommandRow(t, db, "x12-c-post-backup") // 备份后的生产写入（RPO 窗口）
	if got := countRows(t, snapPath, "commands"); got != 1 {
		t.Fatalf("快照时点一致性破坏：备份后写入不应出现，got %d 行", got)
	}
	if _, err := Verify(snapPath, ""); err != nil {
		t.Fatalf("未变快照 Verify 应通过: %v", err)
	}
}

// ④：schema_migrations 成套保留（当前时代 = 1..11）。
func TestSnapshotPreservesSchemaSet(t *testing.T) {
	dir := t.TempDir()
	srcPath := filepath.Join(dir, "src.db")
	db := openSeeded(t, srcPath)
	defer func() { _ = db.Close() }()

	snapPath := filepath.Join(dir, "snap.db")
	m, err := Snapshot(srcPath, snapPath)
	if err != nil {
		t.Fatal(err)
	}
	if len(m.Snapshot.SchemaMigrations) != 11 {
		t.Fatalf("快照 schema 版本集应成套 1..11，got %v", m.Snapshot.SchemaMigrations)
	}
	for i, v := range m.Snapshot.SchemaMigrations {
		if v != int64(i+1) {
			t.Fatalf("快照 schema 版本集应连续 1..11，got %v", m.Snapshot.SchemaMigrations)
		}
	}
}

// ⑤：单字节篡改被校验拦截（哈希面）；拒绝覆盖与拒绝非 WorkTool 库。
func TestVerifyDetectsTamperAndGuardrails(t *testing.T) {
	dir := t.TempDir()
	srcPath := filepath.Join(dir, "src.db")
	db := openSeeded(t, srcPath)
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	snapPath := filepath.Join(dir, "snap.db")
	if _, err := Snapshot(srcPath, snapPath); err != nil {
		t.Fatal(err)
	}
	// 拒绝覆盖既有快照。
	if _, err := Snapshot(srcPath, snapPath); err == nil {
		t.Fatal("重复快照到同一路径应拒绝覆盖")
	}
	// 篡改副本字节 → sha256 校验失败。
	tampered := filepath.Join(dir, "tampered.db")
	raw, err := os.ReadFile(snapPath)
	if err != nil {
		t.Fatal(err)
	}
	raw[len(raw)/2] ^= 0xFF
	if err := os.WriteFile(tampered, raw, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(snapPath+".manifest.json", tampered+".manifest.json"); err != nil {
		t.Fatal(err)
	}
	report, err := Verify(tampered, "")
	if err == nil {
		t.Fatal("篡改快照应校验失败")
	}
	if report.SHA256OK {
		t.Fatal("篡改后 sha256 不应匹配")
	}
	// 拒绝非 WorkTool 库（无 schema_migrations）。
	plain := filepath.Join(dir, "plain.db")
	pdb, err := sql.Open("sqlite", plain)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := pdb.Exec(`CREATE TABLE t(x)`); err != nil {
		t.Fatal(err)
	}
	if err := pdb.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := Snapshot(plain, filepath.Join(dir, "plain-snap.db")); err == nil {
		t.Fatal("非 WorkTool 库（缺 schema_migrations）应拒绝快照")
	}
}

// RestoreCopy 往返：校验通过 → 放置 → 副本哈希与清单一致 → 已存在目标拒绝。
func TestRestoreCopyRoundTrip(t *testing.T) {
	dir := t.TempDir()
	srcPath := filepath.Join(dir, "src.db")
	db := openSeeded(t, srcPath)
	insertCommandRow(t, db, "x12-c-1")
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	snapPath := filepath.Join(dir, "snap.db")
	if _, err := Snapshot(srcPath, snapPath); err != nil {
		t.Fatal(err)
	}
	dest := filepath.Join(t.TempDir(), "worktool.db")
	if err := RestoreCopy(snapPath, dest, ""); err != nil {
		t.Fatal(err)
	}
	if got := countRows(t, dest, "commands"); got != 1 {
		t.Fatalf("恢复副本应含 1 条命令，got %d", got)
	}
	// 恢复后的库可被 server 侧 Open 直接打开（嵌入式迁移 no-op + 形状门通过）。
	rdb := openSeeded(t, dest)
	if err := rdb.Close(); err != nil {
		t.Fatal(err)
	}
	if err := RestoreCopy(snapPath, dest, ""); err == nil {
		t.Fatal("恢复目标已存在应拒绝覆盖")
	}
}
