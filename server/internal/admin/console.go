// 完整管理后台数据面（W-P0 admin-ui 车道）：在四端点最小面之上补齐日常运维
// 端点——概览聚合 / 设备操作 / 指令提交与详情 / 队列操作 / 回调 CRUD 与日志 /
// 执行与审计日志 / 设置（guard 配置·白名单·熔断·加密开关·令牌列表）。
//
// 纪律：
//   - 全部端点 requireAdmin（Bearer admin scope）；
//   - 写操作一律落审计（SR-12，kind 前缀 admin_）；
//   - 只读投影经 sqlite.QueryDump/既有 store 原语，不落第二事实源；
//   - 本包自治 schema 仅 admin_settings（KV，参照 api 包 openapi_callbacks 先例，
//     经 store 公共原语建表，不动 store 包）。
package admin

import (
	"context"
	"encoding/csv"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"cn.worktool.open/server/internal/api/compat"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// adminSettingsSchema 为管理面自治 KV 设置表（guard 配置持久化 / FR-43 加密开关）。
const adminSettingsSchema = `
CREATE TABLE IF NOT EXISTS admin_settings (
  key        TEXT PRIMARY KEY,
  value      TEXT NOT NULL,
  updated_ms INTEGER NOT NULL
);`

// openapiCallbacksSchema 为回调绑定表（物理表与 api 包同一张——单一事实源；
// DDL 镜像 api/openapi_rest.go openapiCallbackSchema，两侧 CREATE IF NOT EXISTS
// 幂等共建。管理面在未装配兼容面的部署（仅 admin）下也能管理回调绑定）。
const openapiCallbacksSchema = `
CREATE TABLE IF NOT EXISTS openapi_callbacks (
  id           INTEGER PRIMARY KEY AUTOINCREMENT,
  robot_id     TEXT NOT NULL,
  type         INTEGER NOT NULL,
  callback_url TEXT NOT NULL,
  created_ms   INTEGER NOT NULL,
  updated_ms   INTEGER NOT NULL,
  UNIQUE(robot_id, type)
);`

// ensureSchema 幂等建表（New 时调用一次）。T3.10：建表后兜底回填 config_state
// 本地域行（fresh DB 上 sqlite 迁移先于 admin_settings 建表跑过、彼时无 KV 可
// 读——此处补 0/0/0 applied 默认态行；幂等 INSERT OR IGNORE 不动既有行）。
func (s *Server) ensureSchema() error {
	if _, err := s.db.Exec(context.Background(), adminSettingsSchema); err != nil {
		return fmt.Errorf("admin: 建设置表失败: %w", err)
	}
	if _, err := s.db.Exec(context.Background(), openapiCallbacksSchema); err != nil {
		return fmt.Errorf("admin: 建回调绑定表失败: %w", err)
	}
	if err := s.db.EnsureLocalConfigStateTx(context.Background(), nil); err != nil {
		return fmt.Errorf("admin: 配置三态回填失败: %w", err)
	}
	return nil
}

// ---- 设置 KV 辅助 ----

const (
	settingsKeyGuard      = "guard_config"
	settingsKeyBreaker    = "breaker_config"
	settingsKeyEncryption = "comm_encryption_enabled"
	// settingsKeyEventCallbacks 事件回调开关 KV 键（与 api/events.go 同一单一
	// 事实源：api 包只读、管理面唯一写方；值 = {pushEventCallback, pushImage}
	// JSON。缺省形态 = 上游缺省（events.md §〇）：总门 true、图片 false）。
	settingsKeyEventCallbacks = "event_callback_config"
)

func (s *Server) settingGet(ctx context.Context, key string) (string, bool, error) {
	rows, err := s.db.QueryDump(ctx, `SELECT value FROM admin_settings WHERE key = ?`, key)
	if err != nil {
		return "", false, err
	}
	if len(rows) != 1 {
		return "", false, nil
	}
	return rows[0][0], true, nil
}

func (s *Server) settingPut(ctx context.Context, key, value string) error {
	_, err := s.db.Exec(ctx, `
INSERT INTO admin_settings(key, value, updated_ms) VALUES (?,?,?)
ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated_ms=excluded.updated_ms`,
		key, value, s.now().UTC().UnixMilli())
	return err
}

// Caller holds breakerSettingsMu: settings publication and startup replay share one order.
// T3.10：三态域键（guard/encryption/event_callbacks）保存时同事务推进
// desired/persisted/runtime 版本（本地域写 KV 成功即三版同进；breaker 为进程
// 内参数不在三态域集，恒跳过）。
func (s *Server) persistSettingWithAudit(ctx context.Context, key, value, kind, detail string) error {
	tx, err := s.db.Tx(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	now := s.now().UTC()
	if _, err = tx.ExecContext(ctx, `INSERT INTO admin_settings(key,value,updated_ms) VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_ms=excluded.updated_ms`, key, value, now.UnixMilli()); err != nil {
		return err
	}
	if err = s.db.InsertAudit(ctx, tx, kind, "", detail, now); err != nil {
		return err
	}
	if domain := configDomainForSettingsKey(key); domain != "" {
		if err = s.db.AdvanceConfigDesiredTx(ctx, tx, domain, now); err != nil {
			return err
		}
	}
	if err = tx.Commit(); err != nil {
		s.breakerSettingsUncertain = true
		return err
	}
	return nil
}

// configDomainForSettingsKey 设置 KV 键 → 三态域映射（T3.10 本地域集）。
func configDomainForSettingsKey(key string) string {
	switch key {
	case settingsKeyGuard:
		return "guard"
	case settingsKeyEncryption:
		return "encryption"
	case settingsKeyEventCallbacks:
		return "event_callbacks"
	}
	return ""
}

// ApplyPersistedSettings 把持久化设置重放至进程内服务（启动装配时调用一次；
// 集成步骤见 admin/README「接线」）。失败即返回错误（fail-fast，不静默降级）。
func (s *Server) ApplyPersistedSettings(ctx context.Context) error {
	s.breakerSettingsMu.Lock()
	defer s.breakerSettingsMu.Unlock()
	if _, err := s.db.EncryptionRequired(ctx); err != nil {
		return err
	}
	if s.pipeline == nil {
		return nil
	}
	raw, ok, err := s.settingGet(ctx, settingsKeyGuard)
	if err != nil {
		return err
	}
	if ok {
		var g scheduler.GuardConfig
		if err := json.Unmarshal([]byte(raw), &g); err != nil {
			return fmt.Errorf("admin: guard 配置持久化值损坏: %w", err)
		}
		if g.L1Window < time.Second || g.L1Window > time.Hour || g.L1MaxPerTx < 1 || g.L1MaxPerTx > 1000 {
			return fmt.Errorf("admin: persisted guard configuration outside accepted bounds")
		}
		s.pipeline.SetGuardConfig(g)
	}
	// S5：熔断参数持久化重放（损坏/越界值 fail-fast，不静默回落——与 PUT 校验同尺）
	if raw, ok, err := s.settingGet(ctx, settingsKeyBreaker); err != nil {
		return err
	} else if ok {
		var b scheduler.BreakerConfig
		if err := json.Unmarshal([]byte(raw), &b); err != nil {
			return fmt.Errorf("admin: breaker 配置持久化值损坏: %w", err)
		}
		if b.Window < 10*time.Second || b.Window > time.Hour ||
			b.MinSamples < 1 || b.MinSamples > 1000 ||
			b.Threshold <= 0 || b.Threshold > 1 ||
			b.Cooldown < 5*time.Second || b.Cooldown > time.Hour ||
			b.CloseSamples < 1 || b.CloseSamples > 100 {
			return fmt.Errorf("admin: breaker 配置持久化值越界: %s", raw)
		}
		s.pipeline.Breaker().SetConfig(b)
	}
	// T3.10：启动重放成功 → 三态 restart_restored=1、runtime 对齐 persisted
	//（无持久值域保持 0——无恢复即无恢复证据；恢复失败 fail-fast 不进此处）。
	now := s.now().UTC()
	for _, domain := range []string{"guard", "encryption", "event_callbacks"} {
		_ = s.db.MarkConfigRestartRestored(ctx, domain, now)
	}
	s.breakerSettingsUncertain = false
	return nil
}

// ---- ① 概览聚合：GET /api/v1/admin/overview ----

// handleCatalog 指令目录（2026-11-04 所有者反馈②③：数字 type 不可读/发送页无
// 引导）——52 条 REST 可提交指令的中文场景名/风险级/必填参数/示例载荷，供管理台
// 发送页分组选择与历史/队列/日志页枚举化渲染。单一事实源：openapi 注册表（编号）×
// scheduler plannedActionNames（中文名）× ClassifyRisk（风险级）× compat 必填表。
//
// 能力矩阵（契约注册表车道，2026-11-04）：每条目恒带 status（能力履历标记）与
// rawMsg（回执 rawMsg 字段语义注记）；?withSchema=1 另附 schema.required =
// 必填路径 → 参数类型（string/array/object），管理台发送页据此生成类型化输入项
// （缺省不带 schema 键，响应形态向后兼容）。
func (s *Server) handleCatalog(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	commands := buildCommandCatalog()
	for _, item := range commands {
		if item["type"] == 514 || item["type"] == 508 {
			typ := item["type"].(int)
			item["runtimeAvailable"] = s.db.ExtendedQueryEnabled(typ)
			item["runtimeReason"] = "需要显式开启受控结果留存、原归属及已登记回调；仅新任务可用"
		}
		if item["type"] == 239 {
			item["runtimeAvailable"] = s.db.Query239Enabled()
			item["runtimeReason"] = "239附504需显式开启保留扩展，并具备原归属及type0回调；仅新任务可用"
		}
	}
	if r.URL.Query().Get("withSchema") == "1" {
		for i, c := range adminCommandCatalog {
			commands[i]["schema"] = commandParamSchema(c.Example, c.Required)
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"commands": commands,
		"statusLegend": map[string]string{
			"queued": "已入队（待会话投递）", "dispatched": "已下发（待回执）",
			"succeeded": "成功", "failed": "失败", "expired": "超期",
			"rejected": "拒收", "execution_unknown": "结果未知（对账中）",
			"awaiting_approval": "待审批（L2）",
		},
		"riskLegend": map[string]string{
			"L0": "只读/零副作用（查询类）", "L1": "低风险写操作（可撤销/定向）",
			"L2": "高风险（群解散/删联系人/清缓存等，需独立审批）",
		},
	})
}

// buildCommandCatalog 由常量表合成（编号×中文名×风险×必填×示例×履历×rawMsg 注记）。
func buildCommandCatalog() []map[string]any {
	out := make([]map[string]any, 0, len(adminCommandCatalog))
	for _, c := range adminCommandCatalog {
		out = append(out, map[string]any{
			"type": c.Type, "name": c.Name, "risk": c.Risk,
			"required": c.Required, "example": c.Example, "group": c.Group,
			"status": c.Status, "rawMsg": rawMsgNote(c.Type),
		})
	}
	return out
}

// handleOverview 概览聚合（在线设备数/今日指令数/错误率/最近回调 + 队列与审批
// 待办）。今日 = 服务端 UTC 当天零点起；错误率分母仅计真实执行终态（干跑不
// 计入，FR-54 防污染风控统计）。
func (s *Server) handleOverview(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	ctx := r.Context()
	now := s.now().UTC()
	todayStart := time.Date(now.Year(), now.Month(), now.Day(), 0, 0, 0, 0, time.UTC).UnixMilli()

	one := func(query string, args ...any) string {
		rows, err := s.db.QueryDump(ctx, query, args...)
		if err != nil || len(rows) != 1 {
			return "0"
		}
		return rows[0][0]
	}
	devicesTotal := one(`SELECT COUNT(*) FROM devices`)
	// 在线数：逐台经 Deps.Online 探测（网关活连接；nil 注入时恒 false，诚实降级）。
	online := 0
	if rows, err := s.db.QueryDump(ctx, `SELECT device_id FROM devices`); err == nil {
		for _, row := range rows {
			if s.online(row[0]) {
				online++
			}
		}
	}
	todayCommands := one(`SELECT COUNT(*) FROM commands WHERE created_at >= ?`, todayStart)
	todaySucceeded := one(`SELECT COUNT(*) FROM commands WHERE created_at >= ? AND dry_run = 0 AND terminal_state = 'succeeded'`, todayStart)
	todayFailed := one(`SELECT COUNT(*) FROM commands WHERE created_at >= ? AND dry_run = 0 AND terminal_state = 'failed'`, todayStart)
	succ, _ := strconv.Atoi(todaySucceeded)
	fail, _ := strconv.Atoi(todayFailed)
	errorRate := 0.0
	if succ+fail > 0 {
		errorRate = float64(fail) / float64(succ+fail)
	}
	queued := one(`SELECT COUNT(*) FROM commands WHERE state = 'queued' AND dry_run = 0`)
	pendingApprovals := one(`SELECT COUNT(*) FROM approvals WHERE status = 'pending'`)
	pendingCallbacks := one(`SELECT COUNT(*) FROM outbox WHERE status = 'pending'`)

	// 最近回调（outbox 投递行，最近 10 条）。
	callbacks := []map[string]any{}
	if rows, err := s.db.QueryDump(ctx, `
SELECT id, COALESCE(command_id,''), kind, status, attempts, COALESCE(last_error,''), created_at, updated_at
FROM outbox ORDER BY updated_at DESC, id DESC LIMIT 10`); err == nil {
		for _, row := range rows {
			item := map[string]any{
				"id": row[0], "commandId": row[1], "kind": row[2], "status": row[3],
				"attempts": atoiDefault(row[4]), "lastError": row[5],
				"createdAtMs": atoiDefault(row[6]), "updatedAtMs": atoiDefault(row[7]),
			}
			callbacks = append(callbacks, item)
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"generatedAtMs":    now.UnixMilli(),
		"devicesTotal":     atoiDefault(devicesTotal),
		"devicesOnline":    online,
		"todayCommands":    atoiDefault(todayCommands),
		"todaySucceeded":   succ,
		"todayFailed":      fail,
		"todayErrorRate":   errorRate,
		"queuedCommands":   atoiDefault(queued),
		"pendingApprovals": atoiDefault(pendingApprovals),
		"pendingCallbacks": atoiDefault(pendingCallbacks),
		"recentCallbacks":  callbacks,
	})
}

func atoiDefault(s string) int {
	n, _ := strconv.Atoi(s)
	return n
}

// ---- ② 设备管理：列表增强 + 暂停/恢复/解绑 ----

// handleDeviceAction POST /api/v1/admin/devices/{deviceId}/pause|resume|unbind。
//
// 语义边界（如实登记，不夸大）：
//   - pause：devices.status='paused'。**强制执行范围 = 管理面指令提交门**
//     （handleCommandSubmit 拒绝向 paused 设备提交，409 DEVICE_PAUSED）+ v2
//     网关派发侧（gateway v2Session.flushBatch 跳过 paused 设备本轮冲刷并落
//     pause_skip_dispatch 审计，2026-11-04 接线）。v1 兼容面派发路径仍未检查。
//   - resume：status='active'。
//   - unbind：robot_id 置空（v1 兼容面绑定解除）。注：2026-11-03 起同身份重配对
//     （Ed25519 公钥不变）不再清空绑定（UpsertDevice 保留规则，会话 9 根因修复）；
//     公钥变化的重配对仍清空。
//   - delete：删除设备行（2026-11-04 所有者反馈——同物理机旧公钥时代的陈旧记录
//     清理；配对已按 Ed25519 归并防新增重复，存量异钥旧行经此清理）。历史
//     commands/sessions 行保留（审计不可毁）；robot 绑定随行删除。
func (s *Server) handleDeviceAction(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	deviceID := r.PathValue("deviceId")
	action := r.PathValue("action")
	if deviceID == "" {
		(&adminError{http.StatusBadRequest, "INVALID_DEVICE_ID", "deviceId 不能为空"}).write(w)
		return
	}
	ctx := r.Context()
	if s.db.ImmutableRobotOwnershipEnabled() && (action == "unbind" || action == "delete") {
		if action == "delete" {
			s.registryError(w, sqlite.ErrRobotBindingBlocked)
			return
		}
		auth := s.requireAdmin(w, r)
		if auth == nil {
			return
		}
		changed, e := s.db.ChangeRobotBindingCandidate(ctx, auth.TokenHash, "", deviceID, true, s.now().UTC())
		if e != nil {
			s.registryError(w, e)
			return
		}
		writeJSON(w, 200, map[string]any{"deviceId": deviceID, "robotId": "", "changed": changed})
		return
	}
	dev, found, err := s.db.GetDevice(ctx, deviceID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	now := s.now().UTC()
	switch action {
	case "pause", "resume":
		if !found {
			(&adminError{http.StatusNotFound, "DEVICE_NOT_FOUND", "设备 " + deviceID + " 不存在"}).write(w)
			return
		}
		status := "paused"
		if action == "resume" {
			status = "active"
		}
		if dev.Status == status {
			writeJSON(w, http.StatusOK, map[string]any{"deviceId": deviceID, "status": status, "changed": false})
			return
		}
		if _, err := s.db.Exec(ctx, `UPDATE devices SET status=?, updated_at=? WHERE device_id=?`,
			status, now.UnixMilli(), deviceID); err != nil {
			s.storeError(w, err)
			return
		}
		kind := "admin_device_paused"
		if action == "resume" {
			kind = "admin_device_resumed"
		}
		if err := s.db.InsertAudit(ctx, nil, kind, deviceID, "设备状态 → "+status, now); err != nil {
			s.storeError(w, err)
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"deviceId": deviceID, "status": status, "changed": true})
	case "delete":
		if !found {
			(&adminError{http.StatusNotFound, "DEVICE_NOT_FOUND", "设备 " + deviceID + " 不存在"}).write(w)
			return
		}
		deleted, err := s.db.DeleteDevice(ctx, deviceID)
		if err != nil {
			s.storeError(w, err)
			return
		}
		_ = s.db.InsertAudit(ctx, nil, "device_delete", deviceID, "管理面删除设备（陈旧记录清理）", now)
		writeJSON(w, http.StatusOK, map[string]any{"deviceId": deviceID, "deleted": deleted})
	case "unbind":
		if !found {
			(&adminError{http.StatusNotFound, "DEVICE_NOT_FOUND", "设备 " + deviceID + " 不存在"}).write(w)
			return
		}
		if dev.RobotID == "" {
			writeJSON(w, http.StatusOK, map[string]any{"deviceId": deviceID, "robotId": "", "changed": false})
			return
		}
		if _, err := s.db.Exec(ctx, `UPDATE devices SET robot_id=NULL, updated_at=? WHERE device_id=?`,
			now.UnixMilli(), deviceID); err != nil {
			s.storeError(w, err)
			return
		}
		if err := s.db.InsertAudit(ctx, nil, "admin_device_unbound", deviceID,
			"解除 robot 绑定（原 robotId="+dev.RobotID+"，v1 兼容面寻址与回调路由随之失效）", now); err != nil {
			s.storeError(w, err)
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"deviceId": deviceID, "robotId": "", "changed": true})
	default:
		(&adminError{http.StatusBadRequest, "INVALID_ACTION", "action 须为 pause|resume|unbind"}).write(w)
	}
}

// lastSessionMs 取设备最近一次会话时间（device_sessions 的 opened_at/created_at
// 最大值——最近 hello ≈ 最近心跳证据；无会话行 → 0）。诚实口径：devices 表无
// 心跳列，此处为最近会话痕迹而非逐帧心跳。
func (s *Server) lastSessionMs(ctx context.Context, deviceID string) int64 {
	rows, err := s.db.QueryDump(ctx, `
SELECT MAX(COALESCE(opened_at, created_at)) FROM device_sessions WHERE device_id = ?`, deviceID)
	if err != nil || len(rows) != 1 {
		return 0
	}
	n, _ := strconv.ParseInt(rows[0][0], 10, 64)
	return n
}

// ---- ③a 指令提交：POST /api/v1/admin/commands ----

type adminSubmitRequest struct {
	Target      string          `json:"target"`
	CommandType int             `json:"type"`
	Payload     json.RawMessage `json:"payload"` // 完整载荷对象；缺 type 字段时由 type 注入（CR ADM-2）
	Params      map[string]any  `json:"params"`  // 简写参数（与 type 合成 {"type":N,...}）
	DryRun      bool            `json:"dryRun"`
	ApprovalID  string          `json:"approvalId"`
	Actor       string          `json:"actor"`
	// IdempotencyKey 幂等键（CR ADM-4）：调用方（UI）生成并在重试时复用 → 同键
	// 同参重放返回原 commandId；留空时服务端生成 UUID（每请求唯一，仅登记口径
	// 一致，无跨请求重放保护）。响应回显实际使用的键。
	IdempotencyKey string `json:"idempotencyKey"`
}

// adminForwardTokenTTL 为 X11-P3 管理台→OpenAPI 转发凭据的短期有效期（第二道
// 栅栏：调用方在提交返回后立即吊销；若吊销写失败，凭据也在此窗口后惰性失效）。
const adminForwardTokenTTL = 10 * time.Minute

// handleCommandSubmit 管理面指令提交：与兼容面同一条统一管线（scheduler.Submit
// ——幂等/熔断/审批/白名单/限速/风险冻结全链生效），非旁路。鉴权 =
// requireAdminSubmit（P0-3：approver 决议令牌 403 ADMIN_SCOPE_REQUIRED，决议
// 身份不得进提交管线）。申请人安全身份 = "admin-token:" + 令牌 hash 前 16 hex
// （请求体自由文本 actor 降级为展示后缀拼入）——与决议侧 "approver-token:" 前
// 16 恒异前缀，DecideApproval 的 approver≠actor 文本比较天然成立，管线自由文
// 本旁路（声明他人名义申请/决议）随之关闭。
func (s *Server) handleCommandSubmit(w http.ResponseWriter, r *http.Request) {
	sub := s.requireAdminSubmit(w, r)
	if sub == nil {
		return
	}
	var req adminSubmitRequest
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY", "请求体解析失败/含未定义字段（须为 {target,type,params|payload,dryRun,approvalId,actor}）"}).write(w)
		return
	}
	req.Target = strings.TrimSpace(req.Target)
	req.Actor = strings.TrimSpace(req.Actor)
	actor := scopedIdentity("admin-token:", sub.TokenHash, req.Actor)
	if req.Target == "" {
		(&adminError{http.StatusBadRequest, "INVALID_TARGET", "target 必填（deviceId 或 v1:robotId）"}).write(w)
		return
	}
	// 载荷合成：payload 优先；否则 {"type":N, ...params}。
	// payload 缺 type 字段时注入 type=req.CommandType（CR ADM-2：无参数指令经 UI
	// 等价载荷 {} 不再 E02「payload 缺 type」；type 显式不一致仍交管线 400 拒绝）。
	payload := ""
	if len(req.Payload) > 0 {
		var probe map[string]json.RawMessage
		if err := json.Unmarshal(req.Payload, &probe); err != nil || probe == nil {
			// 字面量 null 能被 Unmarshal 成功解码成 nil map，随后对 nil map 赋值会 panic（连接被框架兜住、
			// 管理台拿到连接中断而非错误 JSON）。2026-11-28 全量复核时发现。
			(&adminError{http.StatusBadRequest, "INVALID_PAYLOAD", "payload 须为 JSON 对象"}).write(w)
			return
		}
		if _, hasType := probe["type"]; !hasType {
			probe["type"], _ = json.Marshal(req.CommandType)
			raw, err := json.Marshal(probe)
			if err != nil {
				(&adminError{http.StatusBadRequest, "INVALID_PAYLOAD", "payload 序列化失败: " + err.Error()}).write(w)
				return
			}
			payload = string(raw)
		} else {
			payload = string(req.Payload)
		}
	} else {
		obj := map[string]any{"type": req.CommandType}
		for k, v := range req.Params {
			obj[k] = v
		}
		raw, err := json.Marshal(obj)
		if err != nil {
			(&adminError{http.StatusBadRequest, "INVALID_PAYLOAD", "params 序列化失败: " + err.Error()}).write(w)
			return
		}
		payload = string(raw)
	}
	// 管理台直提型（consoleOnlyCatalogTypes：REST 兼容面不收、本面是唯一提交面）补
	// 必填 fail-fast（2026-11-28）：同一张 compat 必填表（表外类型透传）。此前本面对
	// 305 缺 originalContent 不设防——要到端侧 IntentNormalizer 才以 101001 拒绝，管理台
	// 看到的是一条失败指令而非提交错误。REST 面内类型维持既有宽容面（行为不变；
	// 其 fail-fast 在兼容面 router）。
	if consoleOnlyCatalogTypes[req.CommandType] {
		if err := compat.ValidateRequired(req.CommandType, payload); err != nil {
			(&adminError{http.StatusBadRequest, "INVALID_PAYLOAD", "载荷必填校验失败: " + err.Error()}).write(w)
			return
		}
	}
	ctx := r.Context()
	// 管理面设备暂停门 + 目标归一（P0 修复：裸 robotId 必须→deviceId——派发泵
	// v2ByDev 按 deviceId 索引，robotId 索引会 miss 导致指令永久 queued）。
	resolvedTarget := req.Target
	if dev, ok, err := s.resolveDeviceForTarget(ctx, req.Target); err != nil {
		s.storeError(w, err)
		return
	} else if ok {
		if dev.Status == "paused" {
			(&adminError{http.StatusConflict, "DEVICE_PAUSED",
				"设备 " + dev.DeviceID + " 已被管理面暂停（恢复后再提交；已排队指令在网关派发侧同步拦截）"}).write(w)
			return
		}
		resolvedTarget = dev.DeviceID
	}
	// B5 复核（2026-11-04）：裸 robotId **不需要** v1: 前缀兜底——派发泵
	// DispatchQueued 对无前缀 target 直查 h.v1[robotId]（v1 连接按 robotId
	// 登记）即可路由；改写存储 target 反而破坏 queued-only 用例语义。真正
	// 缺口是 robot_id 绑定丢失（会话 9 已修），配对设备提交正常归一。
	//
	// X11-P3（DEC-3，2026-11-14）：registry/组合装配（ImmutableRobotOwnership）
	// 下管理台提交改走 OpenAPI 通道——服务端拦截改转发：管理面令牌自身仍无
	// owner scope（结构性防绕过保持），转发以**登记 robot 身份**铸造一次性
	// 服务端内部短期凭据（raw 绝不出服务端、不出现在任何响应），经
	// AuthenticatedCommandAdmissionScope 走与真实 OpenAPI 提交完全相同的归属
	// 门链（ValidateCommandAdmissionScope / InsertCommandWithRobotOwnerCandidate
	// ——指令归属快照落 command_robot_owner_candidate，robot_id=目标设备绑定的
	// 登记 robot），提交返回后凭据立即吊销。普通模式不走此面，行为逐字不变。
	var ownerScope *sqlite.CommandAdmissionScope
	channel := ""
	forwardRobot := ""
	if s.db.ImmutableRobotOwnershipEnabled() {
		if strings.HasPrefix(req.Target, "v1:") {
			(&adminError{http.StatusConflict, "OPENAPI_FORWARD_UNSUPPORTED",
				"registry/组合模式下管理台提交经服务端转发 OpenAPI 通道，不支持 v1: 前缀目标（owner 归属门要求 deviceId 绑定登记 robot）"}).write(w)
			return
		}
		dev, ok, derr := s.resolveDeviceForTarget(ctx, resolvedTarget)
		if derr != nil {
			s.storeError(w, derr)
			return
		}
		if !ok || dev.RobotID == "" {
			(&adminError{http.StatusConflict, "OPENAPI_FORWARD_UNAVAILABLE",
				"registry/组合模式下管理台提交经服务端转发 OpenAPI 通道：目标设备不存在或未绑定 robot——先在「机器人登记与绑定」完成登记与绑定"}).write(w)
			return
		}
		forwardRobot = dev.RobotID
		raw, kerr := wire.RandomHex(32)
		if kerr != nil {
			(&adminError{http.StatusInternalServerError, "KEYGEN", kerr.Error()}).write(w)
			return
		}
		forwardHash := sha256Hex(raw)
		mintAt := s.now().UTC()
		if ferr := s.db.IssueAdminForwardRobotToken(ctx, sub.TokenHash, forwardHash, forwardRobot, "default",
			adminForwardTokenTTL, mintAt); ferr != nil {
			s.registryError(w, ferr)
			return
		}
		// 提交返回（成功或失败）即吊销转发凭据：重试/幂等重放走新铸凭据，
		// 归属一致性由 ValidateCommandReplayOwner 对 robot/tenant 判定保证。
		defer func() {
			if rerr := s.db.RevokeAdminForwardRobotToken(context.Background(), forwardHash); rerr != nil {
				s.log.Printf("admin: X11-P3 转发凭据吊销失败（hash 前 8=%s，短期过期兜底）: %v", forwardHash[:8], rerr)
			}
		}()
		ownerScope = sqlite.AuthenticatedCommandAdmissionScope(sqlite.APIToken{
			TokenHash: forwardHash, RobotID: forwardRobot, Tenant: "default", Scope: sqlite.TokenScopeRobot,
		})
		channel = "openapi-forward"
	}
	// 幂等键（CR ADM-4）：与兼容面同一条统一管线在幂等维度对齐——调用方键优先
	// （重试复用 → 重放保护），留空则服务端生成（响应回显，供调用方续用）。
	idemKey := strings.TrimSpace(req.IdempotencyKey)
	if idemKey == "" {
		idemKey = "admin-" + wire.NewUUID()
	}
	res, err := s.pipeline.Submit(ctx, scheduler.SubmitRequest{
		OwnerScope: ownerScope,
		Tenant:     "default", Actor: actor, Operation: "admin.submit", Key: idemKey,
		Target: resolvedTarget, CommandType: req.CommandType, Payload: payload,
		DryRun: req.DryRun, ApprovalID: strings.TrimSpace(req.ApprovalID),
	})
	if err != nil {
		s.writeSubmitError(w, res, err)
		return
	}
	now := s.now().UTC()
	auditDetail := fmt.Sprintf("target=%s type=%d dryRun=%v actor=%s state=%s idemKey=%s", req.Target, req.CommandType, req.DryRun, actor, res.State, idemKey)
	if channel != "" {
		auditDetail += fmt.Sprintf(" channel=%s forwardRobot=%s（服务端内部短期凭据已吊销）", channel, forwardRobot)
	}
	_ = s.db.InsertAudit(ctx, nil, "admin_command_submitted", res.CommandID, auditDetail, now)
	status := http.StatusCreated
	state := res.State
	body := map[string]any{"commandId": res.CommandID, "state": state, "replay": res.Replay, "dryRun": req.DryRun, "idempotencyKey": idemKey}
	if channel != "" {
		body["channel"] = channel
		body["forwardRobotId"] = forwardRobot
	}
	// 设备在线态透出（2026-11-04 所有者反馈：设备离线时指令入队静默无反馈）：
	// queued + 离线 → UI 明示「设备离线，上线后投递；24h 未投递自动取消」。
	if state == "queued" {
		if dev, ok, derr := s.resolveDeviceForTarget(ctx, req.Target); derr == nil && ok && s.online != nil {
			body["deviceOnline"] = s.online(dev.DeviceID)
		} else if s.online != nil {
			body["deviceOnline"] = s.online(req.Target) // 未解析到设备行：按原目标探测
		}
	}
	if state == "awaiting_approval" {
		status = http.StatusAccepted
		body["approvalId"] = res.ApprovalID
		body["message"] = "L2 指令已登记待审批（FR-53）：到「审批」视图决议后携 approvalId 重新提交"
	}
	// 干跑：与兼容面同路径沿同一状态机同步产出报告（FR-54；ExecuteDryRun 幂等
	// 可重入，同键重试从断点收敛，不死键）。
	if req.DryRun && res.CommandID != "" {
		report, derr := s.pipeline.ExecuteDryRun(ctx, res.CommandID)
		if derr != nil {
			(&adminError{http.StatusInternalServerError, "DRYRUN", "干跑执行失败: " + derr.Error()}).write(w)
			return
		}
		body["dryRunReport"] = report
		body["state"] = "succeeded"
	}
	writeJSON(w, status, body)
}

