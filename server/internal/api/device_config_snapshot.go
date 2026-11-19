package api

// GET /api/v2/device-config：设备凭据认证的配置快照拉取面（307 ROBOT_CONFIG_UPDATED
// 的"通知即全量重拉"落地，docs/10 B3 config_notification 联动；2026-11-19 生产收敛
// WF1）。只读投影：数据源=设备域三态期望值（admin_settings KV device.<id>.<group> +
// config_state desired 版本），与 reconcile 601 下发载荷同源同形（domain/version/
// runtimeWindow 三键），不推进任何版本状态；设备侧校验+原子落盘+读回后才算应用
// （AppSettings.applyRuntimeWindowConfig），301 configVersions 双回报推进 runtime。
// 试点仅 runtime_window 单域（docs/17 §4.8.1；扩域逐域立卡）。

import (
	"encoding/json"
	"net/http"
	"strings"
)

// deviceConfigDomainSnapshot 单域快照（形状=601 载荷去掉 type 字段——version=desired）。
type deviceConfigDomainSnapshot struct {
	Domain        string          `json:"domain"`
	Version       int64           `json:"version"`
	RuntimeWindow json.RawMessage `json:"runtimeWindow,omitempty"`
}

// HandleDeviceConfigSnapshot GET /api/v2/device-config。
func (s *Server) HandleDeviceConfigSnapshot(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, "METHOD_NOT_ALLOWED", "仅 GET")
		return
	}
	authHeader := strings.Fields(r.Header.Get("Authorization"))
	if len(authHeader) != 2 || !strings.EqualFold(authHeader[0], "Bearer") || authHeader[1] == "" {
		writeErr(w, http.StatusUnauthorized, "DEVICE_AUTH_REQUIRED", "设备认证必需（Bearer deviceToken）")
		return
	}
	deviceID := r.Header.Get("X-Device-ID")
	dev, valid, err := s.Hub.AuthenticateDeviceToken(r.Context(), deviceID, authHeader[1])
	if err != nil {
		writeErr(w, http.StatusInternalServerError, "DEVICE_AUTH_UNAVAILABLE", err.Error())
		return
	}
	if !valid {
		writeErr(w, http.StatusUnauthorized, "INVALID_DEVICE_CREDENTIAL", "设备凭据无效")
		return
	}
	if !s.openapiLimiter.allow("device-config-device:"+dev.DeviceID, s.Now().UTC()) {
		writeErr(w, http.StatusTooManyRequests, "RATE_LIMITED", "device-config rate limit")
		return
	}
	ctx := r.Context()
	domain := "device." + dev.DeviceID + ".runtime_window"
	domains := []deviceConfigDomainSnapshot{}
	cs, ok, err := s.DB.GetConfigState(ctx, domain)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, "CONFIG_STATE_UNAVAILABLE", err.Error())
		return
	}
	if ok && cs.DesiredVersion >= 1 {
		rows, err := s.DB.QueryDump(ctx, `SELECT value FROM admin_settings WHERE key = ?`, domain)
		if err != nil {
			writeErr(w, http.StatusInternalServerError, "CONFIG_UNAVAILABLE", err.Error())
			return
		}
		if len(rows) != 1 {
			// 与 reconcile 同尺 fail-closed：影子行在而 KV 缺失=数据失配，不投影伪快照。
			writeErr(w, http.StatusInternalServerError, "CONFIG_UNAVAILABLE",
				"期望值 KV 缺失（影子表/KV 失配）：设备保持旧配置；管理台重新保存运行时段")
			return
		}
		var vv json.RawMessage = json.RawMessage(rows[0][0])
		if !json.Valid(vv) {
			writeErr(w, http.StatusInternalServerError, "CONFIG_UNAVAILABLE", "期望值 KV 损坏")
			return
		}
		domains = append(domains, deviceConfigDomainSnapshot{
			Domain: "runtime_window", Version: cs.DesiredVersion, RuntimeWindow: vv,
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{"deviceId": dev.DeviceID, "domains": domains})
}
