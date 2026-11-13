// V2-MIG 故障注入套件（SERVER-REMAINING-READONLY-FINDINGS.txt 第 3 项 /
// V2 合同 §四.W2）：隔离的 v7 旧布局 fixture（含 commands/api_tokens/cron_jobs
// 三类业务行）× v8–v11 每一步（ALTER/CREATE/backfill/版本登记）注入失败，断言：
// (a) 半迁移状态可检测——版本号与 schema 不一致（源已改而版本未推进）不得出现；
// (b) 重启后收敛正确（补齐、登记、形状全量校验通过）；
// (c) 无静默数据丢失（业务行前后逐字节比对）；
// (d) malformed 同名对象（同列名异类型/默认/约束）拒绝而非误判已迁移；
// (e) v10 保留名 scope 回填为 put-if-absent（不覆盖已有显式值）；
// (f) 未来版本门禁（本 binary >11 拒；旧 binary >7 拒经 8987523 快照实测）。
//
// 说明：base schema（sqlite.go schema 常量）在迁移前以 CREATE ... IF NOT EXISTS
// 幂等建 `batches` 表——这是 Open 的既有前置行为，不属于 v8 迁移事务；因此 v8
// 回滚断言豁免 `batches` 表的存在（其形状仍须良形，由校验器保证），只断言
// commands 加列与索引零残留。
package sqlite