// resolveDeviceForTarget 把提交目标解析为设备行（v2 deviceId 直查；v1:robotId
// 反查 robot 绑定）。无设备行（纯 v1 命名空间机器人）→ ok=false，不拦截。
func (s *Server) resolveDeviceForTarget(ctx context.Context, target string) (deviceRow, bool, error) {
	id := target
	if rid := strings.TrimPrefix(target, "v1:"); rid != target {
		rows, err := s.db.QueryDump(ctx, `SELECT device_id FROM devices WHERE robot_id = ?`, rid)
		if err != nil {
			return deviceRow{}, false, err
		}
		if len(rows) != 1 {
			return deviceRow{}, false, nil
		}
		id = rows[0][0]
	} else if !strings.HasPrefix(target, "v1:") {
		// 裸 robotId（P0 修复）：target 本身命中 devices.robot_id → 归一为 deviceId
		rows, err := s.db.QueryDump(ctx, `SELECT device_id FROM devices WHERE robot_id = ?`, target)
		if err != nil {
			return deviceRow{}, false, err
		}
		if len(rows) == 1 {
			id = rows[0][0]
		}
	} else if id != "" {
		// 裸 robotId 归一（2026-11-04 会话 11 真机实证：管理面以 robotId 提交不经
		// 归一 → 派发泵按 deviceId 索引找不到会话 → 指令永久 queued——与提交门/
		// outbox 侧同缺口三处同修）。target 本身命中 devices.robot_id 即改写为 deviceId。
		rows, err := s.db.QueryDump(ctx, `SELECT device_id FROM devices WHERE robot_id = ?`, target)
		if err != nil {
			return deviceRow{}, false, err
		}
		if len(rows) == 1 {
			id = rows[0][0]
		}
	}
	rows, err := s.db.QueryDump(ctx, `SELECT device_id, COALESCE(robot_id,''), status FROM devices WHERE device_id = ?`, id)
	if err != nil {
		return deviceRow{}, false, err
	}
	if len(rows) != 1 {
		return deviceRow{}, false, nil
	}
	return deviceRow{DeviceID: rows[0][0], RobotID: rows[0][1], Status: rows[0][2]}, true, nil
}

