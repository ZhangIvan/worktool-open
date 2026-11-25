// Transaction-aware reliable ingress variants. No external callback is sent.
package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
)

func (s *Server) HandleDeviceEventTx(ctx context.Context, tx *sql.Tx, target string, item json.RawMessage) (bool, error) {
	var raw struct {
		Type        *int     `json:"type"`
		EventType   *int     `json:"eventType"` // 任务书面向别名
		GroupName   string   `json:"groupName"`
		GroupRemark *string  `json:"groupRemark"`
		RoomType    *int     `json:"roomType"`
		MemberList  []string `json:"memberList"`
		MemberName  string   `json:"memberName"` // 任务书面向别名（单成员）
		FriendName  string   `json:"friendName"`
		FriendRem   *string  `json:"friendRemark"`
	}
	if err := json.Unmarshal(item, &raw); err != nil {
		return false, nil // 非 JSON 对象：非事件族，交回调用方
	}
	evType := 0
	if raw.Type != nil {
		evType = *raw.Type
	}
	if raw.EventType != nil {
		evType = *raw.EventType
	}
	switch evType {
	case EventRobotAddedToGroup, EventGroupNameUpdated, EventGroupDismissed, EventRobotKickedGroup, EventFriendAccepted:
	default:
		return false, nil // 非事件族（含 type=101 receiveMessageList 消息上报——同号不同域）
	}
	// type=101 同号消歧：既无任何事件签名字段（group*/roomType/member*）→ 视为
	// receiveMessageList 消息上报（gateway 既有路径），不拦截。
	if evType == EventRobotAddedToGroup && raw.GroupName == "" && raw.RoomType == nil &&
		raw.MemberList == nil && raw.MemberName == "" && raw.GroupRemark == nil {
		return false, nil
	}
	cfg, cfgErr := s.eventCallbackSettingsTx(ctx, tx)
	if cfgErr != nil {
		return false, cfgErr
	}
	if !cfg.PushEventCallback {
		return false, nil // 总门关（上游缺省开；管理面可关）——不分发不审计
	}

	// 出向 body 严格 events.md；路由键：事件/图片行 outbox.CommandID=管线目标键
	//（callbackURLFor 直读反查 robot；query_result 行携带真实指令号走 commands 反查）。
	body := map[string]any{"type": evType}
	switch evType {
	case EventFriendAccepted: // 105：{type, friendName, friendRemark?}
		if raw.FriendName == "" {
			return false, s.auditInvalidEventTx(ctx, tx, target, evType, "缺 friendName")
		}
		body["friendName"] = raw.FriendName
		if raw.FriendRem != nil && *raw.FriendRem != "" {
			body["friendRemark"] = *raw.FriendRem
		}
	default: // 101/102/103/104：{type, groupName, groupRemark, roomType[, memberList]}
		if raw.GroupName == "" {
			return false, s.auditInvalidEventTx(ctx, tx, target, evType, "缺 groupName")
		}
		remark := ""
		if raw.GroupRemark != nil {
			remark = *raw.GroupRemark
		}
		roomType := 1 // 缺省 1=外部群（四值枚举容缺省；显式越界拒绝）
		if raw.RoomType != nil {
			if *raw.RoomType < 1 || *raw.RoomType > 4 {
				return false, s.auditInvalidEventTx(ctx, tx, target, evType,
					fmt.Sprintf("roomType=%d 不在四值枚举 1..4", *raw.RoomType))
			}
			roomType = *raw.RoomType
		}
		body["groupName"] = raw.GroupName
		body["groupRemark"] = remark // 无备注群照发（E2：有无备注都触发，remark=""）
		body["roomType"] = roomType
		if evType == EventRobotAddedToGroup {
			members := raw.MemberList
			if members == nil && raw.MemberName != "" {
				members = []string{raw.MemberName}
			}
			if len(members) > 0 { // u.q：仅非空才放（memberList 可选）
				body["memberList"] = members
			}
		}
	}
	return s.enqueueEventCallbackTx(ctx, tx, outboxKindEventCallback, target, target, body)
}

