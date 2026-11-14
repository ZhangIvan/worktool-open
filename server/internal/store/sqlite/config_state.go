// T3.10 配置三版本状态（docs/17-ITERATION-DESIGN.md §4，迁移 v11）：
// desired（管理台期望）/ persisted（确认方已确认落盘）/ runtime（运行中生效）
// 三态影子表。admin_settings.value 仍为现行单一事实源（不复制值本身），本表
// 只记版本与三态推进证据，丢/坏可由重放重建（防第二事实源）。
// 本地域域集：guard | encryption | event_callbacks（设备域 device.<id>.* =
// M3 卡，本迁移不预建）。
package sqlite

import (
	"context"
	"database/sql"
	"fmt"
	"time"
)

// 本地域清单（管理面设置三域；breaker 为进程内参数不在三态域集）。
var configLocalDomains = []string{"guard", "encryption", "event_callbacks"}

// ConfigState 为配置域三态影子行。
type ConfigState struct {
	Domain           string
	DesiredVersion   int64
	PersistedVersion int64
	PersistedMs      sql.NullInt64
	RuntimeVersion   int64
	RuntimeStatus    string // applied | pending | degraded | failed | unreportable
	LastAppliedMs    sql.NullInt64
	RestartRestored  bool
	UpdatedMs        int64
}

const configStateSchema = `
CREATE TABLE IF NOT EXISTS config_state (
  domain            TEXT PRIMARY KEY,   -- guard | encryption | event_callbacks | device.<deviceId>.<field-group>
  desired_version   INTEGER NOT NULL DEFAULT 0,
  persisted_version INTEGER NOT NULL DEFAULT 0,
  persisted_ms      INTEGER,
  runtime_version   INTEGER NOT NULL DEFAULT 0,
  runtime_status    TEXT NOT NULL DEFAULT 'unreportable',
  last_applied_ms   INTEGER,
  restart_restored  INTEGER NOT NULL DEFAULT 0,
  updated_ms        INTEGER NOT NULL
);`

// migrateConfigState v11（T3.10）：config_state 表 + 本地域回填（幂等 INSERT
// OR IGNORE：admin_settings 有值域 → 三版 1/1/1 applied；无值域 → 0/0/0
// applied=默认态运行；admin_settings 表不存在（sqlite.Open 早于 admin 建表）
// → 跳过，由 admin ensureSchema 兜底回填——D-DEL-5），建表/回填/登记单事务
// 原子执行。登记序严格相邻。
func (db *DB) migrateConfigState() error {
	return db.migrateVersioned(11, func(tx *sql.Tx) error {
		if err := migrationFault("v11.create.config_state"); err != nil {
			return err
		}
		if _, err := tx.Exec(configStateSchema); err != nil {
			return fmt.Errorf("sqlite: 迁移 v11（config_state 表）失败: %w", err)
		}
		if err := migrationFault("v11.backfill"); err != nil {
			return err
		}
		if err := db.EnsureLocalConfigStateTx(context.Background(), tx); err != nil {
			return fmt.Errorf("sqlite: 迁移 v11（本地域回填）失败: %w", err)
		}
		return nil
	})
}

// adminSettingsExists 探测 admin_settings 表（admin 包自治表，晚于 sqlite
// 迁移创建——fresh DB 首开时不存在是常态非错误）。
func (db *DB) adminSettingsExists(q func(string, ...any) *sql.Row) bool {
	var n int
	if err := q(`SELECT count(*) FROM sqlite_master WHERE type='table' AND name='admin_settings'`).Scan(&n); err != nil {
		return false
	}
	return n == 1
}

// EnsureLocalConfigStateTx 幂等回填本地域行（迁移 v11 与 admin ensureSchema
// 共用）：每域按 admin_settings 现值推导初版（有值=1/1/1 applied+时间戳，
// 无值=0/0/0 applied 默认态）；已存在的行不动（INSERT OR IGNORE）。
func (db *DB) EnsureLocalConfigStateTx(ctx context.Context, tx *sql.Tx) error {
	q := db.query(ctx, tx)
	exec := db.exec(ctx, tx)
	keys := map[string]string{
		"guard": "guard_config", "encryption": "comm_encryption_enabled", "event_callbacks": "event_callback_config",
	}
	for _, domain := range configLocalDomains {
		version := int64(0)
		var updated sql.NullInt64
		if db.adminSettingsExists(q) {
			var v sql.NullString
			if err := q(`SELECT value, updated_ms FROM admin_settings WHERE key=?`, keys[domain]).Scan(&v, &updated); err != nil && err != sql.ErrNoRows {
				return err
			}
			if v.Valid && v.String != "" {
				version = 1
			}
		}
		var persisted, applied any // NULL when no value
		if version > 0 {
			persisted, applied = updated.Int64, updated.Int64
		}
		if _, err := exec(`INSERT OR IGNORE INTO config_state(domain,desired_version,persisted_version,persisted_ms,runtime_version,runtime_status,last_applied_ms,restart_restored,updated_ms)
VALUES(?,?,?,?,?,'applied',?,0,?)`,
			domain, version, version, persisted, version, applied, time.Now().UnixMilli()); err != nil {
			return err
		}
	}
	return nil
}