type deviceRow struct {
	DeviceID string
	RobotID  string
	Status   string
}

// writeSubmitError 把 Submit 错误映射为 HTTP（与兼容面 openapi.go 映射同型）。
func (s *Server) writeSubmitError(w http.ResponseWriter, res scheduler.SubmitResult, err error) {
	var ge *scheduler.GuardError
	if errors.As(err, &ge) {
		switch ge.Code {
		case scheduler.ErrCodeApprovalNeeded:
			// 待审批不是错误：202 + approvalId（UI 引导决议流）。
			writeJSON(w, http.StatusAccepted, map[string]any{
				"state": "awaiting_approval", "approvalId": res.ApprovalID, "message": ge.Msg,
			})
			return
		case scheduler.ErrCodeCircuitOpen:
			(&adminError{http.StatusServiceUnavailable, ge.Code, ge.Msg}).write(w)
			return
		case scheduler.ErrCodeRateLimited:
			(&adminError{http.StatusTooManyRequests, ge.Code, ge.Msg}).write(w)
			return
		case scheduler.ErrCodeNotWhitelisted, scheduler.ErrCodeApproverConflict:
			(&adminError{http.StatusForbidden, ge.Code, ge.Msg}).write(w)
			return
		case scheduler.ErrCodeApprovalMismatch:
			(&adminError{http.StatusConflict, ge.Code, ge.Msg}).write(w)
			return
		}
		(&adminError{http.StatusForbidden, ge.Code, ge.Msg}).write(w)
		return
	}
	if errors.Is(err, scheduler.ErrIdempotencyConflict) || errors.Is(err, scheduler.ErrRiskFrozen) {
		(&adminError{http.StatusConflict, "SUBMIT_REJECTED", err.Error()}).write(w)
		return
	}
	// 静态校验拒绝（E02）等 → 400。
	(&adminError{http.StatusBadRequest, "SUBMIT_REJECTED", err.Error()}).write(w)
}

// ---- ③b 指令详情：GET /api/v1/admin/commands/{commandId} ----

