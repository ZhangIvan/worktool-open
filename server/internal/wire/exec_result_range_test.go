package wire

import (
	"encoding/json"
	"testing"
)

// TestIsExecResultExtendedTypes：执行结果识别边界——我方扩展段 510~515 的回执必须
// 被识别为执行结果（2026-11-23 事故：上界 509 把 513 回执判成「未消费载荷」静默丢弃，
// 命令只能等重连 journal 重放补进）。缺 errorCode 的同型查询正文不是结果；越界类型仍拒。
func TestIsExecResultExtendedTypes(t *testing.T) {
	for _, typ := range []int{201, 203, 503, 505, 506, 509, 510, 511, 512, 513, 514, 515, 601} {
		item := json.RawMessage(`{"type":` + itoa(typ) + `,"errorCode":0,"timeCost":1}`)
		if !IsExecResult(item) {
			t.Fatalf("type=%d 带 errorCode 的回执应被识别为执行结果", typ)
		}
	}
	for _, typ := range []int{200, 516, 602, 999} {
		item := json.RawMessage(`{"type":` + itoa(typ) + `,"errorCode":0}`)
		if IsExecResult(item) {
			t.Fatalf("越界 type=%d 不应被识别为执行结果", typ)
		}
	}
	// 102「控制台提示」指令回执（errorCode 非空）是结果；同号上游群变更事件不是。
	if !IsExecResult(json.RawMessage(`{"type":102,"errorCode":0,"errorReason":"","timeCost":6}`)) {
		t.Fatal("102 指令回执应被识别为执行结果（2026-11-24 实证：被判「未消费载荷」丢弃）")
	}
	if IsExecResult(json.RawMessage(`{"type":102,"groupName":"新群名称","groupRemark":"","roomType":1}`)) {
		t.Fatal("102 群变更事件（无 errorCode）不应被识别为执行结果")
	}
	if IsExecResult(json.RawMessage(`{"type":101,"errorCode":0}`)) {
		t.Fatal("101 消息上报即便带 errorCode 也不是指令回执")
	}
	// 2026-11-25 审计补缺:上游同号 102=群变更事件(带 groupName/roomType),不得被当成在途 102 指令的回执。
	if IsExecResult(json.RawMessage(`{"type":102,"errorCode":0,"groupName":"新群名称","roomType":1}`)) {
		t.Fatal("102 群变更事件即便带 errorCode 也不是指令回执")
	}
	// 同型查询正文（无 errorCode）不是结果；errorCode 必须为非 null 整数。
	body := json.RawMessage(`{"type":513,"data":{"androidVersion":"12"}}`)
	if IsExecResult(body) {
		t.Fatal("无 errorCode 的 513 查询正文不应被识别为执行结果")
	}
	if IsExecResult(json.RawMessage(`{"type":513,"errorCode":null}`)) {
		t.Fatal("errorCode=null 不是执行结果")
	}
}

func itoa(n int) string {
	b := []byte{}
	if n == 0 {
		return "0"
	}
	for n > 0 {
		b = append([]byte{byte('0' + n%10)}, b...)
		n /= 10
	}
	return string(b)
}
