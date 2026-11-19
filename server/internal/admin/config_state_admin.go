// T3.10 配置三态管理面（docs/17-ITERATION-DESIGN.md §4，M1+M2）：设置响应
// 版本块（desired/persisted/runtime + restartRestored/lastAppliedMs，additive）
// 与收敛端点 POST /api/v1/admin/settings/{domain}/reconcile（本地域=重放
// ApplyPersistedSettings 同式应用；幂等键 config-<domain>-<desiredVersion>
// 复用四元组幂等；失败落 config_reconcile_failed 审计并保持 pending，不自动
// 重试——由人再次触发）。
//
// M3-4 设备域试点（WAVE5-T2a，2026-11-14）：runtime_window 试点域开通——
// ①保存面 PUT /api/v1/admin/settings/device/{deviceId}/runtime-window（写
// admin_settings KV device.<id>.runtime_window + desired+1；persisted/runtime
// 不动=等待设备双回报）；②收敛面=下发 601 配置指令（伪版本拒收与双推进见
// gateway/config_ack.go 消费面）。扩域（悬浮窗/跳过过期/重试次数等）逐域立卡，
// 未立卡域维持 400。
package admin

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	sqlitestore "cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// configLocalDomainSet 本地域域集（与 store configLocalDomains 对应的管理面镜像）。
var configLocalDomainSet = map[string]bool{"guard": true, "encryption": true, "event_callbacks": true}

// configStateBlock 三态版本块投影（设置页四态徽标数据面——UI 渲染=M3 卡）。
func (s *Server) configStateBlock(ctx context.Context, domain string) map[string]any {
	block := map[string]any{
		"versions":        map[string]any{"desired": int64(0), "persisted": int64(0), "runtime": int64(0)},
		"runtimeStatus":   "unreportable",
		"restartRestored": false,
	}
	cs, ok, err := s.db.GetConfigState(ctx, domain)
	if err != nil || !ok {
		// 影子表丢/坏可由重放重建（设计不变量）；读取失败不阻断设置页主体，
		// 如实 unreportable（不许显示为已生效）。
		block["note"] = "三态影子行缺失（可由重放重建）；版本按 0/0/0 如实投影"
		return block
	}
	block["versions"] = map[string]any{"desired": cs.DesiredVersion, "persisted": cs.PersistedVersion, "runtime": cs.RuntimeVersion}
	block["runtimeStatus"] = cs.RuntimeStatus
	block["restartRestored"] = cs.RestartRestored
	if cs.LastAppliedMs.Valid {
		block["lastAppliedMs"] = cs.LastAppliedMs.Int64
	}
	if cs.DesiredVersion > cs.PersistedVersion {
		block["state"] = "pending"
	} else if cs.RuntimeVersion == cs.DesiredVersion {
		block["state"] = "applied"
	}
	return block
}

// applyLocalDomain 收敛应用（本地域=按持久化 KV 重放应用；与
// ApplyPersistedSettings 同尺校验——损坏/越界值返回错误，不静默回落）。
func (s *Server) applyLocalDomain(ctx context.Context, domain string) error {
	switch domain {
	case "guard":
		raw, ok, err := s.settingGet(ctx, settingsKeyGuard)
		if err != nil {
			return err
		}
		if !ok {
			return nil // 无持久值=默认态运行，无应用面
		}
		var g scheduler.GuardConfig
		if err := json.Unmarshal([]byte(raw), &g); err != nil {
			return errors.New("guard 配置持久化值损坏: " + err.Error())
		}
		if g.L1Window < time.Second || g.L1Window > time.Hour || g.L1MaxPerTx < 1 || g.L1MaxPerTx > 1000 {
			return errors.New("guard 配置持久化值越界（与启动重放同尺拒绝）")
		}
		s.pipeline.SetGuardConfig(g)
		return nil
	case "encryption":
		// 加密开关由网关逐会话读 KV（实时生效语义）；重放=确认 KV 可读。
		_, err := s.db.EncryptionRequired(ctx)
		return err
	case "event_callbacks":
		// 分发内核逐事件只读同源 KV；重放=确认 KV 可解析。
		raw, ok, err := s.settingGet(ctx, settingsKeyEventCallbacks)
		if err != nil || !ok {
			return err
		}
		var cfg adminEventCallbackSwitches
		if err := json.Unmarshal([]byte(raw), &cfg); err != nil {
			return errors.New("事件回调开关持久化值损坏: " + err.Error())
		}
		return nil
	}
	return errors.New("未知配置域: " + domain)
}