// handleCommandDetail 单条指令全量视图：指令行 + 载荷 + E01→E18 事件轨迹 +
// 结果 JSON（outbox exec_result 载荷）。载荷/结果仅在单条详情面展示（授权
// admin 专属），审计流列表仍仅元数据（docs/02 §6.1 口径，见 admin/README）。
func (s *Server) handleCommandDetail(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	commandID := r.PathValue("commandId")
	ctx := r.Context()
	rows, err := s.db.QueryDump(ctx, `
SELECT command_id, target, command_type, payload, state, risk_class, dry_run, created_at,
COALESCE(dispatched_at,0), COALESCE(ack_deadline,0), COALESCE(terminal_at,0), COALESCE(terminal_state,''), epoch, seq
FROM commands WHERE command_id = ?`, commandID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if len(rows) != 1 {
		(&adminError{http.StatusNotFound, "COMMAND_NOT_FOUND", "指令 " + commandID + " 不存在"}).write(w)
		return
	}
	row := rows[0]
	cmd := map[string]any{
		"commandId": row[0], "target": row[1], "type": atoiDefault(row[2]), "payload": row[3],
		"state": row[4], "riskClass": row[5], "dryRun": row[6] == "1",
		"createdAtMs": atoiDefault(row[7]), "dispatchedAtMs": atoiDefault(row[8]),
		"ackDeadlineMs": atoiDefault(row[9]), "terminalAtMs": atoiDefault(row[10]),
		"terminalState": row[11], "epoch": atoiDefault(row[12]), "seq": atoiDefault(row[13]),
	}
	events := []map[string]any{}
	if erows, err := s.db.QueryDump(ctx, `
SELECT edge_id, from_state, to_state, event, detail, at FROM command_events WHERE command_id = ? ORDER BY id`, commandID); err != nil {
		s.storeError(w, err)
		return
	} else {
		for _, e := range erows {
			events = append(events, map[string]any{
				"edge": e[0], "fromState": e[1], "toState": e[2], "event": e[3],
				"detail": e[4], "atMs": atoiDefault(e[5]),
			})
		}
	}
	results := []map[string]any{}
	if orows, err := s.db.QueryDump(ctx, `
SELECT id, kind, status, attempts, COALESCE(last_error,''), payload, created_at FROM outbox WHERE command_id = ? ORDER BY id`, commandID); err != nil {
		s.storeError(w, err)
		return
	} else {
		for _, o := range orows {
			var parsed any
			if json.Unmarshal([]byte(o[5]), &parsed) == nil {
				results = append(results, map[string]any{
					"id": atoiDefault(o[0]), "kind": o[1], "status": o[2], "attempts": atoiDefault(o[3]),
					"lastError": o[4], "payload": parsed, "createdAtMs": atoiDefault(o[6]),
				})
			}
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"command": cmd, "events": events, "results": results})
}

// ---- ③c 队列视图：GET/DELETE /api/v1/admin/queue(+/{commandId}/priority) ----

// handleQueueList 当前排队指令（queued 且非干跑；排序 = sort_key 优先，
// 未重排行按 created_at FIFO——T3.7 起 created_at 不再被插队改写）。
// ?target= 过滤；?batchId= 批次过滤（T3.7 additive）；默认全部目标。
// 行投影带 revision/sortKey（管理台行操作可携 If-Match 乐观锁）。
func (s *Server) handleQueueList(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	ctx := r.Context()
	query := `
SELECT command_id, target, command_type, risk_class, dry_run, created_at, batch_id, child_key, revision, sort_key
FROM commands WHERE state = 'queued' AND dry_run = 0`
	var args []any
	if tg := strings.TrimSpace(r.URL.Query().Get("target")); tg != "" {
		query += ` AND target = ?`
		args = append(args, tg)
	}
	if bid := strings.TrimSpace(r.URL.Query().Get("batchId")); bid != "" {
		query += ` AND batch_id = ?`
		args = append(args, bid)
	}
	query += ` ORDER BY target, CASE WHEN sort_key<>0 THEN sort_key ELSE created_at END, created_at, rowid`
	rows, err := s.db.QueryDump(ctx, query, args...)
	if err != nil {
		s.storeError(w, err)
		return
	}
	position := map[string]int{}
	items := make([]map[string]any, 0, len(rows))
	for _, row := range rows {
		position[row[1]]++
		item := map[string]any{
			"commandId": row[0], "target": row[1], "type": atoiDefault(row[2]),
			"riskClass": row[3], "position": position[row[1]], "createdAtMs": atoiDefault(row[5]),
			"revision": atoiDefault(row[8]), "sortKey": atoiDefault(row[9]),
		}
		if row[6] != "" { // 非批量指令零值不投影（现状消费者零破坏）
			item["batchId"] = row[6]
			item["childKey"] = row[7]
		}
		items = append(items, item)
	}
	writeJSON(w, http.StatusOK, map[string]any{"queue": items, "count": len(items)})
}

// queueCancelOutcome 单条取消结果（P3-CANCEL-QUEUE 部分成功语义：每条独立
// 原子执行并分类，单条失败不中断批次；结果同时用于 HTTP 逐条响应与
// admin_queue_cleared 机读审计）。
type queueCancelOutcome struct {
	CommandID string `json:"commandId"`
	Status    string `json:"status"` // cancelled | not_queued | not_found | failed
	State     string `json:"state,omitempty"`
	Error     string `json:"error,omitempty"`
}

// adminQueueCancelReason 101018 回执归因（回调方机读；与兼容面 304/305 同码）。
const adminQueueCancelReason = "待执行指令被管理面队列操作清理（clear/remove）"

// cancelQueuedOne 对单条排队指令执行原子取消+回执（状态迁移/事件/审计/墓碑/
// 101018 回执同事务）并按结果分类：
//   - cancelled：本事务提交成功；
//   - not_queued：快照后被并发迁出（IllegalTransitionError——重读现行状态
//     归类，如 dispatched/running；不判失败，重试语义为跳过）；
//   - not_found：指令不存在（commands 无删除路径，防御性归类）；
//   - failed：事务失败（含回执写失败——原子回滚，指令保持 queued，可重试）。
func (s *Server) cancelQueuedOne(ctx context.Context, commandID string) queueCancelOutcome {
	err := s.pipeline.CancelQueuedWithReceipt(ctx, commandID, "admin", adminQueueCancelReason)
	if err == nil {
		return queueCancelOutcome{CommandID: commandID, Status: "cancelled"}
	}
	var it *statemachine.IllegalTransitionError
	if errors.As(err, &it) {
		if cur, ok, qerr := s.db.GetCommand(ctx, commandID); qerr == nil && ok {
			return queueCancelOutcome{CommandID: commandID, Status: "not_queued", State: cur.State}
		}
		return queueCancelOutcome{CommandID: commandID, Status: "not_queued", State: it.From}
	}
	if _, ok, qerr := s.db.GetCommand(ctx, commandID); qerr == nil && !ok {
		return queueCancelOutcome{CommandID: commandID, Status: "not_found"}
	}
	return queueCancelOutcome{CommandID: commandID, Status: "failed", Error: err.Error()}
}

// queueClearAuditDetail admin_queue_cleared 审计 detail 的机读 JSON 形态
// （P3 对账读回：GET /api/v1/admin/queue/clears 逐字段投影，不再解析人类句子）。
type queueClearAuditDetail struct {
	Attempted int                  `json:"attempted"`
	Cancelled []string             `json:"cancelled"`
	NotQueued []queueCancelOutcome `json:"notQueued,omitempty"`
	Failed    []queueCancelOutcome `json:"failed,omitempty"`
	Truncated bool                 `json:"truncated"`
}

// adminQueueClearSnapshotCap 清空快照上限（与既有 500 一致；打满即 truncated，
// 响应明示再清一次，不以静默截断冒充全部完成）。
const adminQueueClearSnapshotCap = 500

// ifMatchRevision 解析可选请求头 If-Match: <revision>（T3.7 队列行乐观锁）。
// 携带且与当前行 revision 不匹配 → 调用方回 409 REVISION_CONFLICT + 当前行
// 快照；未携带（ok=false）= 现状语义（管理台 v1 逐步切换，不强制破坏）。
func ifMatchRevision(r *http.Request) (int64, bool) {
	v := strings.TrimSpace(r.Header.Get("If-Match"))
	if v == "" {
		return -1, false
	}
	n, err := strconv.ParseInt(v, 10, 64)
	if err != nil || n < 0 {
		return -1, false // 形态不符按未携带处理（additive：不新增拒绝面）
	}
	return n, true
}

// writeRevisionConflict 409 REVISION_CONFLICT + 当前行快照（docs/17 §1.3：
// 管理台按「保留本地编辑，展示最新服务端差异」处理，不静默覆盖）。
func (s *Server) writeRevisionConflict(w http.ResponseWriter, cmd sqlite.Command) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusConflict)
	_ = json.NewEncoder(w).Encode(map[string]any{
		"error": "REVISION_CONFLICT",
		"message": fmt.Sprintf("该行已被其他操作变更（revision=%d；请刷新后重试，本地编辑已保留）",
			cmd.Revision),
		"commandId": cmd.CommandID, "state": cmd.State,
		"revision": cmd.Revision, "sortKey": cmd.SortKey,
	})
}

