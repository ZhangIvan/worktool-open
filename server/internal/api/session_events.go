// S1 type 5/6 机器人上线/下线回调（dodDeferred 缺口闭环，2026-11-10 回调车道）：
// 触发点在网关 v2 会话生命周期（gateway/v2.go serveV2 建立单一点/关闭 defer，
// 经 Hub.SessionEventHook 注入——gateway 不 import api，依赖方向与 W-M6
// EventBypass 同型，api.NewServer 装配处接线）。本文件为 api 侧半边：事件 →
// per-robot type=5/6 回调绑定命中 → outbox 行（复用既有 enqueue/重试/死信内核）。
//
// 抑重语义（会话级边界去重）：上线在会话建立单一点恰一次、下线在会话真正关闭
// 恰一次（曾上线且未被新会话顶替——顶替关闭不出下线）；重连=新会话=新上线事件
// 为正确语义。网关侧已保证（v2.go announced/superseded），本层不重复去重。
//
// payload 形态（任务书最小契约，不发明字段）：{robotId, type, timestamp}——
// type=5 上线 / 6 下线（openapi_rest.go 回调注册面枚举同源），timestamp=毫秒。
//
// 开关：pushEventCallback 总门（events.md §〇，管理面 settings/event-callbacks
// 单一事实源）+ per-robot 回调注册（openapi_callbacks 该 type 有绑定才推——
// 不注册不推，无部署级全局 URL 回落：生命周期事件按注册面定向，未注册机器人
// 不外推其在线状态）。
package api

import (
	"context"
	"strings"
)

// HandleSessionEvent 处理网关 v2 会话生命周期事件（S1；Hub.SessionEventHook
// 注入目标，gateway/v2.go 建立成功/真正关闭两单一点调用）。best-effort：任何
// 跳过/失败仅日志，不影响会话生命周期。
func (s *Server) HandleSessionEvent(ctx context.Context, deviceID string, online bool) {
	if deviceID == "" {
		return
	}
	cfg := s.eventCallbackSettings(ctx)
	if !cfg.PushEventCallback {
		return // 总门关：不分发不审计（与 101~105/511~515 同口径）
	}
	dev, ok, err := s.DB.GetDevice(ctx, deviceID)
	if err != nil {
		s.Log.Printf("api/session-events: 设备查询失败 deviceID=%s: %v", shortDeviceKey(deviceID), err)
		return
	}
	if !ok || dev.RobotID == "" {
		return // 未绑 robot 的设备无 apifox 回调面（不虚构 robotId）
	}
	typ := openapiCallbackTypeOffline
	if online {
		typ = openapiCallbackTypeOnline
	}
	// per-robot 注册门（不注册不推）：该 type 无绑定 → 不落行（行落库也只是
	// skipped 终态，提前判定省 junk 行；绑定在投递前删除由投递侧同规则兜底）。
	registered, err := s.robotHasCallbackBinding(ctx, dev.RobotID, typ)
	if err != nil {
		s.Log.Printf("api/session-events: 回调绑定查询失败 robot=%s type=%d: %v", dev.RobotID, typ, err)
		return
	}
	if !registered {
		return
	}
	now := s.Now().UTC()
	body := map[string]any{
		"robotId":   dev.RobotID,
		"type":      typ,
		"timestamp": now.UnixMilli(),
	}
	// CommandID=管线目标键（deviceId）——callbackURLFor 经 robotIDForTarget 反查
	// robot 后按 payload.type 取 type=5/6 绑定（outbox.go）。
	enqueued, err := s.enqueueEventCallback(ctx, outboxKindSessionEvent, deviceID, deviceID, body)
	if err != nil {
		s.Log.Printf("api/session-events: 上线/下线事件 enqueue 失败 deviceID=%s online=%v: %v", shortDeviceKey(deviceID), online, err)
		return
	}
	if enqueued {
		s.Log.Printf("api/session-events: %s 事件入回调 outbox robot=%s（type=%d）",
			openapiCallbackTypeNames[typ], dev.RobotID, typ)
	}
}

// robotHasCallbackBinding 报告 robot 是否登记了指定 type 的回调绑定
//（openapi_callbacks；表未建=确定未注册，非错误）。
func (s *Server) robotHasCallbackBinding(ctx context.Context, robotID string, callbackType int) (bool, error) {
	rows, err := s.DB.QueryDump(ctx,
		`SELECT COUNT(*) FROM openapi_callbacks WHERE robot_id = ? AND type = ?`, robotID, callbackType)
	if err != nil {
		if strings.Contains(err.Error(), "no such table") {
			return false, nil // 兼容面未装配（老库）=无绑定
		}
		return false, err
	}
	if len(rows) != 1 {
		return false, nil
	}
	return rows[0][0] != "0", nil
}

// shortDeviceKey 日志脱敏键（deviceId 前 8 字符）：生命周期事件日志行不以原文
// 打满 deviceId（对齐 gateway 会话日志短哈希纪律的轻量形态；值非机密，仅收敛）。
func shortDeviceKey(deviceID string) string {
	if len(deviceID) <= 8 {
		return deviceID
	}
	return deviceID[:8]
}