// handleConfigReconcile POST /api/v1/admin/settings/{domain}/reconcile：
// 按当前 desired 重发/重放（本地域）；幂等键 config-<domain>-<desiredVersion>
// （tenant|actor|config.reconcile|key 四元组）——同版本重发命中重放，版本推进
// 后新键。失败：config_reconcile_failed 审计 + 保持 pending + 409，不自动重试。
// 设备域（M3-4 试点 runtime_window）=下发 601 配置指令（下发≠生效：persisted/
// runtime 由设备 configAck/301 双回报推进，docs/17 §4.4——本端点不推进状态）。
func (s *Server) handleConfigReconcile(w http.ResponseWriter, r *http.Request) {
	adminTok := s.requireAdmin(w, r)
	if adminTok == nil {
		return
	}
	domain := r.PathValue("domain")
	if isDeviceConfigDomain(domain) {
		s.handleDeviceConfigReconcile(w, r, adminTok, domain)
		return
	}
	if !configLocalDomainSet[domain] {
		(&adminError{http.StatusBadRequest, "UNKNOWN_CONFIG_DOMAIN",
			"配置域须为 guard|encryption|event_callbacks（本地域）或 device.<id>.runtime_window（M3-4 试点域；其余设备域逐域立卡）"}).write(w)
		return
	}
	// Serialize replay with ordinary setting publication and startup restoration.
	s.breakerSettingsMu.Lock()
	defer s.breakerSettingsMu.Unlock()
	if s.breakerSettingsUncertain {
		(&adminError{http.StatusServiceUnavailable, "SETTINGS_UNCERTAIN", "配置持久化状态待核对，暂不执行收敛"}).write(w)
		return
	}
	ctx := r.Context()
	cs, ok, err := s.db.GetConfigState(ctx, domain)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok {
		if err := s.db.EnsureLocalConfigStateTx(ctx, nil); err != nil {
			s.storeError(w, err)
			return
		}
		if cs, ok, err = s.db.GetConfigState(ctx, domain); err != nil || !ok {
			s.storeError(w, err)
			return
		}
	}
	actor := scopedIdentity("admin-token:", adminTok.TokenHash, "")
	idemKey := "default|" + actor + "|config.reconcile|config-" + domain + "-" + strconv.FormatInt(cs.DesiredVersion, 10)
	paramsHash := sha256Hex(domain + "|" + strconv.FormatInt(cs.DesiredVersion, 10))
	window := time.Duration(s.pipeline.Machine().Policy().Idempotency.WindowHours) * time.Hour
	if have, _, stored, createdAt, hit, gerr := s.db.IdempotencyGet(ctx, nil, idemKey); gerr == nil && hit && s.now().UTC().Sub(createdAt) <= window {
		if have != paramsHash {
			(&adminError{http.StatusConflict, "IDEMPOTENCY_CONFLICT", "同收敛键变参（域/版本指纹不符）"}).write(w)
			return
		}
		var replay map[string]any
		_ = json.Unmarshal([]byte(stored), &replay)
		if replay == nil {
			replay = map[string]any{}
		}
		replay["replay"] = true
		writeJSON(w, http.StatusOK, replay)
		return
	}
	if aerr := s.applyLocalDomain(ctx, domain); aerr != nil {
		// 失败：审计留痕 + 保持 pending（不推进 persisted/runtime，不自动重试）。
		now := s.now().UTC()
		_ = s.db.InsertAudit(ctx, nil, "config_reconcile_failed", domain,
			"applyError="+aerr.Error()+fmtVersions(cs)+"（保持 pending，由人再次触发，不自动重试）", now)
		(&adminError{http.StatusConflict, "CONFIG_RECONCILE_FAILED",
			"收敛失败（" + aerr.Error() + "）：保持 pending 待人工再次触发；版本快照 desired=" +
				strconv.FormatInt(cs.DesiredVersion, 10) + " persisted=" + strconv.FormatInt(cs.PersistedVersion, 10)}).write(w)
		return
	}
	now := s.now().UTC()
	// 收敛成功路径：状态推进 + 幂等键落库同一事务（ReconcileConfigTx 把
	// persisted/runtime 对齐 desired——版本快照可由 desired 直接推导，事务内
	// 不做非事务绑定读回（连接池 MaxOpenConns(1) 自等死锁，见 batches 先例））。
	tx, err := s.db.Tx(ctx)
	if err != nil {
		s.storeError(w, err)
		return
	}
	defer tx.Rollback()
	if err := s.db.ReconcileConfigTx(ctx, tx, domain, now); err != nil {
		s.storeError(w, err)
		return
	}
	body := map[string]any{"domain": domain, "reconciled": true, "replay": false,
		"versions": map[string]any{
			"desired": cs.DesiredVersion, "persisted": cs.DesiredVersion, "runtime": cs.DesiredVersion,
		},
		"runtimeStatus": "applied",
	}
	rawBody, _ := json.Marshal(body)
	if err := s.db.IdempotencyPut(ctx, tx, idemKey, paramsHash, "", string(rawBody), now); err != nil {
		s.storeError(w, err)
		return
	}
	if err := tx.Commit(); err != nil {
		s.storeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, body)
}