// handleQueueRemove DELETE /api/v1/admin/queue/{commandId}（移除单条 = 上游 305
// 指定清除语义：仅 queued 可清；取消+101018 回执同事务原子——失败整条回滚，
// 不再存在「已取消无回执」中间态）。T3.7：可携 If-Match: <revision> 乐观锁
// （不匹配 → 409 REVISION_CONFLICT + 当前行快照；不携带 = 现状语义）。
// L2 审批豁免登记（REV-SRV-05）：admin scope 即授权决议面（requireAdmin）且
// 操作落审计——兼容面同语义操作须走 L2 审批门（api requireQueueOpApproval），
// 本面豁免已在 docs/05 矩阵登记（两面差异显式化，不静默）。
func (s *Server) handleQueueRemove(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	commandID := r.PathValue("commandId")
	ctx := r.Context()
	cmd, ok, err := s.db.GetCommand(ctx, commandID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok {
		(&adminError{http.StatusNotFound, "COMMAND_NOT_FOUND", "指令 " + commandID + " 不存在"}).write(w)
		return
	}
	if cmd.State != "queued" {
		(&adminError{http.StatusConflict, "NOT_QUEUED",
			fmt.Sprintf("指令不在队列中（state=%s；仅 queued 待执行指令可移除）", cmd.State)}).write(w)
		return
	}
	if expect, has := ifMatchRevision(r); has {
		snap, cerr := s.pipeline.CancelQueuedWithReceiptIfMatch(ctx, commandID, "admin", adminQueueCancelReason, expect)
		if cerr != nil {
			if errors.Is(cerr, sqlite.ErrRevisionConflict) {
				s.writeRevisionConflict(w, snap)
				return
			}
			(&adminError{http.StatusInternalServerError, "CANCEL", cerr.Error()}).write(w)
			return
		}
		if raw, jerr := json.Marshal(queueClearAuditDetail{
			Attempted: 1, Cancelled: []string{commandID},
		}); jerr == nil {
			_ = s.db.InsertAudit(ctx, nil, "admin_queue_removed", commandID, string(raw), s.now().UTC())
		}
		writeJSON(w, http.StatusOK, map[string]any{"commandId": commandID, "status": "cancelled"})
		return
	}
	out := s.cancelQueuedOne(ctx, commandID)
	switch out.Status {
	case "cancelled":
		// 单条操作审计（机读 JSON；写失败不使已生效状态变 HTTP 失败——既有纪律）。
		if raw, jerr := json.Marshal(queueClearAuditDetail{
			Attempted: 1, Cancelled: []string{commandID},
		}); jerr == nil {
			_ = s.db.InsertAudit(ctx, nil, "admin_queue_removed", commandID, string(raw), s.now().UTC())
		}
		writeJSON(w, http.StatusOK, map[string]any{"commandId": commandID, "status": "cancelled"})
	case "not_queued", "not_found":
		(&adminError{http.StatusConflict, "NOT_QUEUED",
			fmt.Sprintf("指令不在队列中（state=%s；仅 queued 待执行指令可移除）", out.State)}).write(w)
	default:
		(&adminError{http.StatusInternalServerError, "CANCEL", out.Error}).write(w)
	}
}

// handleQueueClear DELETE /api/v1/admin/queue?target=X（清空目标队列 = 上游 304
// 语义；逐条原子取消 + 101018 回执）。P3-CANCEL-QUEUE 部分成功语义：每条独立
// 事务、首条失败不中断批次；HTTP 200 携带逐条结果（cancelled/not_queued/
// not_found/failed），快照打满 500 条置 truncated=true。空队列/零成功不推断
// 「原请求已成功」——对账依据是 GET /api/v1/admin/queue/clears 读回的服务端
// 记录，不是列表为空。L2 审批豁免登记同 handleQueueRemove（REV-SRV-05）。
func (s *Server) handleQueueClear(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	target := strings.TrimSpace(r.URL.Query().Get("target"))
	if target == "" {
		(&adminError{http.StatusBadRequest, "INVALID_TARGET", "清空须指定 ?target=（deviceId 或 v1:robotId）"}).write(w)
		return
	}
	ctx := r.Context()
	queued, err := s.pipeline.QueuedForTarget(ctx, target, adminQueueClearSnapshotCap)
	if err != nil {
		s.storeError(w, err)
		return
	}
	detail := queueClearAuditDetail{
		Attempted: len(queued), Cancelled: []string{},
		NotQueued: []queueCancelOutcome{}, Failed: []queueCancelOutcome{},
		Truncated: len(queued) >= adminQueueClearSnapshotCap,
	}
	results := make([]queueCancelOutcome, 0, len(queued))
	for _, c := range queued {
		out := s.cancelQueuedOne(ctx, c.CommandID)
		results = append(results, out)
		switch out.Status {
		case "cancelled":
			detail.Cancelled = append(detail.Cancelled, out.CommandID)
		case "not_queued", "not_found":
			detail.NotQueued = append(detail.NotQueued, out)
		default:
			detail.Failed = append(detail.Failed, out)
		}
	}
	// 聚合审计机读 JSON（写失败不使已生效状态变 HTTP 失败——既有纪律保持）。
	if raw, jerr := json.Marshal(detail); jerr == nil {
		_ = s.db.InsertAudit(ctx, nil, "admin_queue_cleared", target, string(raw), s.now().UTC())
	}
	skipped := len(detail.NotQueued)
	writeJSON(w, http.StatusOK, map[string]any{
		"target": target, "attempted": detail.Attempted,
		"cleared": len(detail.Cancelled), "skipped": skipped, "failed": len(detail.Failed),
		"results": results, "commandIds": detail.Cancelled, "truncated": detail.Truncated,
	})
}

// handleQueueClearsList GET /api/v1/admin/queue/clears?target=X&limit=N（P3
// 对账读回：目标维度的服务端清队记录——跨刷新/跨浏览器/跨操作员的唯一恢复
// 证据源）。投影 audit_log(kind=admin_queue_cleared, subject=target) 倒序，
// detail 为 JSON 时逐字段展开；存量人类句子格式（本改动前）如实 legacy=true
// 原样返回，不猜。空记录 = 没有服务端清队证据，不是「原请求成功」。
func (s *Server) handleQueueClearsList(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	target := strings.TrimSpace(r.URL.Query().Get("target"))
	if target == "" {
		(&adminError{http.StatusBadRequest, "INVALID_TARGET", "对账须指定 ?target=（deviceId 或 v1:robotId）"}).write(w)
		return
	}
	limit := pageLimit(r, 20, 100)
	ctx := r.Context()
	rows, err := s.db.QueryDump(ctx,
		`SELECT detail, at FROM audit_log WHERE kind = 'admin_queue_cleared' AND subject = ? ORDER BY id DESC LIMIT ?`,
		target, limit)
	if err != nil {
		s.storeError(w, err)
		return
	}
	clears := make([]map[string]any, 0, len(rows))
	for _, row := range rows {
		item := map[string]any{"target": target, "atMs": atoiDefault(row[1])}
		var d queueClearAuditDetail
		if jerr := json.Unmarshal([]byte(row[0]), &d); jerr == nil {
			item["attempted"] = d.Attempted
			item["clearedCount"] = len(d.Cancelled)
			item["skippedCount"] = len(d.NotQueued)
			item["failedCount"] = len(d.Failed)
			item["truncated"] = d.Truncated
			item["cancelledIds"] = d.Cancelled
			if d.NotQueued != nil {
				item["notQueuedItems"] = d.NotQueued
			}
			if d.Failed != nil {
				item["failedItems"] = d.Failed
			}
		} else {
			item["legacy"] = true
			item["rawDetail"] = row[0]
		}
		clears = append(clears, item)
	}
	writeJSON(w, http.StatusOK, map[string]any{"target": target, "clears": clears, "count": len(clears)})
}

// handleQueuePriority POST /api/v1/admin/queue/{commandId}/priority（插队：把
// queued 指令的独立排序键 sort_key 抬到当前队首之前）。T3.7 起 created_at
// **不再改写**（v3 规格 §13.4 点名缺陷退役：耗时统计恢复真实）；排序改用
// sort_key（插队=队首 sort_key-1，未重排行 sort_key=0 按 created_at 回落）。
// 可携 If-Match: <revision> 乐观锁（不匹配 → 409 REVISION_CONFLICT + 快照）。
func (s *Server) handleQueuePriority(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	commandID := r.PathValue("commandId")
	ctx := r.Context()
	cmd, ok, err := s.db.GetCommand(ctx, commandID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok || cmd.State != "queued" {
		(&adminError{http.StatusNotFound, "NOT_QUEUED", "指令不存在或不在队列中（仅 queued 可插队）"}).write(w)
		return
	}
	queued, err := s.pipeline.QueuedForTarget(ctx, cmd.Target, 500)
	if err != nil {
		s.storeError(w, err)
		return
	}
	prev := 0
	for i, c := range queued {
		if c.CommandID == commandID {
			prev = i + 1
			break
		}
	}
	if prev == 0 {
		(&adminError{http.StatusNotFound, "NOT_QUEUED", "指令不在待执行队列中"}).write(w)
		return
	}
	adjusted := false
	sortKey := cmd.SortKey
	if prev > 1 {
		expect, has := ifMatchRevision(r)
		if !has {
			expect = -1 // 未携带 = 现状语义直通
		}
		key, snap, perr := s.pipeline.SetQueuePriorityIfMatch(ctx, commandID, expect)
		if perr != nil {
			if errors.Is(perr, sqlite.ErrRevisionConflict) {
				s.writeRevisionConflict(w, snap)
				return
			}
			if errors.Is(perr, sqlite.ErrNotFound) {
				(&adminError{http.StatusNotFound, "NOT_QUEUED", "指令不在待执行队列中"}).write(w)
				return
			}
			s.storeError(w, perr)
			return
		}
		sortKey = key
		adjusted = true
		now := s.now().UTC()
		_ = s.db.InsertAudit(ctx, nil, "admin_queue_priority", commandID,
			fmt.Sprintf("position %d→1（sort_key=%d 抬至队首前，created_at %d 未改写——T3.7 排序键独立）", prev, sortKey, cmd.CreatedAt.UnixMilli()), now)
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"commandId": commandID, "previousPosition": prev, "position": 1, "adjusted": adjusted,
		"sortKey": sortKey, "revision": cmd.Revision + map[bool]int64{true: 1, false: 0}[adjusted],
	})
}

// ---- ④ 回调管理：/api/v1/admin/callbacks（CRUD + 测试）与 /callbacks/logs ----

// adminCallbackRow 回调绑定投影（openapi_callbacks 表 = 兼容面同源单一事实；
// 管理面不落第二张配置表）。启用状态如实映射：绑定即启用，删除即停用（表无
// 独立 enabled 列——新增列会造成兼容面无视该列的假停用，不做）。
type adminCallbackRow struct {
	RobotID  string `json:"robotId"`
	Target   string `json:"target"` // 兼容面寻址 robot（v1）
	Type     int    `json:"type"`
	TypeName string `json:"typeName"`
	URL      string `json:"callbackUrl"`
	Enabled  bool   `json:"enabled"`
}

// 回调 type 枚举（与 api/openapi_rest.go 同源：0/1/5/6/11；管理面只读复用，
// 不另立枚举）。
var adminCallbackTypeNames = map[int]string{
	0: "群二维码回调", 1: "指令结果回调", 5: "机器人上线回调", 6: "机器人下线回调", 11: "消息回调",
}

// handleCallbacks 面板路由（方法守卫内派发）。
func (s *Server) handleCallbacks(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		s.handleCallbacksList(w, r)
	case http.MethodPost:
		s.handleCallbacksBind(w, r, "bind")
	case http.MethodPut:
		s.handleCallbacksBind(w, r, "update")
	case http.MethodDelete:
		s.handleCallbacksDelete(w, r)
	default:
		w.Header().Set("Allow", "GET, POST, PUT, DELETE")
		(&adminError{http.StatusMethodNotAllowed, "METHOD", "仅 GET/POST/PUT/DELETE"}).write(w)
	}
}

func (s *Server) handleCallbacksList(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	ctx := r.Context()
	rows, err := s.db.QueryDump(ctx, `SELECT robot_id, type, callback_url FROM openapi_callbacks ORDER BY robot_id, type`)
	if err != nil {
		s.storeError(w, err)
		return
	}
	items := make([]adminCallbackRow, 0, len(rows))
	for _, row := range rows {
		t := atoiDefault(row[1])
		items = append(items, adminCallbackRow{
			RobotID: row[0], Type: t, TypeName: adminCallbackTypeNames[t],
			URL: row[2], Enabled: true,
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{"callbacks": items, "count": len(items)})
}

type adminCallbackBindRequest struct {
	RobotID     string `json:"robotId"`
	Type        int    `json:"type"`
	CallbackURL string `json:"callBackUrl"`
}

// handleCallbacksBind POST（新增/覆盖同 type）与 PUT（仅更新已存在）。
// 绑定校验与兼容面同纪律：默认仅 loopback 接收器（SR-09），目标须以 200 +
// application/json 应答探测（硬性）；Deps.AllowNonLoopbackCallbacks 显式放行
// 后可绑外网（部署侧强制 TLS，SR-01）。
func (s *Server) handleCallbacksBind(w http.ResponseWriter, r *http.Request, op string) {
	auth := s.requireAdmin(w, r)
	if auth == nil {
		return
	}
	var req adminCallbackBindRequest
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY", "请求体须为 JSON 对象 {robotId, type, callBackUrl}"}).write(w)
		return
	}
	req.RobotID = strings.TrimSpace(req.RobotID)
	req.CallbackURL = strings.TrimSpace(req.CallbackURL)
	if req.RobotID == "" || req.RobotID == adminScopeRobotID {
		(&adminError{http.StatusBadRequest, "INVALID_ROBOT", "robotId 必填且不得为管理面保留名 admin"}).write(w)
		return
	}
	if _, known := adminCallbackTypeNames[req.Type]; !known {
		(&adminError{http.StatusBadRequest, "INVALID_TYPE", "回调 type 不在枚举 0/1/5/6/11"}).write(w)
		return
	}
	u, err := url.Parse(req.CallbackURL)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		(&adminError{http.StatusBadRequest, "INVALID_URL", "callBackUrl 须为合法 http(s) URL"}).write(w)
		return
	}
	if !s.allowNonLoopbackCallbacks && !isLoopbackURL(u) {
		(&adminError{http.StatusForbidden, "NOT_LOOPBACK",
			"默认禁外网：回调 URL 仅允许 loopback 接收器（SR-09）；外网须装配侧 AllowNonLoopbackCallbacks 放行并强制 TLS（SR-01）"}).write(w)
		return
	}
	ctx := r.Context()
	if !s.probeCallback(ctx, u) {
		(&adminError{http.StatusBadRequest, "PROBE_FAILED",
			"回调地址校验未通过（目标接口须以 200 + application/json 应答，3s 超时）"}).write(w)
		return
	}
	// Probe performs network I/O; recheck authority and PUT existence in the
	// writer transaction that commits both mutation and audit.
	if _, err := s.db.MutateAuthorizedAdminCallback(ctx, auth.TokenHash, op, req.RobotID, req.Type, req.CallbackURL, s.now().UTC()); err != nil {
		s.writeAdminMutationError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"robotId": req.RobotID, "type": req.Type, "callbackUrl": req.CallbackURL, "op": op})
}

