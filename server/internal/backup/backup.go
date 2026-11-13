// Package backup 提供 WorkTool 服务端 SQLite 库的在线成套快照与恢复校验
// （V2 合同 §十二.X12：备份恢复必须在隔离副本实测一致性——只换二进制、只复制
// 主 DB 文件、只看到备份文件都不算恢复验收）。
//
// 快照接口选型（主库+WAL/SHM 处理方案，经本包测试逐项核实）：
//   - modernc.org/sqlite 驱动不把 sqlite3_backup_*（C 备份 API）暴露为受支持的
//     Go 接口（lib 包内仅有翻译态底层符号 Xsqlite3_backup_*，需手工 TLS/指针
//     编排，不属于可依赖接口）。
//   - 采用 SQL 层在线备份 `VACUUM INTO '<path>'`：SQLite 官方文档（lang_vacuum）
//     明确该形式即备份 API 的 SQL 等价物（"equivalent to ... backup"）——在一条
//     语句的读事务内产出页一致快照，源库已提交的 WAL 帧全部折入快照，目标文件
//     自含（无 -wal/-shm 副件需求），源库保持只读不动（不迁移、不改 journal 模式）。
//   - 本包测试（backup_test.go）逐项锁定：WAL 折叠（未 checkpoint 的已提交写入
//     进快照）、快照自含（新目录单文件可开）、备份后写入不入快照（时点一致性）、
//     schema_migrations 成套保留、篡改可检（sha256+完整性检查）。
//
// 恢复（RestoreCopy）= 先校验快照与清单一致，再把快照文件放置到目标路径——
// 快照是自含独立库文件，放置后无需 WAL/SHM 即可被 server 直接打开（隔离演练
// 流程见 docs/ops/BACKUP-RESTORE.md）。
package backup

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"

	_ "modernc.org/sqlite" // driver: sqlite（纯 Go，免 CGO；与 store 同一实现）
)

// ToolVersion 写入 manifest.toolVersion，恢复侧据此识别清单格式。
const ToolVersion = "wt-backup/1"

// ErrSourceDrift 表示统计读取与快照之间源库发生了写入（快照仍一致，但清单
// 计数可能失真）——调用方应重试快照。
var ErrSourceDrift = errors.New("backup: 源库在快照期间发生变化，清单计数与快照不一致（请重试）")

// Manifest 为快照旁车清单（<snapshot>.manifest.json）：记录备份时点、源库
// WAL/SHM 形态、schema 版本集、表计数、快照哈希与完整性结论——X12 的
// 「记录备份时点、完整性」两要求由本结构承载。
type Manifest struct {
	ToolVersion      string         `json:"toolVersion"`
	BackupStartedAt  time.Time      `json:"backupStartedAt"`  // UTC RFC3339（毫秒）
	BackupFinishedAt time.Time      `json:"backupFinishedAt"` // UTC RFC3339（毫秒）
	Source           SourceInfo     `json:"source"`
	Snapshot         SnapshotInfo   `json:"snapshot"`
	Notes            map[string]any `json:"notes,omitempty"`
}

// SourceInfo 为快照时源库形态（含 WAL/SHM 副件在场性与尺寸——X12「数据库及
// WAL/SHM 处理方案」的实证记录）。
type SourceInfo struct {
	Path          string         `json:"path"`
	FileSizeBytes int64          `json:"fileSizeBytes"`
	WALSizeBytes  *int64         `json:"walSizeBytes,omitempty"` // nil = 无 -wal 副件
	SHMSizeBytes  *int64         `json:"shmSizeBytes,omitempty"` // nil = 无 -shm 副件
	JournalMode   string         `json:"journalMode"`
	PageSize      int64          `json:"pageSize"`
	PageCount     int64          `json:"pageCount"`
	SQLiteVersion string         `json:"sqliteVersion"`
	SchemaMigrations []int64     `json:"schemaMigrations"`
	TableCounts   map[string]int64 `json:"tableCounts"`
}