func fmtVersions(cs sqlitestore.ConfigState) string {
	return " desired=" + strconv.FormatInt(cs.DesiredVersion, 10) +
		" persisted=" + strconv.FormatInt(cs.PersistedVersion, 10) +
		" runtime=" + strconv.FormatInt(cs.RuntimeVersion, 10)
}

// ---- M3-4 设备域试点（WAVE5-T2a）：runtime_window ----

// 设备域全域键形如 device.<deviceId>.<field-group>；试点仅开通 runtime_window
// （docs/17 §4.8.1 单域试点打穿通道再复制；其余 field-group 逐域立卡）。
const (
	deviceConfigDomainPrefix = "device."
	deviceRuntimeWindowGroup = "runtime_window"
	deviceRuntimeWindowType  = 601
	deviceMinuteMin          = 0
	deviceMinuteMax          = 1439
)

// deviceConfigDomainParts 拆设备域键；ok=false = 非设备域形态。
func deviceConfigDomainParts(domain string) (deviceID, fieldGroup string, ok bool) {
	rest, found := strings.CutPrefix(domain, deviceConfigDomainPrefix)
	if !found {
		return "", "", false
	}
	deviceID, fieldGroup, found = strings.Cut(rest, ".")
	if !found || deviceID == "" || fieldGroup == "" || strings.Contains(fieldGroup, ".") {
		return "", "", false
	}
	return deviceID, fieldGroup, true
}

// isDeviceConfigDomain 报告域键是否为设备域形态（device.<id>.<group>）。
func isDeviceConfigDomain(domain string) bool {
	_, _, ok := deviceConfigDomainParts(domain)
	return ok
}