// GetConfigState 取单域三态行。
func (db *DB) GetConfigState(ctx context.Context, domain string) (ConfigState, bool, error) {
	return db.getConfigState(ctx, nil, domain)
}

func (db *DB) getConfigState(ctx context.Context, tx *sql.Tx, domain string) (ConfigState, bool, error) {
	var c ConfigState
	var persisted, applied sql.NullInt64
	var restart int64
	err := db.query(ctx, tx)(`SELECT domain,desired_version,persisted_version,persisted_ms,runtime_version,runtime_status,last_applied_ms,restart_restored,updated_ms FROM config_state WHERE domain=?`, domain).
		Scan(&c.Domain, &c.DesiredVersion, &c.PersistedVersion, &persisted, &c.RuntimeVersion, &c.RuntimeStatus, &applied, &restart, &c.UpdatedMs)
	if err != nil {
		if err == sql.ErrNoRows {
			return ConfigState{}, false, nil
		}
		return ConfigState{}, false, err
	}
	c.PersistedMs, c.LastAppliedMs, c.RestartRestored = persisted, applied, restart == 1
	return c, true, nil
}

// LocalConfigStates 返回本地域全部三态行（设置页版本块投影）。
func (db *DB) LocalConfigStates(ctx context.Context) (map[string]ConfigState, error) {
	out := map[string]ConfigState{}
	for _, domain := range configLocalDomains {
		c, ok, err := db.GetConfigState(ctx, domain)
		if err != nil {
			return nil, err
		}
		if ok {
			out[domain] = c
		}
	}
	return out, nil
}

// AdvanceConfigDesiredTx 管理台保存推进三态（本地域：写 KV 成功即
// persisted/runtime 同版本推进——desired+1 单调自增；值形状不变）。
func (db *DB) AdvanceConfigDesiredTx(ctx context.Context, tx *sql.Tx, domain string, at time.Time) error {
	_, err := db.exec(ctx, tx)(`
INSERT INTO config_state(domain,desired_version,persisted_version,persisted_ms,runtime_version,runtime_status,last_applied_ms,restart_restored,updated_ms)
VALUES(?,1,1,?,1,'applied',?,0,?)
ON CONFLICT(domain) DO UPDATE SET
  desired_version=desired_version+1,
  persisted_version=desired_version+1,
  persisted_ms=excluded.persisted_ms,
  runtime_version=desired_version+1,
  runtime_status='applied',
  last_applied_ms=excluded.last_applied_ms,
  restart_restored=0,
  updated_ms=excluded.updated_ms`,
		domain, at.UnixMilli(), at.UnixMilli(), at.UnixMilli())
	return err
}

// MarkConfigRestartRestored 启动重放成功标记（persisted 重放成功=1；无持久
// 值域保持 0——无恢复即无恢复证据）。runtime 对齐 persisted（applied）。
func (db *DB) MarkConfigRestartRestored(ctx context.Context, domain string, at time.Time) error {
	_, err := db.sql.ExecContext(ctx, `
UPDATE config_state SET runtime_version=persisted_version, runtime_status='applied',
  restart_restored=1, last_applied_ms=COALESCE(last_applied_ms,persisted_ms), updated_ms=?
WHERE domain=? AND persisted_version>0`, at.UnixMilli(), domain)
	return err
}

// ReconcileConfigTx 收敛推进（本地域 reconcile 成功路径）：persisted/runtime
// 对齐 desired（版本不回退——只升不降）。
func (db *DB) ReconcileConfigTx(ctx context.Context, tx *sql.Tx, domain string, at time.Time) error {
	_, err := db.exec(ctx, tx)(`
UPDATE config_state SET persisted_version=desired_version, persisted_ms=COALESCE(persisted_ms,?),
  runtime_version=desired_version, runtime_status='applied', last_applied_ms=?, updated_ms=?
WHERE domain=?`, at.UnixMilli(), at.UnixMilli(), at.UnixMilli(), domain)
	return err
}

// ---- M3-4 设备域试点（WAVE5-T2a，docs/17 §4.4）：desired 由管理台保存推进，
// persisted/runtime 由设备双回报推进（configAck→persisted、301 configVersions→
// runtime）；伪版本（> desired）拒收不推进（fail-closed）。----