func (s *Server) HandleQueryResultTx(ctx context.Context, tx *sql.Tx, target, commandID string, item json.RawMessage) (bool, error) {
	var probe struct {
		Type *int `json:"type"`
	}
	if err := json.Unmarshal(item, &probe); err != nil || probe.Type == nil {
		return false, nil
	}
	var source struct {
		Extra string `json:"extraText"`
	}
	_ = json.Unmarshal(item, &source)
	if *probe.Type == 504 && source.Extra == "239" {
		return s.handleRetainedQueryTx(ctx, tx, target, commandID, item)
	}
	if *probe.Type == 503 || *probe.Type == 505 || *probe.Type == 506 || *probe.Type == 507 {
		return s.handleRetainedQueryTx(ctx, tx, target, commandID, item)
	}
	// Validate source before producing any callback, using only caller identity.
	if commandID != "" {
		cmd, found, err := s.DB.GetCommandForUpdate(ctx, tx, commandID)
		if err != nil {
			return false, err
		}
		if err = sqlite.ValidateQuerySource(target, commandID, item, cmd, found); err != nil {
			return false, s.auditInvalidEventTx(ctx, tx, target, *probe.Type, err.Error())
		}
	}
	var kind string
	var body map[string]any
	switch *probe.Type {
	case QueryPushMeeting: // {type, messageId, date, meetingInfoList[]}；无会议不推送
		var raw struct {
			MessageID       string          `json:"messageId"`
			Date            string          `json:"date"`
			MeetingInfoList json.RawMessage `json:"meetingInfoList"`
		}
		if err := json.Unmarshal(item, &raw); err != nil {
			return false, s.auditInvalidEventTx(ctx, tx, target, *probe.Type, "载荷解析失败")
		}
		var meetings []json.RawMessage
		if len(raw.MeetingInfoList) > 0 {
			if err := json.Unmarshal(raw.MeetingInfoList, &meetings); err != nil || len(meetings) == 0 {
				return false, s.auditInvalidEventTx(ctx, tx, target, *probe.Type, "无会议不推送（meetingInfoList 空/非法）")
			}
		}
		if len(meetings) == 0 {
			return false, s.auditInvalidEventTx(ctx, tx, target, *probe.Type, "无会议不推送")
		}
		kind = "query_result"
		body = map[string]any{"type": *probe.Type, "date": raw.Date, "meetingInfoList": meetings}
		if raw.MessageID != "" {
			body["messageId"] = raw.MessageID
		}
	case QueryPushGroupMembers: // {type, groupName, groupRemark, groupOwner, groupAnnouncement, memberList[], memberCount}；空成员仍推送
		var raw struct {
			GroupName     string   `json:"groupName"`
			GroupRemark   string   `json:"groupRemark"`
			GroupOwner    string   `json:"groupOwner"`
			GroupAnnounce string   `json:"groupAnnouncement"`
			MemberList    []string `json:"memberList"`
			MemberCount   *int     `json:"memberCount"`
		}
		if err := json.Unmarshal(item, &raw); err != nil {
			return false, s.auditInvalidEventTx(ctx, tx, target, *probe.Type, "载荷解析失败")
		}
		if raw.GroupName == "" {
			return false, s.auditInvalidEventTx(ctx, tx, target, *probe.Type, "缺 groupName")
		}
		count := len(raw.MemberList) // u.l:1104：memberCount=list.size() 兜底
		if raw.MemberCount != nil {
			count = *raw.MemberCount
		}
		if raw.MemberList == nil {
			raw.MemberList = []string{} // 空成员列表仍推送（空数组非 null）
		}
		kind = "query_result"
		body = map[string]any{"type": *probe.Type, "groupName": raw.GroupName, "groupRemark": raw.GroupRemark,
			"groupOwner": raw.GroupOwner, "groupAnnouncement": raw.GroupAnnounce,
			"memberList": raw.MemberList, "memberCount": count}
	case QueryPushDeviceResource: // {type, data:{14 字段}}（b3/513.md；data 对象透传）
		var raw struct {
			Data json.RawMessage `json:"data"`
		}
		if err := json.Unmarshal(item, &raw); err != nil || len(raw.Data) == 0 ||
			!json.Valid(raw.Data) || raw.Data[0] != '{' {
			return false, s.auditInvalidEventTx(ctx, tx, target, *probe.Type, "缺 data 对象")
		}
		kind = "query_result"
		body = map[string]any{"type": *probe.Type, "data": raw.Data}
	case QueryPushGroupRemark: // {type, groupName, groupRemark}（轻量）
		var raw struct {
			GroupName   string `json:"groupName"`
			GroupRemark string `json:"groupRemark"`
		}
		if err := json.Unmarshal(item, &raw); err != nil {
			return false, s.auditInvalidEventTx(ctx, tx, target, *probe.Type, "载荷解析失败")
		}
		if raw.GroupName == "" {
			return false, s.auditInvalidEventTx(ctx, tx, target, *probe.Type, "缺 groupName")
		}
		kind = "query_result"
		body = map[string]any{"type": *probe.Type, "groupName": raw.GroupName, "groupRemark": raw.GroupRemark}
	default:
		return false, nil // 非查询推送族
	}
	// 对账键增强（events.md §五：512/513/515 契约不带 messageId，建议统一附）：
	// 设备帧携带 messageId 且本行无（511 已带）时透传附加。
	var mid struct {
		MessageID string `json:"messageId"`
	}
	if body["messageId"] == nil && json.Unmarshal(item, &mid) == nil && mid.MessageID != "" {
		body["messageId"] = mid.MessageID
	}
	cfg, cfgErr := s.eventCallbackSettingsTx(ctx, tx)
	if cfgErr != nil {
		return false, cfgErr
	}
	if !cfg.PushEventCallback {
		return false, nil // 总门关：跳过推送但仍回执（回执轨道不在本文件）
	}
	return s.enqueueEventCallbackTx(ctx, tx, kind, target, commandID, body)
}