// handleDeviceRuntimeWindowPut PUT /api/v1/admin/settings/device/{deviceId}/
// runtime-window：保存设备运行时段期望值（写 KV device.<id>.runtime_window +
// desired_version+1 单调推进；persisted/runtime 不动——设备确认/运行态由
// configAck/301 双回报推进）。设备域保存不阻断（无回报能力的老设备 desired
// 照常登记，域恒 unreportable，docs/17 §4.6.4）。
func (s *Server) handleDeviceRuntimeWindowPut(w http.ResponseWriter, r *http.Request) {
	adminTok := s.requireAdmin(w, r)
	if adminTok == nil {
		return
	}
	var req struct {
		Enabled     *bool `json:"enabled"`
		StartMinute *int  `json:"startMinute"`
		EndMinute   *int  `json:"endMinute"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil || req.Enabled == nil || req.StartMinute == nil || req.EndMinute == nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY",
			"请求体须为 {enabled, startMinute, endMinute}（三项全必填；分钟 0..1439 当日分钟数，start>end=跨零点窗）"}).write(w)
		return
	}
	if *req.StartMinute < deviceMinuteMin || *req.StartMinute > deviceMinuteMax ||
		*req.EndMinute < deviceMinuteMin || *req.EndMinute > deviceMinuteMax {
		(&adminError{http.StatusBadRequest, "INVALID_RANGE",
			"startMinute/endMinute 须为 0..1439（当日分钟数；跨零点窗以 start>end 表达）"}).write(w)
		return
	}
	ctx := r.Context()
	deviceID := r.PathValue("deviceId")
	dev, found, err := s.resolveDeviceForTarget(ctx, deviceID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !found || dev.DeviceID == "" {
		(&adminError{http.StatusNotFound, "UNKNOWN_DEVICE", "目标设备不存在（先完成配对）"}).write(w)
		return
	}
	domain := "device." + dev.DeviceID + "." + deviceRuntimeWindowGroup
	value := map[string]any{"enabled": *req.Enabled, "startMinute": *req.StartMinute, "endMinute": *req.EndMinute}
	raw, _ := json.Marshal(value)

	s.breakerSettingsMu.Lock()
	defer s.breakerSettingsMu.Unlock()
	if s.breakerSettingsUncertain {
		(&adminError{http.StatusServiceUnavailable, "SETTINGS_UNCERTAIN", "配置持久化状态待核对，暂不保存"}).write(w)
		return
	}
	tx, txErr := s.db.Tx(ctx)
	if txErr != nil {
		s.storeError(w, txErr)
		return
	}
	defer tx.Rollback()
	now := s.now().UTC()
	if _, err = tx.ExecContext(ctx, `INSERT INTO admin_settings(key,value,updated_ms) VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_ms=excluded.updated_ms`,
		domain, string(raw), now.UnixMilli()); err != nil {
		s.storeError(w, err)
		return
	}
	if err = s.db.BumpDeviceConfigDesiredTx(ctx, tx, domain, now); err != nil {
		s.storeError(w, err)
		return
	}
	if err = s.db.InsertAudit(ctx, tx, "admin_settings_device_runtime_window", dev.DeviceID,
		"domain="+domain+" value="+string(raw)+"（desired+1；persisted/runtime 待设备双回报）", now); err != nil {
		s.storeError(w, err)
		return
	}
	if err = tx.Commit(); err != nil {
		s.storeError(w, err)
		return
	}
	// config_notification 联动（2026-11-19 生产收敛 WF1，docs/10 B3 307 行）：
	// 保存成功后向设备下发一条 307 配置更新通知（载荷忽略——通知即全量重拉），
	// 设备经 GET /api/v2/device-config 拉快照并校验+原子落盘+读回。尽力语义：
	// 通知失败不阻断保存（desired 已持久登记），601 reconcile 仍是人工收敛兜底。
	notifyDispatched, notifyReplay, notifyCommandID, notifyErr := s.notifyDeviceConfigUpdated(r, adminTok, dev, domain)
	writeJSON(w, http.StatusOK, map[string]any{
		"applied": true, "domain": domain, "deviceId": dev.DeviceID,
		"runtimeWindow": value, "configState": s.configStateBlock(ctx, domain),
		"notify": map[string]any{
			"dispatched": notifyDispatched, "replay": notifyReplay,
			"commandId": notifyCommandID, "error": notifyErr,
		},
	})
}

// notifyDeviceConfigUpdated 保存后期望版本通知设备（307；幂等键
// config-notify-<domain>-<desiredVersion>——同版本重存命中管线幂等重放不重投）。
// 返回 <dispatched, replay, commandID, errStr>；任何失败仅审计，不回滚保存。
func (s *Server) notifyDeviceConfigUpdated(r *http.Request, adminTok *sqlitestore.APIToken, dev deviceRow, domain string) (dispatched, replay bool, commandID, errStr string) {
	ctx := r.Context()
	now := s.now().UTC()
	cs, ok, err := s.db.GetConfigState(ctx, domain)
	if err != nil || !ok || cs.DesiredVersion < 1 {
		reason := "config_state read failed"
		if err == nil {
			reason = "no desired version"
		}
		_ = s.db.InsertAudit(ctx, nil, "config_notify_failed", domain, reason, now)
		return false, false, "", reason
	}
	if dev.Status == "paused" {
		_ = s.db.InsertAudit(ctx, nil, "config_notify_skipped", domain,
			"device paused（恢复后由 reconcile 收敛）desired="+strconv.FormatInt(cs.DesiredVersion, 10), now)
		return false, false, "", "device paused"
	}
	// registry/组合装配（X11-P3 同型）：管理面令牌无 owner scope，以目标设备绑定
	// robot 铸一次性短期凭据走真实归属门链，提交返回即吊销。
	var ownerScope *sqlitestore.CommandAdmissionScope
	if s.db.ImmutableRobotOwnershipEnabled() {
		if dev.RobotID == "" {
			_ = s.db.InsertAudit(ctx, nil, "config_notify_skipped", domain,
				"registry 模式设备未绑定 robot（先绑定；由 reconcile 收敛）desired="+strconv.FormatInt(cs.DesiredVersion, 10), now)
			return false, false, "", "robot unbound"
		}
		rawToken, kerr := wire.RandomHex(32)
		if kerr != nil {
			_ = s.db.InsertAudit(ctx, nil, "config_notify_failed", domain, "keygen: "+kerr.Error(), now)
			return false, false, "", kerr.Error()
		}
		forwardHash := sha256Hex(rawToken)
		if ferr := s.db.IssueAdminForwardRobotToken(ctx, adminTok.TokenHash, forwardHash, dev.RobotID, "default", adminForwardTokenTTL, now); ferr != nil {
			_ = s.db.InsertAudit(ctx, nil, "config_notify_failed", domain, "forward token: "+ferr.Error(), now)
			return false, false, "", ferr.Error()
		}
		defer func() {
			if rerr := s.db.RevokeAdminForwardRobotToken(context.Background(), forwardHash); rerr != nil {
				s.log.Printf("admin: 307 通知转发凭据吊销失败（hash 前 8=%s，短期过期兜底）: %v", forwardHash[:8], rerr)
			}
		}()
		ownerScope = sqlitestore.AuthenticatedCommandAdmissionScope(sqlitestore.APIToken{
			TokenHash: forwardHash, RobotID: dev.RobotID, Tenant: "default", Scope: sqlitestore.TokenScopeRobot,
		})
	}
	payload, _ := json.Marshal(map[string]any{"type": 307})
	actor := scopedIdentity("admin-token:", adminTok.TokenHash, "")
	res, serr := s.pipeline.Submit(ctx, scheduler.SubmitRequest{
		OwnerScope: ownerScope,
		Tenant:     "default", Actor: actor,
		Operation: "config.notify", Key: "config-notify-" + domain + "-" + strconv.FormatInt(cs.DesiredVersion, 10),
		Target: dev.DeviceID, CommandType: 307, Payload: string(payload),
	})
	if serr != nil {
		_ = s.db.InsertAudit(ctx, nil, "config_notify_failed", domain,
			"dispatchError="+serr.Error()+"（desired 已登记，reconcile 兜底）", now)
		return false, false, "", serr.Error()
	}
	_ = s.db.InsertAudit(ctx, nil, "config_notify_dispatched", res.CommandID,
		"domain="+domain+" version="+strconv.FormatInt(cs.DesiredVersion, 10)+" commandId="+res.CommandID+
			" replay="+strconv.FormatBool(res.Replay)+" actor="+actor, now)
	return true, res.Replay, res.CommandID, ""
}

// handleDeviceConfigReconcile 设备域收敛：按当前 desired 下发 601 配置指令
// （载荷=KV 期望值+版本；幂等键 config-<domain>-<desiredVersion> 四元组——同
// 版本重发命中管线幂等重放，版本推进后新键）。下发≠生效：persisted/runtime
// 由设备 configAck/301 双回报推进（gateway 消费），本端点零状态推进；指令执行
// 终态失败由 601 回执如实呈现（管理台「收敛失败」态），重发由人再次触发。
func (s *Server) handleDeviceConfigReconcile(w http.ResponseWriter, r *http.Request, adminTok *sqlitestore.APIToken, domain string) {
	deviceID, fieldGroup, _ := deviceConfigDomainParts(domain)
	if fieldGroup != deviceRuntimeWindowGroup {
		(&adminError{http.StatusBadRequest, "UNKNOWN_CONFIG_DOMAIN",
			"设备域试点仅开通 runtime_window（docs/17 §4.8.1 单域试点；其余设备域逐域立卡）: " + domain}).write(w)
		return
	}
	s.breakerSettingsMu.Lock()
	defer s.breakerSettingsMu.Unlock()
	if s.breakerSettingsUncertain {
		(&adminError{http.StatusServiceUnavailable, "SETTINGS_UNCERTAIN", "配置持久化状态待核对，暂不执行收敛"}).write(w)
		return
	}
	ctx := r.Context()
	dev, found, err := s.resolveDeviceForTarget(ctx, deviceID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !found || dev.DeviceID == "" {
		(&adminError{http.StatusNotFound, "UNKNOWN_DEVICE", "目标设备不存在（先完成配对）"}).write(w)
		return
	}
	if dev.Status == "paused" {
		(&adminError{http.StatusConflict, "DEVICE_PAUSED", "设备已暂停（恢复后再收敛；暂停期下发不投递）"}).write(w)
		return
	}
	fullDomain := "device." + dev.DeviceID + "." + deviceRuntimeWindowGroup
	cs, ok, err := s.db.GetConfigState(ctx, fullDomain)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok || cs.DesiredVersion < 1 {
		(&adminError{http.StatusConflict, "NOTHING_TO_RECONCILE",
			"无待收敛期望版本（desired=0）——先保存设备运行时段：PUT /api/v1/admin/settings/device/" + dev.DeviceID + "/runtime-window"}).write(w)
		return
	}
	value, found, err := s.settingGet(ctx, fullDomain)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !found {
		// 影子行与 KV 失配（理论不可达——保存面同事务双写）：fail-closed 收敛拒绝。
		now := s.now().UTC()
		_ = s.db.InsertAudit(ctx, nil, "config_reconcile_failed", fullDomain,
			"desired KV 缺失（影子表/KV 失配）"+fmtVersions(cs)+"（保持 pending，由人再次触发）", now)
		(&adminError{http.StatusConflict, "CONFIG_RECONCILE_FAILED",
			"期望值 KV 缺失（数据失配）：保持 pending，先重新保存运行时段"}).write(w)
		return
	}
	var vv map[string]json.RawMessage
	if err := json.Unmarshal([]byte(value), &vv); err != nil {
		(&adminError{http.StatusConflict, "CONFIG_RECONCILE_FAILED", "期望值 KV 损坏: " + err.Error()}).write(w)
		return
	}
	payload, _ := json.Marshal(map[string]any{
		"type": deviceRuntimeWindowType, "domain": deviceRuntimeWindowGroup,
		"version": cs.DesiredVersion, "runtimeWindow": vv,
	})
	// registry/组合装配（X11-P3 同型）：管理面令牌无 owner scope，下发以目标设备
	// 绑定 robot 铸一次性服务端内部短期凭据走真实归属门链，提交返回即吊销。
	var ownerScope *sqlitestore.CommandAdmissionScope
	if s.db.ImmutableRobotOwnershipEnabled() {
		if dev.RobotID == "" {
			(&adminError{http.StatusConflict, "OPENAPI_FORWARD_UNAVAILABLE",
				"registry/组合模式下设备域下发须目标设备绑定 robot——先在「机器人登记与绑定」完成绑定"}).write(w)
			return
		}
		rawToken, kerr := wire.RandomHex(32)
		if kerr != nil {
			(&adminError{http.StatusInternalServerError, "KEYGEN", kerr.Error()}).write(w)
			return
		}
		forwardHash := sha256Hex(rawToken)
		mintAt := s.now().UTC()
		if ferr := s.db.IssueAdminForwardRobotToken(ctx, adminTok.TokenHash, forwardHash, dev.RobotID, "default", adminForwardTokenTTL, mintAt); ferr != nil {
			s.registryError(w, ferr)
			return
		}
		defer func() {
			if rerr := s.db.RevokeAdminForwardRobotToken(context.Background(), forwardHash); rerr != nil {
				s.log.Printf("admin: 设备域收敛转发凭据吊销失败（hash 前 8=%s，短期过期兜底）: %v", forwardHash[:8], rerr)
			}
		}()
		ownerScope = sqlitestore.AuthenticatedCommandAdmissionScope(sqlitestore.APIToken{
			TokenHash: forwardHash, RobotID: dev.RobotID, Tenant: "default", Scope: sqlitestore.TokenScopeRobot,
		})
	}
	actor := scopedIdentity("admin-token:", adminTok.TokenHash, "")
	res, serr := s.pipeline.Submit(ctx, scheduler.SubmitRequest{
		OwnerScope: ownerScope,
		Tenant:     "default", Actor: actor,
		Operation: "config.reconcile", Key: "config-" + fullDomain + "-" + strconv.FormatInt(cs.DesiredVersion, 10),
		Target: dev.DeviceID, CommandType: deviceRuntimeWindowType, Payload: string(payload),
	})
	now := s.now().UTC()
	if serr != nil {
		_ = s.db.InsertAudit(ctx, nil, "config_reconcile_failed", fullDomain,
			"dispatchError="+serr.Error()+fmtVersions(cs)+"（保持 pending，由人再次触发，不自动重试）", now)
		(&adminError{http.StatusConflict, "CONFIG_RECONCILE_FAILED",
			"收敛下发失败（" + serr.Error() + "）：保持 pending 待人工再次触发；版本快照 desired=" +
				strconv.FormatInt(cs.DesiredVersion, 10) + " persisted=" + strconv.FormatInt(cs.PersistedVersion, 10)}).write(w)
		return
	}
	_ = s.db.InsertAudit(ctx, nil, "config_dispatched", res.CommandID,
		"domain="+fullDomain+" version="+strconv.FormatInt(cs.DesiredVersion, 10)+
			" commandId="+res.CommandID+" replay="+strconv.FormatBool(res.Replay)+" actor="+actor, now)
	writeJSON(w, http.StatusOK, map[string]any{
		"domain": fullDomain, "dispatched": true, "replay": res.Replay, "commandId": res.CommandID,
		"commandType": deviceRuntimeWindowType,
		"versions": map[string]any{
			"desired": cs.DesiredVersion, "persisted": cs.PersistedVersion, "runtime": cs.RuntimeVersion,
		},
		"runtimeStatus": cs.RuntimeStatus,
		"note":          "下发≠生效：persisted/runtime 由设备 configAck 与 301 configVersions 双回报推进（docs/17 §4.4）",
	})
}