// SnapshotInfo 为快照文件自身的事后可核验事实。
type SnapshotInfo struct {
	Path             string         `json:"path"`
	SizeBytes        int64          `json:"sizeBytes"`
	SHA256           string         `json:"sha256"`
	QuickCheck       string         `json:"quickCheck"`
	IntegrityCheck   string         `json:"integrityCheck"`
	SchemaMigrations []int64        `json:"schemaMigrations"`
	TableCounts      map[string]int64 `json:"tableCounts"`
}

// VerifyReport 为一次校验的逐项结论（CLI/演练按 Problems 判定失败）。
type VerifyReport struct {
	SnapshotPath   string   `json:"snapshotPath"`
	ManifestPath   string   `json:"manifestPath"`
	SHA256OK       bool     `json:"sha256Ok"`
	SizeOK         bool     `json:"sizeOk"`
	IntegrityOK    bool     `json:"integrityOk"`
	SchemaSetOK    bool     `json:"schemaSetOk"`
	CountsOK       bool     `json:"countsOk"`
	SelfContained  bool     `json:"selfContained"` // 只读打开未产生 -wal/-shm 副件
	Problems       []string `json:"problems,omitempty"`
}

// OK 报告是否全部通过。
func (r *VerifyReport) OK() bool { return len(r.Problems) == 0 }

// dsn 为源库连接串：仅连接级 pragma（busy_timeout/foreign_keys），绝不设
// journal_mode——快照过程不得改动源库文件形态。
func dsn(path string) string {
	return path + "?_pragma=busy_timeout(5000)&_pragma=foreign_keys(1)"
}

// roDSN 为只读连接串（校验/探测用；文件 URI 形式避免路径歧义）。
func roDSN(path string) string {
	return "file:" + filepath.ToSlash(path) + "?mode=ro&_pragma=busy_timeout(5000)"
}

func openSingle(dsn string) (*sql.DB, error) {
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1) // modernc 单写者纪律（与 store.Open 同形）
	return db, nil
}

// statSidecar 返回副件尺寸；不存在返回 nil。
func statSidecar(path, suffix string) (*int64, error) {
	fi, err := os.Stat(path + suffix)
	if err != nil {
		if os.IsNotExist(err) {
			return nil, nil
		}
		return nil, err
	}
	n := fi.Size()
	return &n, nil
}

func fileSHA256(path string) (string, int64, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", 0, err
	}
	defer func() { _ = f.Close() }()
	h := sha256.New()
	n, err := io.Copy(h, f)
	if err != nil {
		return "", 0, err
	}
	return hex.EncodeToString(h.Sum(nil)), n, nil
}

func pragma1(db *sql.DB, query string) (string, error) {
	var v string
	if err := db.QueryRow(query).Scan(&v); err != nil {
		return "", err
	}
	return v, nil
}

func schemaVersions(db *sql.DB) ([]int64, error) {
	var has int
	if err := db.QueryRow(`SELECT count(*) FROM sqlite_master WHERE type='table' AND name='schema_migrations'`).Scan(&has); err != nil {
		return nil, err
	}
	if has == 0 {
		return nil, errors.New("backup: 源库缺 schema_migrations（非 WorkTool 库，拒绝快照以防错备文件）")
	}
	rows, err := db.Query(`SELECT version FROM schema_migrations ORDER BY version`)
	if err != nil {
		return nil, err
	}
	defer func() { _ = rows.Close() }()
	var out []int64
	for rows.Next() {
		var v int64
		if err := rows.Scan(&v); err != nil {
			return nil, err
		}
		out = append(out, v)
	}
	return out, rows.Err()
}

func tableNames(db *sql.DB) ([]string, error) {
	rows, err := db.Query(`SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name`)
	if err != nil {
		return nil, err
	}
	defer func() { _ = rows.Close() }()
	var out []string
	for rows.Next() {
		var n string
		if err := rows.Scan(&n); err != nil {
			return nil, err
		}
		out = append(out, n)
	}
	return out, rows.Err()
}