func (s *Server) handleCallbacksDelete(w http.ResponseWriter, r *http.Request) {
	auth := s.requireAdmin(w, r)
	if auth == nil {
		return
	}
	q := r.URL.Query()
	robotID := strings.TrimSpace(q.Get("robotId"))
	typStr := strings.TrimSpace(q.Get("type"))
	if robotID == "" || typStr == "" {
		(&adminError{http.StatusBadRequest, "INVALID_QUERY", "须带 ?robotId=&type="}).write(w)
		return
	}
	typ, err := strconv.Atoi(typStr)
	if err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_TYPE", "type 须为整数"}).write(w)
		return
	}
	ctx := r.Context()
	deleted, err := s.db.MutateAuthorizedAdminCallback(ctx, auth.TokenHash, "delete", robotID, typ, "", s.now().UTC())
	if err != nil {
		s.writeAdminMutationError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"robotId": robotID, "type": typ, "deleted": deleted})
}

// handleCallbackTest POST /api/v1/admin/callbacks/test（探测回调地址可用性；
// 不落库）。校验口径与绑定一致：200 + application/json，3s 超时。
func (s *Server) handleCallbackTest(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	var req struct {
		CallbackURL string `json:"callBackUrl"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil || strings.TrimSpace(req.CallbackURL) == "" {
		(&adminError{http.StatusBadRequest, "INVALID_BODY", "请求体须为 JSON 对象 {callBackUrl}"}).write(w)
		return
	}
	u, err := url.Parse(strings.TrimSpace(req.CallbackURL))
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		(&adminError{http.StatusBadRequest, "INVALID_URL", "callBackUrl 须为合法 http(s) URL"}).write(w)
		return
	}
	if !s.allowNonLoopbackCallbacks && !isLoopbackURL(u) {
		(&adminError{http.StatusForbidden, "NOT_LOOPBACK", "默认禁外网：仅允许探测 loopback 接收器（SR-09）"}).write(w)
		return
	}
	ok := s.probeCallback(r.Context(), u)
	writeJSON(w, http.StatusOK, map[string]any{"url": u.String(), "reachable": ok,
		"message": map[bool]string{true: "目标以 200 + application/json 应答（可绑定）", false: "目标未以 200 + application/json 应答（3s 超时或格式不符）"}[ok]})
}

// handleCallbackLogs GET /api/v1/admin/callbacks/logs（outbox 投递日志：成功/
// 失败/重试次数；?status=pending|delivered|dead 过滤、?commandId= 精确过滤，
// 可组合，分页）。
func (s *Server) handleCallbackLogs(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	ctx := r.Context()
	limit := pageLimit(r, 100, 500)
	offset := pageOffset(r)
	// http_status：最近一次投递的 HTTP 响应码（outbox.http_status，迁移 v4）；
	// NULL（传输错误/未投递/skipped）→ JSON null——区分「无响应」与状态码 0。
	query := `SELECT id, COALESCE(command_id,''), kind, status, attempts, COALESCE(last_error,''), next_attempt, created_at, updated_at, http_status FROM outbox`
	var conds []string
	var args []any
	if st := strings.TrimSpace(r.URL.Query().Get("status")); st != "" {
		switch st {
		case "pending", "delivered", "dead":
			conds = append(conds, `status = ?`)
			args = append(args, st)
		default:
			(&adminError{http.StatusBadRequest, "INVALID_STATUS", "status 须为 pending|delivered|dead"}).write(w)
			return
		}
	}
	// commandId 精确匹配（W4 缺口 B2）：按指令排查回调投递史；空参 = 不过滤
	//（与 status 同规则，不把「无指令行」误当过滤条件）。command_id 可为
	// NULL（非指令回调），COALESCE 口径下空串不等于任何真实 commandId。
	if cid := r.URL.Query().Get("commandId"); cid != "" {
		conds = append(conds, `command_id = ?`)
		args = append(args, cid)
	}
	if len(conds) > 0 {
		query += ` WHERE ` + strings.Join(conds, ` AND `)
	}
	query += ` ORDER BY updated_at DESC, id DESC LIMIT ? OFFSET ?`
	args = append(args, limit, offset)
	rows, err := s.db.QueryDump(ctx, query, args...)
	if err != nil {
		s.storeError(w, err)
		return
	}
	items := make([]map[string]any, 0, len(rows))
	for _, row := range rows {
		item := map[string]any{
			"id": atoiDefault(row[0]), "commandId": row[1], "kind": row[2], "status": row[3],
			"attempts": atoiDefault(row[4]), "lastError": row[5],
			"nextAttemptMs": atoiDefault(row[6]), "createdAtMs": atoiDefault(row[7]), "updatedAtMs": atoiDefault(row[8]),
		}
		if hs, err := strconv.Atoi(row[9]); err == nil {
			item["httpStatus"] = hs
		} else {
			item["httpStatus"] = nil // NULL → JSON null（区分「无响应」与 0）
		}
		items = append(items, item)
	}
	writeJSON(w, http.StatusOK, map[string]any{"logs": items, "count": len(items), "limit": limit, "offset": offset})
}

// isLoopbackURL 判定 loopback 接收器（localhost 或回环 IP）。
func isLoopbackURL(u *url.URL) bool {
	host := u.Hostname()
	if host == "localhost" {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

// callbackProbeClient 探测客户端（3s 超时；禁跟随重定向——REV-SRV-01/SR-09：
// loopback 目标 30x 跳外网时跟随会误判「校验通过」；禁随后 30x 非 200 即失败，
// 与 api 包 callbackProbeClient 同纪律）。
var callbackProbeClient = &http.Client{
	Timeout: 3 * time.Second,
	CheckRedirect: func(req *http.Request, via []*http.Request) error {
		return http.ErrUseLastResponse
	},
}

// probeCallback 探测目标接口（GET，3s 超时，须 200 + application/json）。
func (s *Server) probeCallback(ctx context.Context, u *url.URL) bool {
	cctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(cctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return false
	}
	resp, err := callbackProbeClient.Do(req)
	if err != nil {
		return false
	}
	defer func() { _ = resp.Body.Close() }()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<10))
	ct := resp.Header.Get("Content-Type")
	return resp.StatusCode == http.StatusOK && strings.HasPrefix(ct, "application/json")
}

// ---- ⑤ 日志查询 ----

// handleExecutionLogs GET /api/v1/admin/logs/executions（指令执行日志时间线：
// command_events 全局流，含 E01→E18 边轨迹；?commandId= 定位单条，?target= 过滤）。
func (s *Server) handleExecutionLogs(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	ctx := r.Context()
	limit := pageLimit(r, 100, 500)
	offset := pageOffset(r)
	query := `
SELECT e.id, e.command_id, COALESCE(c.target,''), COALESCE(c.command_type,0), c.risk_class,
e.edge_id, e.from_state, e.to_state, e.event, e.detail, e.at
FROM command_events e LEFT JOIN commands c ON c.command_id = e.command_id`
	var conds []string
	var args []any
	if cid := strings.TrimSpace(r.URL.Query().Get("commandId")); cid != "" {
		conds = append(conds, "e.command_id = ?")
		args = append(args, cid)
	}
	if tg := strings.TrimSpace(r.URL.Query().Get("target")); tg != "" {
		conds = append(conds, "c.target = ?")
		args = append(args, tg)
	}
	if len(conds) > 0 {
		query += ` WHERE ` + strings.Join(conds, " AND ")
	}
	query += ` ORDER BY e.id DESC LIMIT ? OFFSET ?`
	args = append(args, limit, offset)
	rows, err := s.db.QueryDump(ctx, query, args...)
	if err != nil {
		s.storeError(w, err)
		return
	}
	items := make([]map[string]any, 0, len(rows))
	for _, row := range rows {
		items = append(items, map[string]any{
			"id": atoiDefault(row[0]), "commandId": row[1], "target": row[2], "type": atoiDefault(row[3]),
			"riskClass": row[4], "edge": row[5], "fromState": row[6], "toState": row[7],
			"event": row[8], "detail": row[9], "atMs": atoiDefault(row[10]),
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{"events": items, "count": len(items), "limit": limit, "offset": offset})
}

// handleAuditLogs GET /api/v1/admin/logs/audit（系统审计日志：谁在什么时候做了
// 什么——kind/subject/detail；?kind= 过滤，分页）。
func (s *Server) handleAuditLogs(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	ctx := r.Context()
	limit := pageLimit(r, 100, 500)
	offset := pageOffset(r)
	query := `SELECT id, kind, subject, detail, at FROM audit_log`
	var args []any
	if kind := strings.TrimSpace(r.URL.Query().Get("kind")); kind != "" {
		query += ` WHERE kind = ?`
		args = append(args, kind)
	}
	query += ` ORDER BY id DESC LIMIT ? OFFSET ?`
	args = append(args, limit, offset)
	rows, err := s.db.QueryDump(ctx, query, args...)
	if err != nil {
		s.storeError(w, err)
		return
	}
	items := make([]map[string]any, 0, len(rows))
	for _, row := range rows {
		items = append(items, map[string]any{
			"id": atoiDefault(row[0]), "kind": row[1], "subject": row[2], "detail": row[3], "atMs": atoiDefault(row[4]),
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{"entries": items, "count": len(items), "limit": limit, "offset": offset})
}

// ---- ⑤b 审计导出 ----

// auditExportPage 为审计导出的翻页批大小（keyset 翻页逐批查询 + 逐批 flush，
// 内存占用 O(批) 而非 O(全量)；全量上限由 limit 参数约束 ≤10000）。
const auditExportPage = 500

// auditExportMax 为审计导出行数上限（?limit= 参数 1..10000）。
const auditExportMax = 10000

// handleAuditExport GET /api/v1/admin/audit/export?format=jsonl|csv&limit=N
// 审计日志全量导出（admin scope；审计导出车道，2026-11-05）：
//   - format=jsonl（缺省回落 jsonl）：每行一个 JSON 对象 {id,kind,subject,detail,atMs}
//     （与 handleAuditLogs 投影字段同名，便于消费方复用）；Content-Type
//     application/x-ndjson；
//   - format=csv：首行表头 id,kind,subject,detail,atMs + RFC4180 引用转义；
//   - 分页流式：keyset（WHERE id > last ORDER BY id LIMIT 500）翻页，逐批
//     Flush——稳定无漂移（offset 翻页在并发写入下会漏/重），内存 O(批)；
//   - limit 截断导出总量（1..10000，越界 400）；
//   - 无审计行 → 200 空流（csv 不写表头，与「空流」语义一致）；
//   - Content-Disposition: attachment; filename="audit-export-<UTC 时间戳>.<ext>"；
//   - 响应头已发出后查询失败：无法改写状态码——记服务端日志后中止（部分导出，
//     客户端以截断可见；sqlite 只读查询失败面极窄）。
func (s *Server) handleAuditExport(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	format := r.URL.Query().Get("format")
	if format == "" {
		format = "jsonl" // 缺省回落 jsonl
	}
	if format != "jsonl" && format != "csv" {
		(&adminError{http.StatusBadRequest, "INVALID_FORMAT", "format 须为 jsonl|csv"}).write(w)
		return
	}
	limit := auditExportMax
	if v := strings.TrimSpace(r.URL.Query().Get("limit")); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > auditExportMax {
			(&adminError{http.StatusBadRequest, "INVALID_LIMIT",
				fmt.Sprintf("limit 须为 1..%d 整数", auditExportMax)}).write(w)
			return
		}
		limit = n
	}
	// 响应头先落（错误路径已放行的查询失败无法回收——见函数注）。
	if format == "csv" {
		w.Header().Set("Content-Type", "text/csv; charset=utf-8")
	} else {
		w.Header().Set("Content-Type", "application/x-ndjson")
	}
	w.Header().Set("Content-Disposition", fmt.Sprintf(
		`attachment; filename="audit-export-%s.%s"`, s.now().UTC().Format("20060102T150405Z"), format))

	var cw *csv.Writer
	if format == "csv" {
		cw = csv.NewWriter(w)
	}
	flusher, _ := w.(http.Flusher)
	exported := 0
	lastID := int64(0)
	headerWritten := false
	writeRow := func(row []string) {
		if format == "csv" {
			if !headerWritten {
				_ = cw.Write([]string{"id", "kind", "subject", "detail", "atMs"})
				headerWritten = true
			}
			_ = cw.Write(row)
			return
		}
		id, _ := strconv.ParseInt(row[0], 10, 64)
		at, _ := strconv.ParseInt(row[4], 10, 64)
		line, err := json.Marshal(map[string]any{
			"id": id, "kind": row[1], "subject": row[2], "detail": row[3], "atMs": at,
		})
		if err != nil {
			return // Marshal 字符串字段不失败（防御性：坏行跳过不阻断全流）
		}
		_, _ = w.Write(append(line, '\n'))
	}
	for exported < limit && r.Context().Err() == nil {
		page := auditExportPage
		if remain := limit - exported; remain < page {
			page = remain
		}
		rows, err := s.db.QueryDump(r.Context(),
			`SELECT id, kind, subject, detail, at FROM audit_log WHERE id > ? ORDER BY id LIMIT ?`, lastID, page)
		if err != nil {
			s.log.Printf("admin: 审计导出查询失败（已导出 %d 行后中止）: %v", exported, err)
			break
		}
		if len(rows) == 0 {
			break
		}
		for _, row := range rows {
			writeRow(row)
			if id, err := strconv.ParseInt(row[0], 10, 64); err == nil {
				lastID = id
			}
			exported++
		}
		if cw != nil {
			cw.Flush() // csv 缓冲先落（再推 http 层）
		}
		if flusher != nil {
			flusher.Flush() // 逐批推流（客户端实时可见）
		}
		if len(rows) < page {
			break // 尾页
		}
	}
	if cw != nil {
		cw.Flush()
	}
}

// ---- ⑥ 设置 ----

// handleSettings GET /api/v1/admin/settings：机器人配置汇总（guard 限流/白名单
// 策略、熔断状态、加密开关、令牌概览计数）。熔断参数为进程内配置且 scheduler
// 未导出读回/写入口——此处展示默认值并如实标注（参数调整 dodDeferred）。
func (s *Server) handleSettings(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	s.breakerSettingsMu.Lock()
	defer s.breakerSettingsMu.Unlock()
	if s.breakerSettingsUncertain {
		(&adminError{503, "BREAKER_SETTINGS_UNCERTAIN", "持久状态未能确认，请恢复配置后重试"}).write(w)
		return
	}
	ctx := r.Context()
	// guard：持久化管理面值（source=persisted）或管线默认（source=default）。
	guard := map[string]any{
		"l1WindowSeconds":      60,
		"l1MaxPerTx":           10,
		"whitelistDefaultDeny": false,
		"source":               "default",
	}

	raw, found, readErr := s.settingGet(ctx, settingsKeyGuard)
	if readErr != nil {
		(&adminError{503, "GUARD_SETTINGS_UNAVAILABLE", "安全策略持久配置读取失败"}).write(w)
		return
	}
	if found {
		var g scheduler.GuardConfig
		if json.Unmarshal([]byte(raw), &g) != nil || g.L1Window < time.Second || g.L1Window > time.Hour || g.L1MaxPerTx < 1 || g.L1MaxPerTx > 1000 {
			(&adminError{503, "GUARD_SETTINGS_UNAVAILABLE", "安全策略持久配置无效"}).write(w)
			return
		}
		guard = map[string]any{"l1WindowSeconds": int(g.L1Window.Seconds()), "l1MaxPerTx": g.L1MaxPerTx, "whitelistDefaultDeny": g.WhitelistDefaultDeny, "source": "persisted"}
	}
	guard["configState"] = s.configStateBlock(ctx, "guard")

	// S5：参数为实时值读回（进程内持久经 admin_settings 重放，重启后恢复调整值）。
	live := s.pipeline.Breaker().Config()
	_, breakerPersisted, _ := s.settingGet(ctx, settingsKeyBreaker)
	breaker := map[string]any{
		"state":           string(s.pipeline.Breaker().State()),
		"windowSeconds":   int(live.Window.Seconds()),
		"minSamples":      live.MinSamples,
		"threshold":       live.Threshold,
		"cooldownSeconds": int(live.Cooldown.Seconds()),
		"closeSamples":    live.CloseSamples,
		"source":          map[bool]string{true: "persisted", false: "default"}[breakerPersisted],
		"note":            "状态为进程内实时值（重启回 closed）；参数实时读回，PUT settings/breaker 调整并持久化（启动重放）",
	}
	encEnabled, encErr := s.db.EncryptionRequired(ctx)
	if encErr != nil {
		s.storeError(w, encErr)
		return
	}
	encryption := map[string]any{
		"enabled":  encEnabled,
		"enforced": encEnabled,
		"note":     "开启后网关要求 v2 AES-GCM 能力并拒绝明文业务帧；v1 与低能力会话不得继续业务。关闭保留能力协商；不关闭 TLS/HMAC。已在途帧不可撤回。",
	}
	encryption["configState"] = s.configStateBlock(ctx, "encryption")
	// 事件回调开关（T3.5）：api/events.go 分发内核逐事件只读同源 KV，改即生效。
	pushEvent, pushImage, evSource := s.eventCallbackSwitches(ctx)
	eventCallbacks := map[string]any{
		"pushEventCallback": pushEvent, "pushImage": pushImage, "source": evSource,
		"note": "事件类回调开关（T3.5）：pushEventCallback 总门（101 被拉群/102 群名更新/103 群解散/104 被踢/105 好友通过 + 511/512/513/515 查询推送，默认开）；pushImage 图片 fileBase64 回调独立门（默认关）。改即生效（分发内核逐事件读 KV）",
	}
	eventCallbacks["configState"] = s.configStateBlock(ctx, "event_callbacks")
	// M3-4 设备域试点（WAVE5-T2a）：设备域三态块投影（additive——设置页设备域
	// 徽标数据面，UI=T2b）。仅列 config_state 已有设备域行（保存过期望值的设备）；
	// runtimeWindow = KV 期望值（desired 语义，非设备实况——实况以三态版本为准）。
	deviceConfigs := []map[string]any{}
	if domains, derr := s.db.DeviceConfigDomains(ctx); derr == nil {
		for _, domain := range domains {
			entry := map[string]any{"domain": domain, "configState": s.configStateBlock(ctx, domain)}
			if deviceID, _, ok := deviceConfigDomainParts(domain); ok {
				entry["deviceId"] = deviceID
			}
			if raw, found, verr := s.settingGet(ctx, domain); verr == nil && found {
				var vv map[string]any
				if json.Unmarshal([]byte(raw), &vv) == nil {
					entry["runtimeWindow"] = vv
				}
			}
			deviceConfigs = append(deviceConfigs, entry)
		}
	}
	tokens := map[string]any{}
	if rows, err := s.db.QueryDump(ctx, `SELECT COUNT(*) FROM api_tokens WHERE status='active'`); err == nil && len(rows) == 1 {
		tokens["activeTokens"] = atoiDefault(rows[0][0])
	}
	if rows, err := s.db.QueryDump(ctx, `SELECT COUNT(*) FROM recipient_whitelist`); err == nil && len(rows) == 1 {
		tokens["whitelistEntries"] = atoiDefault(rows[0][0])
	}
	writeJSON(w, http.StatusOK, map[string]any{"guard": guard, "breaker": breaker, "encryption": encryption, "eventCallbacks": eventCallbacks, "deviceConfigs": deviceConfigs, "counts": tokens})
}

// handleGuardSettings PUT /api/v1/admin/settings/guard（限流/白名单策略：实时
// 应用 pipeline.SetGuardConfig + 持久化 admin_settings + 审计；启动重放经
// ApplyPersistedSettings）。
func (s *Server) handleGuardSettings(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	var req struct {
		L1WindowSeconds      int  `json:"l1WindowSeconds"`
		L1MaxPerTx           int  `json:"l1MaxPerTx"`
		WhitelistDefaultDeny bool `json:"whitelistDefaultDeny"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY", "请求体须为 {l1WindowSeconds, l1MaxPerTx, whitelistDefaultDeny}"}).write(w)
		return
	}
	if req.L1WindowSeconds < 1 || req.L1WindowSeconds > 3600 || req.L1MaxPerTx < 1 || req.L1MaxPerTx > 1000 {
		(&adminError{http.StatusBadRequest, "INVALID_RANGE", "l1WindowSeconds 1..3600；l1MaxPerTx 1..1000"}).write(w)
		return
	}
	cfg := scheduler.GuardConfig{
		L1Window:             time.Duration(req.L1WindowSeconds) * time.Second,
		L1MaxPerTx:           req.L1MaxPerTx,
		WhitelistDefaultDeny: req.WhitelistDefaultDeny,
	}
	s.breakerSettingsMu.Lock()
	defer s.breakerSettingsMu.Unlock()
	if s.breakerSettingsUncertain {
		(&adminError{http.StatusServiceUnavailable, "SETTINGS_UNCERTAIN", "设置提交待确认，请先重载持久设置"}).write(w)
		return
	}
	raw, _ := json.Marshal(cfg)
	ctx := r.Context()
	if err := s.persistSettingWithAudit(ctx, settingsKeyGuard, string(raw), "admin_settings_guard", string(raw)); err != nil {
		s.storeError(w, err)
		return
	}
	s.pipeline.SetGuardConfig(cfg)
	writeJSON(w, http.StatusOK, map[string]any{"applied": true, "guard": map[string]any{
		"l1WindowSeconds": req.L1WindowSeconds, "l1MaxPerTx": req.L1MaxPerTx,
		"whitelistDefaultDeny": req.WhitelistDefaultDeny, "source": "persisted",
	}, "configState": s.configStateBlock(ctx, "guard")})
}

