package admin

import (
	"encoding/json"
	"testing"
)

// TestBatchRowPayloadRejectsNonObjectPayload：批次行的 payload 不是 JSON 对象时返回错误而不是 panic。
// 字面量 null 此前被 Unmarshal 成 nil map，紧接着的 probe["type"] = … 赋值会 panic
// （单发提交的同款缺陷 d4e0e32 已修，批次路径由 2026-11-28 独立审计补漏）。
func TestBatchRowPayloadRejectsNonObjectPayload(t *testing.T) {
	for _, p := range []string{`null`, `[]`, `1`, `"x"`, `true`, `{`} {
		row := &batchRowDraft{Type: 513, Payload: json.RawMessage(p)}
		if out, err := batchRowPayload(row); err == nil {
			t.Fatalf("payload %s 应返回错误，got %q", p, out)
		}
	}
	// 合法对象照常：缺 type 注入行 type；已带 type 原样。
	if out, err := batchRowPayload(&batchRowDraft{Type: 513, Payload: json.RawMessage(`{}`)}); err != nil || out != `{"type":513}` {
		t.Fatalf("空对象应注入 type: %q %v", out, err)
	}
	if out, err := batchRowPayload(&batchRowDraft{Type: 513, Payload: json.RawMessage(`{"type":513,"a":1}`)}); err != nil || out != `{"type":513,"a":1}` {
		t.Fatalf("已带 type 应原样: %q %v", out, err)
	}
}