func tableCounts(db *sql.DB) (map[string]int64, error) {
	names, err := tableNames(db)
	if err != nil {
		return nil, err
	}
	out := make(map[string]int64, len(names))
	for _, n := range names {
		var c int64
		if err := db.QueryRow(`SELECT count(*) FROM "` + strings.ReplaceAll(n, `"`, `""`) + `"`).Scan(&c); err != nil {
			return nil, err
		}
		out[n] = c
	}
	return out, nil
}

// Snapshot 对 srcPath 库执行在线成套快照：VACUUM INTO outPath（已存在即拒绝，
// 绝不覆盖）+ 旁车清单 <outPath>.manifest.json。源库可正被 server 进程持有
// （WAL 并发读不阻断），也可冷备。返回清单。
//
// 时点语义：快照内容 = VACUUM INTO 语句读事务开启时刻的已提交状态；清单的
// 表计数取自同一时刻（源库统计与快照计数不一致即 ErrSourceDrift，重试即可）。
func Snapshot(srcPath, outPath string) (*Manifest, error) {
	ctx := context.Background()
	started := time.Now().UTC()
	if fi, err := os.Stat(outPath); err == nil {
		return nil, fmt.Errorf("backup: 快照目标已存在（拒绝覆盖）: %s (%d bytes)", outPath, fi.Size())
	} else if !os.IsNotExist(err) {
		return nil, err
	}
	if srcPath == "" || srcPath == ":memory:" || filepath.Base(srcPath) == ":memory:" {
		return nil, errors.New("backup: 仅支持文件库（:memory: 无源文件形态可记）")
	}
	srcFi, err := os.Stat(srcPath)
	if err != nil {
		return nil, fmt.Errorf("backup: 源库不可读: %w", err)
	}
	walSize, err := statSidecar(srcPath, "-wal")
	if err != nil {
		return nil, err
	}
	shmSize, err := statSidecar(srcPath, "-shm")
	if err != nil {
		return nil, err
	}

	src, err := openSingle(dsn(srcPath))
	if err != nil {
		return nil, err
	}
	defer func() { _ = src.Close() }()

	srcSchema, err := schemaVersions(src)
	if err != nil {
		return nil, err
	}
	srcCounts, err := tableCounts(src)
	if err != nil {
		return nil, err
	}
	journalMode, err := pragma1(src, `PRAGMA journal_mode`)
	if err != nil {
		return nil, err
	}
	var pageSize, pageCount int64
	if err := src.QueryRow(`PRAGMA page_size`).Scan(&pageSize); err != nil {
		return nil, err
	}
	if err := src.QueryRow(`PRAGMA page_count`).Scan(&pageCount); err != nil {
		return nil, err
	}
	sqliteVersion, err := pragma1(src, `SELECT sqlite_version()`)
	if err != nil {
		return nil, err
	}

	// 在线备份语句（单引号转义为 SQL 字符串字面量；路径原样传递）。
	stmt := `VACUUM INTO '` + strings.ReplaceAll(filepath.ToSlash(outPath), `'`, `''`) + `'`
	if _, err := src.ExecContext(ctx, stmt); err != nil {
		return nil, fmt.Errorf("backup: VACUUM INTO 失败: %w", err)
	}

	snapSHA, snapSize, err := fileSHA256(outPath)
	if err != nil {
		return nil, err
	}

	// 快照事后核验（只读打开：完整性 + schema 成套 + 计数一致 + 自含性）。
	snap, err := openSingle(roDSN(outPath))
	if err != nil {
		return nil, err
	}
	quick, err := pragma1(snap, `PRAGMA quick_check`)
	if err != nil {
		return nil, fmt.Errorf("backup: 快照 quick_check 失败: %w", err)
	}
	integ, err := pragma1(snap, `PRAGMA integrity_check`)
	if err != nil {
		return nil, fmt.Errorf("backup: 快照 integrity_check 失败: %w", err)
	}
	if quick != "ok" || integ != "ok" {
		return nil, fmt.Errorf("backup: 快照完整性异常 quick=%q integrity=%q", quick, integ)
	}
	snapSchema, err := schemaVersions(snap)
	if err != nil {
		return nil, fmt.Errorf("backup: 快照缺 schema_migrations: %w", err)
	}
	snapCounts, err := tableCounts(snap)
	if err != nil {
		return nil, err
	}
	if err := snap.Close(); err != nil {
		return nil, err
	}
	selfContained := true
	for _, suffix := range []string{"-wal", "-shm"} {
		if _, err := os.Stat(outPath + suffix); err == nil {
			selfContained = false
		}
	}
	if !selfContained {
		return nil, errors.New("backup: 快照产生了 -wal/-shm 副件（违反自含预期，疑似接口行为变化）")
	}
	if !equalInt64s(srcSchema, snapSchema) || !equalCounts(srcCounts, snapCounts) {
		return nil, ErrSourceDrift
	}

	finished := time.Now().UTC()
	m := &Manifest{
		ToolVersion:      ToolVersion,
		BackupStartedAt:  started,
		BackupFinishedAt: finished,
		Source: SourceInfo{
			Path: srcPath, FileSizeBytes: srcFi.Size(),
			WALSizeBytes: walSize, SHMSizeBytes: shmSize,
			JournalMode: journalMode, PageSize: pageSize, PageCount: pageCount,
			SQLiteVersion: sqliteVersion,
			SchemaMigrations: srcSchema, TableCounts: srcCounts,
		},
		Snapshot: SnapshotInfo{
			Path: outPath, SizeBytes: snapSize, SHA256: snapSHA,
			QuickCheck: quick, IntegrityCheck: integ,
			SchemaMigrations: snapSchema, TableCounts: snapCounts,
		},
		Notes: map[string]any{
			"method":       "VACUUM INTO（sqlite 备份 API 的 SQL 等价物；modernc 驱动未暴露 sqlite3_backup_* Go 接口）",
			"walHandling":  "源库已提交 WAL 帧折入快照；快照自含（无需 -wal/-shm）",
			"sourceMutated": false,
		},
	}
	if err := writeManifest(outPath+".manifest.json", m); err != nil {
		return nil, err
	}
	return m, nil
}

