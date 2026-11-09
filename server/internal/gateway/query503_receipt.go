package gateway

import (
	"context"
	"encoding/json"
	"time"

	"cn.worktool.open/server/internal/wire"
)

// This interceptor runs only after signed identity, sequence and decryption
// checks, but before the legacy best-effort event/ACK path.
func (h *Hub) handleQuery503DurableFrame(ctx context.Context, s *v2Session, env *wire.Envelope, meta *wire.FrameMeta, list json.RawMessage, digest string, now time.Time) bool {
	var items []json.RawMessage
	if json.Unmarshal(list, &items) != nil {
		return false
	}
	var marker struct {
		Type    int    `json:"type"`
		Request string `json:"request"`
	}
	probe := false
	for _, item := range items {
		if json.Unmarshal(item, &marker) == nil && marker.Request == "query503_receipt_v1" {
			probe = true
		}
	}
	if h.queryRetention == nil {
		return probe
	}
	registered, err := h.queryRetention.UsesQuery503Receipts(ctx, meta.CommandID)
	if err != nil {
		return true
	}
	if !registered {
		return probe
	}
	if len(items) != 1 || h.validateSessionPairingContext(ctx, s) != nil {
		return true
	}
	var item struct {
		Type          int             `json:"type"`
		Request       string          `json:"request"`
		Phase         string          `json:"phase"`
		EventID       string          `json:"eventId"`
		PayloadDigest string          `json:"payloadDigest"`
		QueryReceipt  json.RawMessage `json:"queryReceipt"`
		ErrorCode     *int            `json:"errorCode"`
		TimeCost      *int64          `json:"timeCost"`
	}
	if json.Unmarshal(items[0], &item) != nil {
		return true
	}
	phase, event, receiptDigest := "", meta.EventID, digest
	if probe {
		if env.SocketType != wire.SocketMessageList || item.Type != 904 || item.Request != "query503_receipt_v1" {
			return true
		}
		phase, event, receiptDigest = item.Phase, item.EventID, item.PayloadDigest
		found, e := h.queryRetention.Query503ReceiptProbe(ctx, s.DeviceID, meta.CommandID, phase, event, receiptDigest, now)
		if e != nil || !found {
			return true
		}
	} else {
		if item.Type != 503 || item.Request != "" || len(item.QueryReceipt) > 0 {
			return true
		}
		switch env.SocketType {
		case wire.SocketMessageList:
			if item.ErrorCode != nil {
				return true
			}
			phase = "body"
			err = h.queryRetention.CommitQuery503Receipt(ctx, s.DeviceID, meta.CommandID, phase, event, digest, items[0], false, now, nil)
		case wire.SocketRawConfirm:
			if item.ErrorCode == nil || item.TimeCost == nil || *item.TimeCost < 0 {
				return true
			}
			phase = "result"
			r, e := wire.DecodeExecResult(items[0])
			if e != nil {
				return true
			}
			err = h.Pipeline.HandleQuery503DurableResult(ctx, s.DeviceID, meta.CommandID, event, digest, r)
		default:
			return true
		}
		if err != nil {
			h.Log.Printf("gateway: query503 durable phase rejected phase=%s: %v", phase, err)
			return true
		}
	}
	ack, _ := json.Marshal([]map[string]any{{"type": 503, "queryReceipt": phase, "eventId": event, "payloadDigest": receiptDigest}})
	if _, err = s.sendSignedFrame(h, wire.SocketRawConfirm, ack, meta.CommandID); err != nil {
		h.Log.Printf("gateway: query503 durable confirmation send failed: %v", err)
	}
	return true
}