// handleBreakerSettings PUT /api/v1/admin/settings/breaker（S5：熔断参数调整——
// 校验 → 同事务持久化 admin_settings + 审计 → 发布实时 SetConfig；启动重放见
// ApplyPersistedSettings。参数为进程内实时值，状态机样本/状态不随调参重置）。
func (s *Server) handleBreakerSettings(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	var req struct {
		WindowSeconds   int     `json:"windowSeconds"`
		MinSamples      int     `json:"minSamples"`
		Threshold       float64 `json:"threshold"`
		CooldownSeconds int     `json:"cooldownSeconds"`
		CloseSamples    int     `json:"closeSamples"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		(&adminError{http.StatusBadRequest, "BAD_JSON", err.Error()}).write(w)
		return
	}
	// 校验（非法组合整体拒绝，不半应用）：窗口 10s~1h；样本 1~1000；
	// 阈值 (0,1]；冷却 5s~1h；闭合样本 1~100。
	if req.WindowSeconds < 10 || req.WindowSeconds > 3600 ||
		req.MinSamples < 1 || req.MinSamples > 1000 ||
		req.Threshold <= 0 || req.Threshold > 1 ||
		req.CooldownSeconds < 5 || req.CooldownSeconds > 3600 ||
		req.CloseSamples < 1 || req.CloseSamples > 100 {
		(&adminError{http.StatusBadRequest, "BREAKER_INVALID",
			"熔断参数越界（windowSeconds 10~3600 / minSamples 1~1000 / threshold (0,1] / cooldownSeconds 5~3600 / closeSamples 1~100）"}).write(w)
		return
	}
	cfg := scheduler.BreakerConfig{
		Window:       time.Duration(req.WindowSeconds) * time.Second,
		MinSamples:   req.MinSamples,
		Threshold:    req.Threshold,
		Cooldown:     time.Duration(req.CooldownSeconds) * time.Second,
		CloseSamples: req.CloseSamples,
	}
	s.breakerSettingsMu.Lock()
	defer s.breakerSettingsMu.Unlock()
	if s.breakerSettingsUncertain {
		(&adminError{503, "BREAKER_SETTINGS_UNCERTAIN", "持久状态未能确认，请恢复配置后重试"}).write(w)
		return
	}
	raw, _ := json.Marshal(cfg)
	ctx := r.Context()
	tx, err := s.db.Tx(ctx)
	if err != nil {
		s.storeError(w, err)
		return
	}
	defer tx.Rollback()
	now := s.now().UTC()
	if _, err = tx.ExecContext(ctx, `INSERT INTO admin_settings(key,value,updated_ms) VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_ms=excluded.updated_ms`, settingsKeyBreaker, string(raw), now.UnixMilli()); err != nil {
		s.storeError(w, err)
		return
	}
	if err = s.db.InsertAudit(ctx, tx, "admin_settings_breaker", "", string(raw), now); err != nil {
		s.storeError(w, err)
		return
	}
	if err = tx.Commit(); err != nil {
		s.breakerSettingsUncertain = true
		s.storeError(w, err)
		return
	}
	s.pipeline.Breaker().SetConfig(cfg)
	writeJSON(w, http.StatusOK, map[string]any{"applied": true, "breaker": map[string]any{
		"windowSeconds": req.WindowSeconds, "minSamples": req.MinSamples, "threshold": req.Threshold,
		"cooldownSeconds": req.CooldownSeconds, "closeSamples": req.CloseSamples, "source": "persisted",
	}})
}

// handleEncryptionSettings PUT /api/v1/admin/settings/encryption（FR-43 开关；
// 持久化 + 审计。强制执行边界见 handleSettings 注释，如实不夸大）。
func (s *Server) handleEncryptionSettings(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	var req struct {
		Enabled *bool `json:"enabled"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil || req.Enabled == nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY", "请求体须为 {enabled: true|false}"}).write(w)
		return
	}
	value := "0"
	if *req.Enabled {
		value = "1"
	}
	s.breakerSettingsMu.Lock()
	defer s.breakerSettingsMu.Unlock()
	if s.breakerSettingsUncertain {
		(&adminError{http.StatusServiceUnavailable, "SETTINGS_UNCERTAIN", "设置提交待确认，请先重载持久设置"}).write(w)
		return
	}
	ctx := r.Context()
	if err := s.persistSettingWithAudit(ctx, settingsKeyEncryption, value, "admin_settings_encryption", "encryption_required="+value); err != nil {
		s.storeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"enabled": *req.Enabled, "enforced": *req.Enabled,
		"configState": s.configStateBlock(ctx, "encryption")})
}