func equalInt64s(a, b []int64) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

func equalCounts(a, b map[string]int64) bool {
	if len(a) != len(b) {
		return false
	}
	for k, v := range a {
		if b[k] != v {
			return false
		}
	}
	return true
}

func writeManifest(path string, m *Manifest) error {
	raw, err := json.MarshalIndent(m, "", "  ")
	if err != nil {
		return err
	}
	if err := os.WriteFile(path, append(raw, '\n'), 0o644); err != nil {
		return fmt.Errorf("backup: 清单写入失败: %w", err)
	}
	return nil
}

// LoadManifest 读取清单文件。
func LoadManifest(path string) (*Manifest, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var m Manifest
	if err := json.Unmarshal(raw, &m); err != nil {
		return nil, fmt.Errorf("backup: 清单解析失败 %s: %w", path, err)
	}
	return &m, nil
}

// Verify 对照清单核验快照：sha256、尺寸、完整性、schema 版本集、表计数、
// 自含性（只读打开不产生副件）。任何不符都进 Problems（返回的 error 汇总）。
func Verify(snapPath, manifestPath string) (*VerifyReport, error) {
	if manifestPath == "" {
		manifestPath = snapPath + ".manifest.json"
	}
	m, err := LoadManifest(manifestPath)
	if err != nil {
		return nil, err
	}
	r := &VerifyReport{SnapshotPath: snapPath, ManifestPath: manifestPath}
	sha, size, err := fileSHA256(snapPath)
	if err != nil {
		return r, err
	}
	r.SHA256OK = sha == m.Snapshot.SHA256
	if !r.SHA256OK {
		r.Problems = append(r.Problems, fmt.Sprintf("sha256 不符: 清单 %s 实测 %s", m.Snapshot.SHA256, sha))
	}
	r.SizeOK = size == m.Snapshot.SizeBytes
	if !r.SizeOK {
		r.Problems = append(r.Problems, fmt.Sprintf("尺寸不符: 清单 %d 实测 %d", m.Snapshot.SizeBytes, size))
	}
	db, err := openSingle(roDSN(snapPath))
	if err != nil {
		return r, err
	}
	quick, err1 := pragma1(db, `PRAGMA quick_check`)
	integ, err2 := pragma1(db, `PRAGMA integrity_check`)
	if err1 == nil && err2 == nil {
		r.IntegrityOK = quick == "ok" && integ == "ok"
		if !r.IntegrityOK {
			r.Problems = append(r.Problems, fmt.Sprintf("完整性异常: quick=%q integrity=%q", quick, integ))
		}
	} else {
		r.Problems = append(r.Problems, fmt.Sprintf("完整性检查失败: %v / %v", err1, err2))
	}
	if versions, err := schemaVersions(db); err == nil {
		r.SchemaSetOK = equalInt64s(versions, m.Snapshot.SchemaMigrations)
		if !r.SchemaSetOK {
			r.Problems = append(r.Problems, fmt.Sprintf("schema_migrations 不符: 清单 %v 实测 %v", m.Snapshot.SchemaMigrations, versions))
		}
	} else {
		r.Problems = append(r.Problems, "快照缺 schema_migrations: "+err.Error())
	}
	if counts, err := tableCounts(db); err == nil {
		r.CountsOK = equalCounts(counts, m.Snapshot.TableCounts)
		if !r.CountsOK {
			r.Problems = append(r.Problems, fmt.Sprintf("表计数不符: 清单 %v 实测 %v", m.Snapshot.TableCounts, counts))
		}
	} else {
		r.Problems = append(r.Problems, "表计数读取失败: "+err.Error())
	}
	if err := db.Close(); err != nil {
		return r, err
	}
	r.SelfContained = true
	for _, suffix := range []string{"-wal", "-shm"} {
		if _, err := os.Stat(snapPath + suffix); err == nil {
			r.SelfContained = false
			r.Problems = append(r.Problems, "快照旁存在 "+suffix+" 副件（违反自含预期）")
		}
	}
	if !r.OK() {
		return r, fmt.Errorf("backup: 快照校验未通过（%d 项问题）: %v", len(r.Problems), r.Problems)
	}
	return r, nil
}