import (
	"context"
	"database/sql"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// migV7Revert 把完整 v11 库回退到 v7 旧布局（撤 v8–v11 登记 + 撤全部属主对象）。
func migV7Revert() []string {
	return []string{
		`DELETE FROM schema_migrations WHERE version IN (8,9,10,11)`,
		`DROP INDEX IF EXISTS idx_commands_batch`,
		`DROP TABLE IF EXISTS batches`,
		`ALTER TABLE commands DROP COLUMN batch_id`,
		`ALTER TABLE commands DROP COLUMN child_key`,
		`ALTER TABLE commands DROP COLUMN revision`,
		`ALTER TABLE commands DROP COLUMN sort_key`,
		`ALTER TABLE cron_jobs DROP COLUMN timezone`,
		`ALTER TABLE api_tokens DROP COLUMN scope`,
		`ALTER TABLE api_tokens DROP COLUMN expires_ms`,
		`ALTER TABLE api_tokens DROP COLUMN rotated_from`,
		`DROP TABLE IF EXISTS config_state`,
	}
}

// migV10Revert 仅回退 v10/v11（保留 v8/v9 形状与登记）。
func migV10Revert() []string {
	return []string{
		`DELETE FROM schema_migrations WHERE version IN (10,11)`,
		`ALTER TABLE api_tokens DROP COLUMN scope`,
		`ALTER TABLE api_tokens DROP COLUMN expires_ms`,
		`ALTER TABLE api_tokens DROP COLUMN rotated_from`,
		`DROP TABLE IF EXISTS config_state`,
	}
}

// buildMigFixture 构造含业务数据的旧布局库并返回基线快照。revert=nil 用 v7 全
// 回退；malformed 为回退后追加的构形语句（同名异形对象）。
func buildMigFixture(t *testing.T, name string, malformed, revert []string) (path, baseCmds, baseTokens, baseJobs string) {
	t.Helper()
	path = filepath.Join(t.TempDir(), name)
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	now := time.Now().UTC()
	for _, c := range []Command{
		{CommandID: "mig-cmd-1", Target: "mig-dev-1", CommandType: 303, Payload: `{"type":303}`, State: "queued", CreatedAt: now},
		{CommandID: "mig-cmd-2", Target: "mig-dev-1", CommandType: 505, Payload: `{"type":505}`, State: "succeeded", CreatedAt: now},
		{CommandID: "mig-cmd-3", Target: "v1:mig-robot-9", CommandType: 514, Payload: `{"type":514}`, State: "queued", CreatedAt: now},
	} {
		if err := db.InsertCommand(ctx, nil, c); err != nil {
			t.Fatal(err)
		}
	}
	for _, stmt := range []string{
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms) VALUES ('mig-h-admin','admin','default','active',111)`,
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms) VALUES ('mig-h-approver','approver','default','active',112)`,
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms) VALUES ('mig-h-bot','mig-bot-1','default','active',113)`,
		`INSERT INTO cron_jobs(job_id,name,target,command_type,payload,cron_expr,next_fire_ms,created_ms) VALUES ('mig-job-1','j1','v1:mig-robot-9',303,'{"type":303}','5 4 * * *',999,114)`,
		`INSERT INTO cron_jobs(job_id,name,target,command_type,payload,cron_expr,next_fire_ms,created_ms) VALUES ('mig-job-2','j2','mig-dev-1',505,'{"type":505}','7 4 * * *',998,115)`,
	} {
		if _, err := db.Exec(ctx, stmt); err != nil {
			t.Fatalf("fixture 播种失败 %q: %v", stmt, err)
		}
	}
	if revert == nil {
		revert = migV7Revert()
	}
	for _, stmt := range append(append([]string{}, revert...), malformed...) {
		if _, err := db.Exec(ctx, stmt); err != nil {
			t.Fatalf("fixture 回退/构形失败 %q: %v", stmt, err)
		}
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	baseCmds, baseTokens, baseJobs = migDataSnapshot(t, path)
	return path, baseCmds, baseTokens, baseJobs
}

// migDataSnapshot 以只读连接对三类业务表做确定性逐字节快照（列集取 v7 旧列集，
// 跨迁移前后可比）。
func migDataSnapshot(t *testing.T, path string) (cmds, tokens, jobs string) {
	t.Helper()
	raw, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = raw.Close() }()
	q := func(query string) string {
		rows, err := raw.Query(query)
		if err != nil {
			t.Fatalf("快照查询失败 %q: %v", query, err)
		}
		defer rows.Close()
		cols, err := rows.Columns()
		if err != nil {
			t.Fatal(err)
		}
		var b strings.Builder
		for rows.Next() {
			vals := make([]any, len(cols))
			ptrs := make([]any, len(cols))
			for i := range vals {
				ptrs[i] = &vals[i]
			}
			if err := rows.Scan(ptrs...); err != nil {
				t.Fatal(err)
			}
			for i, v := range vals {
				if i > 0 {
					b.WriteByte(0x1f)
				}
				switch x := v.(type) {
				case nil:
					b.WriteString("<NULL>")
				case []byte:
					b.WriteString(string(x))
				default:
					fmt.Fprintf(&b, "%v", x)
				}
			}
			b.WriteByte(0x1e)
		}
		if err := rows.Err(); err != nil {
			t.Fatal(err)
		}
		return b.String()
	}
	cmds = q(`SELECT command_id,target,command_type,payload,state,created_at FROM commands ORDER BY command_id`)
	tokens = q(`SELECT token_hash,robot_id,tenant,status,created_ms FROM api_tokens ORDER BY token_hash`)
	jobs = q(`SELECT job_id,name,target,command_type,payload,cron_expr,next_fire_ms,created_ms FROM cron_jobs ORDER BY job_id`)
	return cmds, tokens, jobs
}

func migRawConn(t *testing.T, path string) *sql.DB {
	t.Helper()
	raw, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = raw.Close() })
	return raw
}

func migMaxVersion(t *testing.T, q migQueryRower) int {
	t.Helper()
	var v int
	if err := q.QueryRow(`SELECT COALESCE(MAX(version),0) FROM schema_migrations`).Scan(&v); err != nil {
		t.Fatal(err)
	}
	return v
}

func migHasColumn(t *testing.T, q migQueryRower, table, col string) bool {
	t.Helper()
	var n int
	if err := q.QueryRow(`SELECT COUNT(*) FROM pragma_table_info(?) WHERE name=?`, table, col).Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n > 0
}

func migHasObject(t *testing.T, q migQueryRower, typ, name string) bool {
	t.Helper()
	var n int
	if err := q.QueryRow(`SELECT count(*) FROM sqlite_master WHERE type=? AND name=?`, typ, name).Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n > 0
}

// migFaultPoints 为 v8–v11 全部可注入故障点（version = 故障步所属迁移）。
var migFaultPoints = []struct {
	step    string
	version int
}{
	{"v8.create.batches", 8},
	{"v8.alter.batch_id", 8},
	{"v8.alter.child_key", 8},
	{"v8.alter.revision", 8},
	{"v8.alter.sort_key", 8},
	{"v8.index", 8},
	{"v8.register", 8},
	{"v9.alter.timezone", 9},
	{"v9.register", 9},
	{"v10.alter.scope", 10},
	{"v10.alter.expires_ms", 10},
	{"v10.alter.rotated_from", 10},
	{"v10.backfill.admin", 10},
	{"v10.backfill.approver", 10},
	{"v10.register", 10},
	{"v11.create.config_state", 11},
	{"v11.backfill", 11},
	{"v11.register", 11},
}

// TestMigrationFaultInjectionAtomicAndConvergent 故障矩阵主测：每个故障点
// (1) Open 失败且错误命中注入点；(2) 无半迁移残留——版本停在 vN-1，已登记
// 版本形状完整，被回滚迁移的属主对象零残留；(3) 业务数据零漂移；(4) 重启
// （清除故障）收敛到 v11 且形状/数据完好；(5) 幂等二次重启。
func TestMigrationFaultInjectionAtomicAndConvergent(t *testing.T) {
	for _, tc := range migFaultPoints {
		t.Run(tc.step, func(t *testing.T) {
			path, baseCmds, baseTokens, baseJobs := buildMigFixture(t, tc.step+".db", nil, nil)
			migrationFaultInjector = func(step string) error {
				if step == tc.step {
					return fmt.Errorf("boom:%s", step)
				}
				return nil
			}
			t.Cleanup(func() { migrationFaultInjector = nil })

			// (1) 注入点命中。
			if _, err := Open(path); err == nil {
				t.Fatalf("故障 %s 注入后 Open 不得成功", tc.step)
			} else if !strings.Contains(err.Error(), "注入故障 "+tc.step) {
				t.Fatalf("故障未命中预期步骤 %s: %v", tc.step, err)
			}

			// (2) 无半迁移残留（版本与 schema 一致）。
			raw := migRawConn(t, path)
			if maxv := migMaxVersion(t, raw); maxv != tc.version-1 {
				t.Fatalf("半迁移残留：故障于 v%d 后库版本应为 v%d，got v%d", tc.version, tc.version-1, maxv)
			}
			for v := 8; v <= tc.version-1; v++ {
				if err := verifyMigrationShapesVersion(raw, v); err != nil {
					t.Fatalf("已登记 v%d 形状不完整: %v", v, err)
				}
			}
			switch tc.version {
			case 8:
				for _, col := range []string{"batch_id", "child_key", "revision", "sort_key"} {
					if migHasColumn(t, raw, "commands", col) {
						t.Fatalf("commands.%s 于 v8 回滚后残留（源已改而版本未推进）", col)
					}
				}
				if migHasObject(t, raw, "index", "idx_commands_batch") {
					t.Fatal("idx_commands_batch 于 v8 回滚后残留")
				}
			case 9:
				if migHasColumn(t, raw, "cron_jobs", "timezone") {
					t.Fatal("cron_jobs.timezone 于 v9 回滚后残留")
				}
			case 10:
				for _, col := range []string{"scope", "expires_ms", "rotated_from"} {
					if migHasColumn(t, raw, "api_tokens", col) {
						t.Fatalf("api_tokens.%s 于 v10 回滚后残留", col)
					}
				}
			case 11:
				if migHasObject(t, raw, "table", "config_state") {
					t.Fatal("config_state 于 v11 回滚后残留")
				}
			}

			// (3) 无静默数据丢失。
			cmds, tokens, jobs := migDataSnapshot(t, path)
			if cmds != baseCmds || tokens != baseTokens || jobs != baseJobs {
				t.Fatalf("故障路径业务数据漂移：\ncmds=%q\ntokens=%q\njobs=%q", cmds, tokens, jobs)
			}

			// (4) 重启收敛。
			migrationFaultInjector = nil
			db, err := Open(path)
			if err != nil {
				t.Fatalf("重启收敛失败: %v", err)
			}
			if maxv := migMaxVersion(t, db.sql); maxv != 11 {
				t.Fatalf("收敛后版本应为 11，got %d", maxv)
			}
			if err := verifyMigrationShapesV8Through11(db.sql); err != nil {
				t.Fatalf("收敛后形状校验失败: %v", err)
			}
			cmds2, tokens2, jobs2 := migDataSnapshot(t, path)
			if cmds2 != baseCmds || tokens2 != baseTokens || jobs2 != baseJobs {
				t.Fatalf("收敛后业务数据漂移：\ncmds=%q\ntokens=%q\njobs=%q", cmds2, tokens2, jobs2)
			}
			// 回填语义：保留名填充、业务行 robot。
			rows, err := db.QueryDump(context.Background(), `SELECT robot_id, scope FROM api_tokens ORDER BY token_hash`)
			if err != nil {
				t.Fatal(err)
			}
			got := map[string]string{}
			for _, r := range rows {
				got[r[0]] = r[1]
			}
			if got["admin"] != TokenScopeAdmin || got["approver"] != TokenScopeApprover || got["mig-bot-1"] != TokenScopeRobot {
				t.Fatalf("收敛后 scope 回填异常: %v", got)
			}
			if err := db.Close(); err != nil {
				t.Fatal(err)
			}

			// (5) 幂等二次重启。
			db2, err := Open(path)
			if err != nil {
				t.Fatalf("幂等二次重启失败: %v", err)
			}
			defer func() { _ = db2.Close() }()
			if maxv := migMaxVersion(t, db2.sql); maxv != 11 {
				t.Fatalf("二次重启版本漂移: %d", maxv)
			}
			cmds3, tokens3, jobs3 := migDataSnapshot(t, path)
			if cmds3 != baseCmds || tokens3 != baseTokens || jobs3 != baseJobs {
				t.Fatal("二次重启后业务数据漂移")
			}
		})
	}
}

// TestMigrationMalformedSameNameObjectsRejected malformed 同名对象拒绝矩阵：
// 同列名/表名但异类型、异默认、缺 NOT NULL、缺列、异主键——Open 必须报错回滚
// （版本不得越过该迁移），且校验器可检测（形状校验对 malform 返回错误）。
func TestMigrationMalformedSameNameObjectsRejected(t *testing.T) {
	for _, tc := range []struct {
		name      string
		malformed []string
		version   int // 必须被拒绝的迁移版本
		revert    []string
	}{
		{"commands.batch_id 异类型", []string{`ALTER TABLE commands ADD COLUMN batch_id BLOB`}, 8, nil},
		{"commands.batch_id 缺 NOT NULL", []string{`ALTER TABLE commands ADD COLUMN batch_id TEXT DEFAULT ''`}, 8, nil},
		{"commands.revision 异默认", []string{`ALTER TABLE commands ADD COLUMN revision INTEGER NOT NULL DEFAULT 7`}, 8, nil},
		{"batches 表缺列", []string{`CREATE TABLE batches (batch_id TEXT PRIMARY KEY, tenant TEXT NOT NULL DEFAULT '')`}, 8, nil},
		{"cron_jobs.timezone 异默认时区", []string{`ALTER TABLE cron_jobs ADD COLUMN timezone TEXT NOT NULL DEFAULT 'America/New_York'`}, 9, nil},
		{"cron_jobs.timezone 异类型", []string{`ALTER TABLE cron_jobs ADD COLUMN timezone BLOB NOT NULL DEFAULT 'UTC'`}, 9, nil},
		{"api_tokens.scope 异默认 admin（提权面）", []string{`ALTER TABLE api_tokens ADD COLUMN scope TEXT NOT NULL DEFAULT 'admin'`}, 10, nil},
		{"api_tokens.expires_ms 异类型", []string{`ALTER TABLE api_tokens ADD COLUMN expires_ms TEXT`}, 10, nil},
		{"api_tokens.rotated_from 可空", []string{`ALTER TABLE api_tokens ADD COLUMN rotated_from TEXT`}, 10, nil},
		{"config_state 缺列异形", []string{`CREATE TABLE config_state (domain TEXT PRIMARY KEY, desired_version INTEGER NOT NULL DEFAULT 0)`}, 11, migV10Revert()},
	} {
		t.Run(tc.name, func(t *testing.T) {
			path, baseCmds, baseTokens, baseJobs := buildMigFixture(t, "malformed.db", tc.malformed, tc.revert)
			if _, err := Open(path); err == nil {
				t.Fatal("malformed 同名对象被静默接受为已迁移")
			}
			raw := migRawConn(t, path)
			if maxv := migMaxVersion(t, raw); maxv >= tc.version {
				t.Fatalf("malformed 迁移被登记：版本 %d 越过 v%d", maxv, tc.version)
			}
			if err := verifyMigrationShapesVersion(raw, tc.version); err == nil {
				t.Fatalf("malformed 形状未被校验器识别（v%d）", tc.version)
			}
			for v := 8; v <= migMaxVersion(t, raw); v++ {
				if err := verifyMigrationShapesVersion(raw, v); err != nil {
					t.Fatalf("已登记 v%d 形状不完整: %v", v, err)
				}
			}
			cmds, tokens, jobs := migDataSnapshot(t, path)
			if cmds != baseCmds || tokens != baseTokens || jobs != baseJobs {
				t.Fatal("malformed 拒绝路径业务数据漂移")
			}
		})
	}
}

// TestMigrationFinalShapeGateRejectsCorruptRegisteredState 已登记 v11 的库被
// 库外直插破坏形状（DROP 属主列）：每次 Open 的终检必须拒绝，且拒绝路径零写
// 入（版本不漂移）。
func TestMigrationFinalShapeGateRejectsCorruptRegisteredState(t *testing.T) {
	path := filepath.Join(t.TempDir(), "gate.db")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(context.Background(), `ALTER TABLE config_state DROP COLUMN runtime_status`); err != nil {
		t.Fatal(err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := Open(path); err == nil {
		t.Fatal("已登记 v11 的坏形状对象被静默接受")
	}
	raw := migRawConn(t, path)
	if maxv := migMaxVersion(t, raw); maxv != 11 {
		t.Fatalf("拒绝路径写入：版本漂移为 %d", maxv)
	}
	if err := verifyMigrationShapesVersion(raw, 11); err == nil {
		t.Fatal("坏形状未被校验器识别")
	}
}

// TestMigrationV10BackfillPutIfAbsent v10 回填 put-if-absent 语义：v9 版本号 +
// 已有（良形）v10 列的半迁移窗口库里，窗口期显式签发的 scope 不得被回填覆盖；
// 仍为默认值（'robot'/空）的保留名行照常回填。
func TestMigrationV10BackfillPutIfAbsent(t *testing.T) {
	path := filepath.Join(t.TempDir(), "pia.db")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	for _, stmt := range []string{
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms,scope) VALUES ('pia-admin-ro','admin','default','active',1,'readonly')`,
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms,scope) VALUES ('pia-admin-def','admin','default','active',2,'robot')`,
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms,scope) VALUES ('pia-approver-exp','approver','default','active',3,'approver')`,
		`INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms,scope) VALUES ('pia-bot','pia-bot-1','default','active',4,'robot')`,
	} {
		if _, err := db.Exec(ctx, stmt); err != nil {
			t.Fatalf("播种失败 %q: %v", stmt, err)
		}
	}
	// 回退到 v9 版本号但保留 v10 列（历史半迁移窗口：列已建、登记未落）。
	for _, stmt := range []string{
		`DELETE FROM schema_migrations WHERE version IN (10,11)`,
		`DROP TABLE IF EXISTS config_state`,
	} {
		if _, err := db.Exec(ctx, stmt); err != nil {
			t.Fatalf("回退失败 %q: %v", stmt, err)
		}
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	db2, err := Open(path)
	if err != nil {
		t.Fatalf("半迁移窗口库重启失败: %v", err)
	}
	defer func() { _ = db2.Close() }()
	rows, err := db2.QueryDump(ctx, `SELECT token_hash, scope FROM api_tokens ORDER BY token_hash`)
	if err != nil {
		t.Fatal(err)
	}
	got := map[string]string{}
	for _, r := range rows {
		got[r[0]] = r[1]
	}
	if got["pia-admin-ro"] != TokenScopeReadonly {
		t.Fatalf("窗口期显式 readonly 被回填覆盖: %v", got)
	}
	if got["pia-admin-def"] != TokenScopeAdmin {
		t.Fatalf("默认值保留名行未回填 admin: %v", got)
	}
	if got["pia-approver-exp"] != TokenScopeApprover {
		t.Fatalf("显式 approver 被改写: %v", got)
	}
	if got["pia-bot"] != TokenScopeRobot {
		t.Fatalf("业务行 scope 漂移: %v", got)
	}
}