// ---- ⑦ 事件回调开关（T3.5，W-M6；契约 local-private/parity/b3/events.md） ----

// adminEventCallbackSwitches 为开关 KV 值的本包镜像结构（与 api/events.go
// EventCallbackConfig 同字段同名 JSON 键——单一事实源为 admin_settings KV 行，
// 结构两侧镜像不互 import，同 openapi_callbacks DDL 镜像先例）。
type adminEventCallbackSwitches struct {
	PushEventCallback bool `json:"pushEventCallback"` // 总门：101~105 + 511~515（缺省 true，e2/a.java:209）
	PushImage         bool `json:"pushImage"`         // 图片回调独立门（缺省 false，doc-861677）
}

// eventCallbackSwitches shares the producer boundary: missing key=legacy default;
// read failures/corrupt storage=disabled and unavailable, never a silent enable.
func (s *Server) eventCallbackSwitches(ctx context.Context) (pushEvent, pushImage bool, source string) {
	pushEvent, pushImage, source = true, false, "default"
	raw, ok, err := s.settingGet(ctx, settingsKeyEventCallbacks)
	if err != nil {
		return false, false, "unavailable"
	}
	if !ok {
		return
	}
	var cfg adminEventCallbackSwitches
	if json.Unmarshal([]byte(raw), &cfg) != nil {
		return false, false, "unavailable"
	}
	return cfg.PushEventCallback, cfg.PushImage, "persisted"
}

// handleEventCallbackSettings PUT /api/v1/admin/settings/event-callbacks（T3.5
// 开关面：六类被动事件 101~105 + 查询推送 511~515 总门 pushEventCallback（缺省
// 开，e2/a.java:209）与图片 fileBase64 回调独立门 pushImage（缺省关，doc-861677）。
// 指针字段=仅更新提供项；持久化 admin_settings（api 分发内核只读同源）+ 审计）。
func (s *Server) handleEventCallbackSettings(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	var req struct {
		PushEventCallback *bool `json:"pushEventCallback"`
		PushImage         *bool `json:"pushImage"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY", "请求体须为 {pushEventCallback?: bool, pushImage?: bool}"}).write(w)
		return
	}
	if s.queryRetention != nil {
		s.saveQueryRetentionEventSwitches(w, r, req.PushEventCallback, req.PushImage)
		return
	}
	s.breakerSettingsMu.Lock()
	defer s.breakerSettingsMu.Unlock()
	if s.breakerSettingsUncertain {
		(&adminError{http.StatusServiceUnavailable, "SETTINGS_UNCERTAIN", "设置提交待确认，请先重载持久设置"}).write(w)
		return
	}
	ctx := r.Context()
	pushEvent, pushImage, source := s.eventCallbackSwitches(ctx)
	if source == "unavailable" && (req.PushEventCallback == nil || req.PushImage == nil) {
		(&adminError{503, "CALLBACK_SETTINGS_UNAVAILABLE", "当前回调设置不可读，须修复或明确提交全部设置"}).write(w)
		return
	}
	if req.PushEventCallback != nil {
		pushEvent = *req.PushEventCallback
	}
	if req.PushImage != nil {
		pushImage = *req.PushImage
	}
	raw, err := json.Marshal(adminEventCallbackSwitches{PushEventCallback: pushEvent, PushImage: pushImage})
	if err != nil {
		s.storeError(w, err)
		return
	}
	if err := s.persistSettingWithAudit(ctx, settingsKeyEventCallbacks, string(raw), "admin_settings_event_callbacks", string(raw)); err != nil {
		s.storeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"pushEventCallback": pushEvent, "pushImage": pushImage, "source": "persisted",
		"configState": s.configStateBlock(ctx, "event_callbacks")})
}

// handleBreakerReset POST /api/v1/admin/breaker/reset（人工复位熔断为 closed；
// 复位留审计——与自动翻开/闭合事件同为 SR-12 审计面）。
func (s *Server) handleBreakerReset(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	changed := s.pipeline.Breaker().Reset()
	_ = s.db.InsertAudit(r.Context(), nil, "admin_breaker_reset", "",
		fmt.Sprintf("人工复位熔断（changed=%v：非 closed 态复位生效）", changed), s.now().UTC())
	writeJSON(w, http.StatusOK, map[string]any{"state": string(s.pipeline.Breaker().State()), "changed": changed})
}

// handleRiskQuery GET /api/v1/admin/risk/{type}（实时分级查询——单一事实源
// scheduler.ClassifyRisk，未登记类型 L2 fail-closed）。
func (s *Server) handleRiskQuery(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	typ, err := strconv.Atoi(r.PathValue("type"))
	if err != nil || typ < 1 || typ > 99999 {
		(&adminError{http.StatusBadRequest, "INVALID_TYPE", "type 须为 1..99999 整数（提交面另行受 11..999 约束）"}).write(w)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"type": typ, "riskClass": scheduler.ClassifyRisk(typ)})
}

// handleWhitelist 白名单管理（L1 接收人白名单，FR-53；scheduler 导出面直通）。
func (s *Server) handleWhitelist(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	ctx := r.Context()
	switch r.Method {
	case http.MethodGet:
		target := strings.TrimSpace(r.URL.Query().Get("target"))
		if target == "" {
			(&adminError{http.StatusBadRequest, "INVALID_TARGET", "须带 ?target="}).write(w)
			return
		}
		list, err := s.pipeline.WhitelistFor(ctx, target)
		if err != nil {
			s.storeError(w, err)
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"target": target, "recipients": list, "count": len(list)})
	case http.MethodPost:
		var req struct {
			Target    string `json:"target"`
			Recipient string `json:"recipient"`
			AddedBy   string `json:"addedBy"`
		}
		dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4<<10))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&req); err != nil {
			(&adminError{http.StatusBadRequest, "INVALID_BODY", "请求体须为 {target, recipient, addedBy}"}).write(w)
			return
		}
		req.Target, req.Recipient = strings.TrimSpace(req.Target), strings.TrimSpace(req.Recipient)
		if req.Target == "" || req.Recipient == "" || len(req.Recipient) > 128 {
			(&adminError{http.StatusBadRequest, "INVALID_INPUT", "target/recipient 必填，recipient ≤128 字符"}).write(w)
			return
		}
		if req.AddedBy == "" {
			req.AddedBy = "admin"
		}
		if err := s.pipeline.AddWhitelist(ctx, req.Target, req.Recipient, req.AddedBy); err != nil {
			s.storeError(w, err)
			return
		}
		_ = s.db.InsertAudit(ctx, nil, "admin_whitelist_add", req.Target,
			"recipient="+req.Recipient+" by="+req.AddedBy, s.now().UTC())
		writeJSON(w, http.StatusCreated, map[string]any{"target": req.Target, "recipient": req.Recipient})
	case http.MethodDelete:
		target := strings.TrimSpace(r.URL.Query().Get("target"))
		recipient := strings.TrimSpace(r.URL.Query().Get("recipient"))
		if target == "" || recipient == "" {
			(&adminError{http.StatusBadRequest, "INVALID_QUERY", "须带 ?target=&recipient="}).write(w)
			return
		}
		if err := s.pipeline.RemoveWhitelist(ctx, target, recipient); err != nil {
			s.storeError(w, err)
			return
		}
		_ = s.db.InsertAudit(ctx, nil, "admin_whitelist_remove", target, "recipient="+recipient, s.now().UTC())
		writeJSON(w, http.StatusOK, map[string]any{"target": target, "recipient": recipient, "removed": true})
	default:
		w.Header().Set("Allow", "GET, POST, DELETE")
		(&adminError{http.StatusMethodNotAllowed, "METHOD", "仅 GET/POST/DELETE"}).write(w)
	}
}

// handleTokensList GET /api/v1/admin/tokens（全部令牌只读投影：hash 前 8 位 +
// scope（admin 保留名 → 管理面）/租户/状态/时间；原始值不可再生，永不出现在
// 响应）。签发/吊销走既有 /robots/{robotId}/openapi-tokens 与 IssueAdminToken；
// 轮换走 M3-3 POST /tokens/{tokenHashPrefix}/rotate。鉴权 = requireReadonly
// （M3-3：admin 与 readonly 令牌均放行——本端点即 readonly 面冻结白名单首项）。
// M3-3 投影扩展：rotatedFrom（轮换链前驱，空=非轮换乘品）+ valid（有效态 =
// active 且未过期）。
func (s *Server) handleTokensList(w http.ResponseWriter, r *http.Request) {
	if s.requireReadonly(w, r) == nil {
		return
	}
	rows, err := s.db.QueryDump(r.Context(), `
SELECT substr(token_hash,1,8), robot_id, tenant, status, created_ms, COALESCE(last_used_ms,0), COALESCE(scope,'robot'), COALESCE(expires_ms,0), COALESCE(rotated_from,'')
FROM api_tokens ORDER BY created_ms DESC LIMIT 500`)
	if err != nil {
		s.storeError(w, err)
		return
	}
	nowMs := int(s.now().UTC().UnixMilli())
	items := make([]map[string]any, 0, len(rows))
	for _, row := range rows {
		scope := "robot:" + row[1]
		switch row[1] {
		case adminScopeRobotID:
			scope = "admin（管理面）"
		case approverScopeRobotID:
			scope = "approver（决议面，P0-3）"
		}
		exp := atoiDefault(row[7])
		item := map[string]any{
			"hashPrefix8": row[0], "robotId": row[1], "scope": scope, "tenant": row[2],
			"status": row[3], "createdMs": atoiDefault(row[4]),
			// T3.9（additive）：显式 scope 列 + 过期投影。
			"tokenScope": row[6],
			// M3-3（additive）：有效态（active 且未过期）+ 轮换链前驱。
			"valid": row[3] == "active" && (exp == 0 || exp > nowMs),
		}
		if exp > 0 {
			item["expiresMs"] = exp
		}
		if used := atoiDefault(row[5]); used > 0 {
			item["lastUsedMs"] = used
		}
		if row[8] != "" {
			item["rotatedFrom"] = row[8]
		}
		items = append(items, item)
	}
	writeJSON(w, http.StatusOK, map[string]any{"tokens": items, "count": len(items)})
}

// ---- 分页辅助 ----

// pageLimit 解析 ?limit=（def 默认，max 上限）。
func pageLimit(r *http.Request, def, max int) int {
	if v := strings.TrimSpace(r.URL.Query().Get("limit")); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 1 && n <= max {
			return n
		}
	}
	return def
}

// pageOffset 解析 ?offset=（≥0，非法回落 0）。
func pageOffset(r *http.Request) int {
	if v := strings.TrimSpace(r.URL.Query().Get("offset")); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 0 {
			return n
		}
	}
	return 0
}