// RestoreCopy 恢复放置：先 Verify 快照与清单一致，再把快照字节复制到 destPath
// （已存在即拒绝，绝不覆盖/删除任何既有文件），最后回读 dest 哈希复核。
// 恢复后的启动/核对流程（隔离、禁外发、BuildRevision 一致性）见
// docs/ops/BACKUP-RESTORE.md 与 test/e2e/run_x12_backup_drill.py。
func RestoreCopy(snapPath, destPath, manifestPath string) error {
	if _, err := os.Stat(destPath); err == nil {
		return fmt.Errorf("backup: 恢复目标已存在（拒绝覆盖，请换全新目录）: %s", destPath)
	} else if !os.IsNotExist(err) {
		return err
	}
	if _, err := Verify(snapPath, manifestPath); err != nil {
		return err
	}
	src, err := os.Open(snapPath)
	if err != nil {
		return err
	}
	defer func() { _ = src.Close() }()
	if err := os.MkdirAll(filepath.Dir(destPath), 0o755); err != nil {
		return err
	}
	dst, err := os.OpenFile(destPath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o644)
	if err != nil {
		return err
	}
	n, err := io.Copy(dst, src)
	if cerr := dst.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return fmt.Errorf("backup: 恢复复制失败: %w", err)
	}
	if m, err := LoadManifest(defaultManifestPath(manifestPath, snapPath)); err == nil && n != m.Snapshot.SizeBytes {
		return fmt.Errorf("backup: 恢复复制字节数不符: 清单 %d 实写 %d", m.Snapshot.SizeBytes, n)
	}
	sha, _, err := fileSHA256(destPath)
	if err != nil {
		return err
	}
	if m, err := LoadManifest(defaultManifestPath(manifestPath, snapPath)); err == nil && sha != m.Snapshot.SHA256 {
		return fmt.Errorf("backup: 恢复副本哈希与清单不符: 清单 %s 实测 %s", m.Snapshot.SHA256, sha)
	}
	return nil
}

func defaultManifestPath(manifestPath, snapPath string) string {
	if manifestPath != "" {
		return manifestPath
	}
	return snapPath + ".manifest.json"
}