// TestMigrationFenceRejectsFutureV12 本 binary 未来版本门禁（>11 拒）实测：
// v12 登记库打开必须报错且拒绝路径零写入。
func TestMigrationFenceRejectsFutureV12(t *testing.T) {
	path := filepath.Join(t.TempDir(), "future12.db")
	db, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(context.Background(), `INSERT INTO schema_migrations(version, applied_at) VALUES (12, 4242)`); err != nil {
		t.Fatal(err)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := Open(path); err == nil || !strings.Contains(err.Error(), "unsupported future schema version 12") {
		t.Fatalf("v12 门禁未生效: %v", err)
	}
	raw := migRawConn(t, path)
	var versions, applied int
	if err := raw.QueryRow(`SELECT COUNT(*), COALESCE(SUM(CASE WHEN version=12 AND applied_at=4242 THEN 1 ELSE 0 END),0) FROM schema_migrations`).Scan(&versions, &applied); err != nil {
		t.Fatal(err)
	}
	if versions != 12 || applied != 1 {
		t.Fatalf("拒绝路径写入或登记漂移: count=%d v12=%d", versions, applied)
	}
}

// TestGenerateOldBinaryGateFixtures 旧 binary 门禁实测的 fixture 生成器（仅当
// WT_MIG_GATE_FIXTURES 指向输出目录时生效；常规套件内跳过）。对 vN 生成
// MAX(version)=N 的库文件 vN.db，供 8987523 快照（最大支持 v7 的旧 binary）
// 的门禁测试消费。
func TestGenerateOldBinaryGateFixtures(t *testing.T) {
	dir := os.Getenv("WT_MIG_GATE_FIXTURES")
	if dir == "" {
		t.Skip("set WT_MIG_GATE_FIXTURES to generate old-binary gate fixtures")
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	for _, n := range []int{8, 9, 10, 11} {
		p := filepath.Join(dir, fmt.Sprintf("v%d.db", n))
		db, err := Open(p)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := db.Exec(context.Background(), `DELETE FROM schema_migrations WHERE version > ?`, n); err != nil {
			t.Fatal(err)
		}
		if err := db.Close(); err != nil {
			t.Fatal(err)
		}
	}
}
