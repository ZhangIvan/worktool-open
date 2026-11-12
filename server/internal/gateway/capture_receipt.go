package gateway

import (
	"bytes"
	"context"
	"encoding/json"

	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// C1 capture_receipt_v1（冻结合同 §2/§3）：把「服务端持久接纳」与「本地
// ws.send 返回 true」区分开。两条通道，全部复用既有机制：
//   - ACK marker：AdmitCapture 落库（observed/重复/冲突处置）后经当前会话
//     socketType=3 签名帧回发（复用 query503 durable confirmation 的
//     sendSignedFrame 发送机制）；发送失败只记日志，绝不影响已落库的接纳。
//   - 重连只读对账探针：{type:904,request:"capture_receipt_v1"}，与
//     query503_receipt_v1 同信封不同 request 串；SELECT-only 查观察表，未命中
//     保持沉默（=UNKNOWN，不发明负响应）。
//
// marker 只含身份与摘要（eventId/payloadDigest/dataState），永不携带
// title/name/text。整个 capture 功能维持现行默认关闭。

// handleCaptureReceiptProbe 消费并（仅命中时）应答 C1 §3 探针。任何不合法
// 形状都按已处理+沉默处理：探针帧绝不落入被动接纳/指令分发路径，也不产生
// 负响应帧。返回 true = 帧已被本协议消费。
func (h *Hub) handleCaptureReceiptProbe(ctx context.Context, s *v2Session, env *wire.Envelope, meta *wire.FrameMeta, list json.RawMessage) bool {
	var items []json.RawMessage
	if json.Unmarshal(list, &items) != nil {
		return false
	}
	// 只识别顶层 request 键（业务文本可等于协议名）；重复 request 键按严格
	// 无效处理而不是当作探针有效载荷（capture_scope.go 同型扫描）。
	requested, malformed := false, false
	for _, item := range items {
		d := json.NewDecoder(bytes.NewReader(item))
		token, err := d.Token()
		if err != nil || token != json.Delim('{') {
			continue
		}
		seen := 0
		for d.More() {
			key, err := d.Token()
			if err != nil {
				break
			}
			var value json.RawMessage
			if d.Decode(&value) != nil {
				break
			}
			if key == "request" {
				seen++
				var name string
				if json.Unmarshal(value, &name) == nil && name == "capture_receipt_v1" {
					requested = true
				}
			}
		}
		if seen > 1 {
			malformed = true
		}
	}
	if !requested {
		return false
	}
	// 到这里即宣告为本协议帧：一切不合法（加密会话/单一无正文单元/无指令
	// 绑定/当前 pairing owner）都沉默吞掉。
	if malformed || h.queryRetention == nil || env.SocketType != wire.SocketMessageList ||
		env.EncryptType != 2 || s.EncryptMax != 2 || len(items) != 1 || meta.CommandID != "" {
		return true
	}
	var item struct {
		Type          int    `json:"type"`
		Request       string `json:"request"`
		EventID       string `json:"eventId"`
		PayloadDigest string `json:"payloadDigest"`
	}
	if json.Unmarshal(items[0], &item) != nil || item.Type != 904 || item.Request != "capture_receipt_v1" {
		return true
	}
	h.mu.Lock()
	current := h.v2ByDev[s.DeviceID] == s
	h.mu.Unlock()
	if !current {
		return true
	}
	owner, trusted, err := h.currentSessionPairingOwner(ctx, s)
	if err != nil || !trusted {
		return true
	}
	ctx = sqlite.WithPairingOwner(ctx, owner)
	found, receipt, err := h.queryRetention.CaptureReceiptProbe(ctx, s.DeviceID, item.EventID, item.PayloadDigest)
	if err != nil || !found || receipt == nil {
		return true
	}
	h.sendCaptureReceiptMarker(s, receipt, "")
	return true
}

// sendCaptureReceiptMarker 经当前会话以 socketType=3 签名帧回发 C1 §2 marker
// （复用 query503 durable confirmation 的发送机制：会话能力允许时自动加密）。
// payloadDigest 是 v1.1 §8 回执摘要（纯 SHA256 公式，路径内即时计算，与存储
// 摘要/装配 provider 解耦）；body 已清理的探针应答为空 → 省略该字段（§8.4
// 端侧「缺失/空 或 等于本地值」均可确认）。发送失败仅记日志：接纳已持久化，
// 重连探针仍是对账兜底路径。
func (h *Hub) sendCaptureReceiptMarker(s *v2Session, receipt *sqlite.CaptureAdmissionReceipt, commandID string) {
	if receipt == nil || receipt.EventID == "" || receipt.DataState == "" {
		return
	}
	item := map[string]any{"type": 101, "captureReceipt": "admitted", "eventId": receipt.EventID}
	if receipt.PayloadDigest != "" {
		item["payloadDigest"] = receipt.PayloadDigest
	}
	item["dataState"] = receipt.DataState
	ack, err := json.Marshal([]map[string]any{item})
	if err != nil {
		h.Log.Printf("gateway: capture receipt marker encode failed: %v", err)
		return
	}
	if _, err = s.sendSignedFrame(h, wire.SocketRawConfirm, ack, commandID); err != nil {
		h.Log.Printf("gateway: capture receipt marker send failed eventId=%s: %v", receipt.EventID, err)
	}
}