// BumpDeviceConfigDesiredTx 设备域保存推进 desired（+1 单调；persisted/runtime
// 不动——等待设备确认）。首保存 INSERT 1/0/0（unreportable——设备尚无回报证据）。
// W6-T2a F2 修正注记：ON CONFLICT 不重置 runtime_status——读侧按版本现场推导
// （persisted/runtime 版本落后 desired 即呈现待应用），列值仅作首 INSERT 初值，
// 消除"已 applied 域新保存后列残留 applied"的注释/SQL 矛盾口径。
func (db *DB) BumpDeviceConfigDesiredTx(ctx context.Context, tx *sql.Tx, domain string, at time.Time) error {
	_, err := db.exec(ctx, tx)(`
INSERT INTO config_state(domain,desired_version,persisted_version,runtime_version,runtime_status,updated_ms)
VALUES(?,1,0,0,'unreportable',?)
ON CONFLICT(domain) DO UPDATE SET
  desired_version=desired_version+1, updated_ms=excluded.updated_ms`,
		domain, at.UnixMilli())
	return err
}

// DeviceConfigAdvance 设备域回报推进结果（configAck 与 301 configVersions 共用）。
type DeviceConfigAdvance struct {
	// Advanced=true 表示本次回报把版本推进到了 Version（单调：旧版 < v ≤ desired）。
	Advanced bool
	// Pseudo=true 表示伪版本（v > desired 或行缺失/未开通）——fail-closed 拒收，
	// 不推进任何列（调用方审计留痕）。
	Pseudo bool
}

// AdvanceDeviceConfigVersion 设备域版本推进（列=persisted 或 runtime）：
//   - v > desired 或域无行 → Pseudo（拒收；行缺失即无 desired 合同，任何回报
//     都不可信——不自动建行，fail-closed）；
//   - v ≤ 当前已推进值 → 幂等陈旧回报（不回退不重记，Advanced=false）；
//   - 旧值 < v ≤ desired → 推进 + persisted_ms/last_applied_ms/updated_ms 刷新；
//     runtime_status 按推进后三态推导（runtime==desired 且 persisted==desired →
//     applied，否则 pending——「每域须设备确认+运行态两条回报都可用才允许显示
//     已生效」，docs/17 §4.6.3）。
func (db *DB) AdvanceDeviceConfigVersion(ctx context.Context, domain, column string, version int64, at time.Time) (DeviceConfigAdvance, error) {
	switch column {
	case "persisted_version", "runtime_version":
	default:
		return DeviceConfigAdvance{}, fmt.Errorf("sqlite: 设备域推进列非法: %s", column)
	}
	if version < 1 {
		return DeviceConfigAdvance{Pseudo: true}, nil
	}
	cs, ok, err := db.GetConfigState(ctx, domain)
	if err != nil {
		return DeviceConfigAdvance{}, err
	}
	if !ok || version > cs.DesiredVersion {
		return DeviceConfigAdvance{Pseudo: true}, nil
	}
	current := cs.PersistedVersion
	if column == "runtime_version" {
		current = cs.RuntimeVersion
	}
	if version <= current {
		return DeviceConfigAdvance{}, nil // 陈旧/重复回报：幂等不回退
	}
	nextRuntime := cs.RuntimeVersion
	nextPersisted := cs.PersistedVersion
	if column == "persisted_version" {
		nextPersisted = version
	} else {
		nextRuntime = version
	}
	status := "pending"
	if nextPersisted == cs.DesiredVersion && nextRuntime == cs.DesiredVersion {
		status = "applied"
	}
	persistedMs := cs.PersistedMs
	if column == "persisted_version" {
		persistedMs = sql.NullInt64{Int64: at.UnixMilli(), Valid: true}
	}
	_, err = db.sql.ExecContext(ctx, `UPDATE config_state SET `+column+`=?, persisted_ms=?,
  runtime_status=?, last_applied_ms=?, updated_ms=? WHERE domain=?`,
		version, persistedMs, status, at.UnixMilli(), at.UnixMilli(), domain)
	if err != nil {
		return DeviceConfigAdvance{}, err
	}
	return DeviceConfigAdvance{Advanced: true}, nil
}

// AdvanceDeviceConfigAck configAck 回报 → persisted 推进（docs/17 §4.4 ①）。
func (db *DB) AdvanceDeviceConfigAck(ctx context.Context, domain string, version int64, at time.Time) (DeviceConfigAdvance, error) {
	return db.AdvanceDeviceConfigVersion(ctx, domain, "persisted_version", version, at)
}

// AdvanceDeviceConfigRuntime 301 configVersions 回报 → runtime 推进（docs/17 §4.4 ②）。
func (db *DB) AdvanceDeviceConfigRuntime(ctx context.Context, domain string, version int64, at time.Time) (DeviceConfigAdvance, error) {
	return db.AdvanceDeviceConfigVersion(ctx, domain, "runtime_version", version, at)
}

// DeviceConfigDomains 列举 config_state 内全部设备域行（device.%，设置页设备域
// 三态块投影数据面——按域名字典序稳定输出）。
func (db *DB) DeviceConfigDomains(ctx context.Context) ([]string, error) {
	rows, err := db.QueryDump(ctx, `SELECT domain FROM config_state WHERE domain LIKE 'device.%' ORDER BY domain`)
	if err != nil {
		return nil, err
	}
	out := make([]string, 0, len(rows))
	for _, r := range rows {
		out = append(out, r[0])
	}
	return out, nil
}
