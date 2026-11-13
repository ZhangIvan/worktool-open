// T3.10 配置三态管理面（docs/17-ITERATION-DESIGN.md §4，M1+M2）：设置响应
// 版本块（desired/persisted/runtime + restartRestored/lastAppliedMs，additive）
// 与收敛端点 POST /api/v1/admin/settings/{domain}/reconcile（本地域=重放
// ApplyPersistedSettings 同式应用；幂等键 config-<domain>-<desiredVersion>
// 复用四元组幂等；失败落 config_reconcile_failed 审计并保持 pending，不自动
// 重试——由人再次触发）。设备域（device.<id>.*）试点=M3 卡，本端点显式拒收。
package admin

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strconv"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	sqlitestore "cn.worktool.open/server/internal/store/sqlite"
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
func (s *Server) handleConfigReconcile(w http.ResponseWriter, r *http.Request) {
	adminTok := s.requireAdmin(w, r)
	if adminTok == nil {
		return
	}
	domain := r.PathValue("domain")
	if !configLocalDomainSet[domain] {
		(&adminError{http.StatusBadRequest, "UNKNOWN_CONFIG_DOMAIN",
			"配置域须为 guard|encryption|event_callbacks（本地域）；设备域（device.<id>.*）试点=后续卡（docs/17 §4.7 M3）"}).write(w)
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