func (s *Server) HandleEventFrameItemsTx(ctx context.Context, tx *sql.Tx, target, commandID string, list json.RawMessage) (int, error) {
	items, err := (&wire.Envelope{List: list}).ListItems()
	if err != nil {
		// 单对象形态容错（注入面友好；线缆形态恒为数组——wire 侧已有校验）。
		var one map[string]json.RawMessage
		if uerr := json.Unmarshal(list, &one); uerr != nil || one == nil {
			return 0, fmt.Errorf("api/events: list 解析失败: %w", err)
		}
		items = []json.RawMessage{list}
	}
	enqueued := 0
	for _, item := range items {
		switch wire.ListItemType(item) {
		case EventRobotAddedToGroup, EventGroupNameUpdated, EventGroupDismissed, EventRobotKickedGroup, EventFriendAccepted:
			ok, err := s.HandleDeviceEventTx(ctx, tx, target, item)
			if err != nil {
				s.Log.Printf("api/events: 事件分发失败 target=%s: %v", target, err)
				return enqueued, err
			}
			if ok {
				enqueued++
			}
		case 503, 505, 506, 507, QueryPushMeeting, QueryPushGroupMembers, QueryPushShowGroupInfo, QueryPushDeviceResource, QueryPushGroupRemark:
			ok, err := s.HandleQueryResultTx(ctx, tx, target, commandID, item)
			if err != nil {
				s.Log.Printf("api/events: 查询推送分发失败 target=%s command=%s: %v", target, commandID, err)
				return enqueued, err
			}
			if ok {
				enqueued++
			}
		}
	}
	return enqueued, nil
}

func (s *Server) eventCallbackSettingsTx(ctx context.Context, tx *sql.Tx) (EventCallbackConfig, error) {
	var tables int
	if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_master WHERE type='table' AND name='admin_settings'`).Scan(&tables); err != nil {
		return EventCallbackConfig{}, err
	}
	if tables == 0 {
		return EventCallbackConfig{}, errors.New("callback policy unavailable")
	}
	var raw string
	err := tx.QueryRowContext(ctx, `SELECT value FROM admin_settings WHERE key=?`, settingsKeyEventCallbacks).Scan(&raw)
	if errors.Is(err, sql.ErrNoRows) {
		return DefaultEventCallbackConfig(), nil
	}
	if err != nil {
		return EventCallbackConfig{}, err
	}
	var cfg EventCallbackConfig
	err = json.Unmarshal([]byte(raw), &cfg)
	return cfg, err
}
func (s *Server) enqueueEventCallbackTx(ctx context.Context, tx *sql.Tx, kind, target, commandID string, body map[string]any) (bool, error) {
	now := s.Now().UTC()
	payload, err := json.Marshal(body)
	if err != nil {
		return false, err
	}
	if err = s.DB.EnqueueOutbox(ctx, tx, kind, commandID, json.RawMessage(payload), now); err != nil {
		return false, err
	}
	audit, _ := json.Marshal(map[string]any{"op": "enqueue", "kind": kind, "target": target, "type": body["type"], "at": now.UnixMilli()})
	if err = s.DB.InsertAudit(ctx, tx, "event_callback", target, string(audit), now); err != nil {
		return false, err
	}
	return true, nil
}
func (s *Server) auditInvalidEventTx(ctx context.Context, tx *sql.Tx, target string, evType int, reason string) error {
	return fmt.Errorf("invalid reliable event type %d: %s", evType, reason)
}
