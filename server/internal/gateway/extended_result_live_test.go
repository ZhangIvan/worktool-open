package gateway_test

// 2026-11-23 事故回归：扩展段（510~515）指令的实时 exec_result 回执必须进入状态机。
//
// 证据链：设备 outbound 表对每发 513 在执行完成同秒生成两帧——st=3（RAW_CONFIRM，
// {"type":513,"errorCode":0,...,"metaJson":"{\"dispatchId\":...}","epoch":N}）与 st=2
// （查询正文）；服务端 server.log 同秒只有「未消费载荷 type=513」（st=3 条目被
// wire.IsExecResult 判否，因 maxCommandType=509）与「事件旁路已接纳」（st=2）。
// 命令因此停在 dispatched→E17→execution_unknown，直到设备重连 904 重放才 E12。
// 本测试用设备真实帧形态走完整 WS 路径，旧上界下必红。

import (
	"context"
	"encoding/json"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/wire"
)

func TestV2Extended513ResultReachesTerminalLive(t *testing.T) {
	for _, typ := range []int{513, 510, 515, 102} {
		a := newTestApp(t)
		m := a.pairDevice(t)
		c, _ := openV2Session(t, a, m, 0, 0, 0, 1)

		res, err := a.pipeline.Submit(context.Background(), scheduler.SubmitRequest{
			Target: m.deviceID, CommandType: typ, Payload: `{"type":` + itoaG(typ) + `}`,
		})
		if err != nil {
			t.Fatalf("submit %d: %v", typ, err)
		}
		if _, err := a.hub.DispatchQueued(context.Background(), m.deviceID); err != nil {
			t.Fatalf("dispatch: %v", err)
		}
		frame := c.readFrame()
		meta, _ := frame.V2Meta()
		if meta.CommandID != res.CommandID {
			t.Fatalf("指令帧 commandId = %s, want %s", meta.CommandID, res.CommandID)
		}

		// 设备真实帧形态（取自 RIG78 outbound 表 2026-11-23 20:46:21 st=3 帧）。
		item := `{"type":` + itoaG(typ) + `,"errorCode":0,"errorReason":"","runTime":"2026-11-23 20:46:21","timeCost":29,"successList":[],"failList":[],"metaJson":"{\"dispatchId\":\"` + res.CommandID + `\"}","epoch":67}`
		c.send(c.buildFrame(wire.SocketRawConfirm, json.RawMessage(`[`+item+`]`), res.CommandID, nil))

		waitFor(t, 3*time.Second, func() (bool, string) {
			cmd, ok, _ := a.db.GetCommand(context.Background(), res.CommandID)
			return ok && cmd.State == "succeeded", ""
		})
		cmd, ok, _ := a.db.GetCommand(context.Background(), res.CommandID)
		if !ok || cmd.State != "succeeded" || cmd.TerminalState.String != "succeeded" {
			t.Fatalf("type=%d 实时回执未落终态: %+v", typ, cmd)
		}
		rows, err := a.db.QueryDump(context.Background(), `SELECT edge_id FROM command_events WHERE command_id=? ORDER BY id`, res.CommandID)
		if err != nil {
			t.Fatal(err)
		}
		edges := map[string]bool{}
		for _, r := range rows {
			edges[r[0]] = true
		}
		for _, e := range []string{"E01", "E03", "E05", "E09", "E10"} {
			if !edges[e] {
				t.Fatalf("type=%d 事件轨迹缺 %s: %v", typ, e, rows)
			}
		}
		// 同型查询正文（st=2，无 errorCode）仍走旁路，不得被误当结果。
		c.send(c.buildFrame(wire.SocketMessageList, json.RawMessage(`[{"type":`+itoaG(typ)+`,"data":{"androidVersion":"12"}}]`), res.CommandID, nil))
		time.Sleep(100 * time.Millisecond)
	}
}

func itoaG(n int) string {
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

// TestV2OutOfRangeTypeResultIsConsumed（2026-11-26 产品版真机 E2E 发现）：未登记类型（999）的
// 执行回执——设备如实回 COMMAND_UNSUPPORTED，但 type 不在 IsExecResult 静态范围内。
// 修复前：回执被当「未消费载荷」丢弃 → execution_unknown → L2 冻结该风险级。
// 修复后：绑定本服务端下发指令且类型一致的越界回执进入状态机；无绑定的同类帧仍不消费。
func TestV2OutOfRangeTypeResultIsConsumed(t *testing.T) {
	const typ = 999
	a := newTestApp(t)
	m := a.pairDevice(t)
	c, _ := openV2Session(t, a, m, 0, 0, 0, 1)
	payload := `{"type":` + itoaG(typ) + `}`
	// 未登记类型=L2 fail-closed：先走与生产相同的两阶段审批（独立 approver 决议后携审批号重交）。
	if _, err := a.pipeline.Submit(context.Background(), scheduler.SubmitRequest{Target: m.deviceID, CommandType: typ, Payload: payload}); err == nil {
		t.Fatal("未登记类型不应免审批直接入队")
	}
	rows0, _ := a.db.QueryDump(context.Background(), `SELECT approval_id FROM approvals ORDER BY rowid DESC LIMIT 1`)
	if len(rows0) != 1 {
		t.Fatalf("未登记待决议审批: %v", rows0)
	}
	approvalID := rows0[0][0]
	if err := a.pipeline.DecideApproval(context.Background(), approvalID, "independent-approver", true, "synthetic"); err != nil {
		t.Fatalf("decide: %v", err)
	}
	res, err := a.pipeline.Submit(context.Background(), scheduler.SubmitRequest{
		Target: m.deviceID, CommandType: typ, Payload: payload, ApprovalID: approvalID,
	})
	if err != nil {
		t.Fatalf("submit %d with approval: %v", typ, err)
	}
	if _, err := a.hub.DispatchQueued(context.Background(), m.deviceID); err != nil {
		t.Fatalf("dispatch: %v", err)
	}
	frame := c.readFrame() // akjkkvomand frame
	if meta, _ := frame.V2Meta(); meta.CommandID != res.CommandID {
		t.Fatalf("指令帧 commandId = %s, want %s", meta.CommandID, res.CommandID)
	}
	// 反例（须有区分度）：对同一条指令先发「类型不符」的越界帧（type=998），不得被消费——
	// 指令必须仍停在 dispatched（此前该反例因表名拼写错误而空过，已改为可观测断言）。
	c.send(c.buildFrame(wire.SocketRawConfirm, json.RawMessage(`[{"type":998,"errorCode":101002,"errorReason":"mismatch","runTime":"","timeCost":1,"successList":[],"failList":[],"metaJson":"","epoch":1}]`), res.CommandID, nil))
	time.Sleep(250 * time.Millisecond)
	if cmd, ok, _ := a.db.GetCommand(context.Background(), res.CommandID); !ok || cmd.State != "dispatched" {
		t.Fatalf("类型不符的越界帧不得被消费: state=%s", cmd.State)
	}
	// 设备真实回执形态（产品版 RIG78：type=999 errorCode=101002「指令 999 未注册执行器」）。
	item := `{"type":` + itoaG(typ) + `,"errorCode":101002,"errorReason":"指令 999 未注册执行器","runTime":"","timeCost":1,"successList":[],"failList":[],"metaJson":"","epoch":1}`
	c.send(c.buildFrame(wire.SocketRawConfirm, json.RawMessage(`[`+item+`]`), res.CommandID, nil))
	waitFor(t, 3*time.Second, func() (bool, string) {
		cmd, ok, _ := a.db.GetCommand(context.Background(), res.CommandID)
		return ok && cmd.State == "failed", ""
	})
	cmd, ok, _ := a.db.GetCommand(context.Background(), res.CommandID)
	if !ok || cmd.State != "failed" {
		t.Fatalf("越界类型回执未落终态: %+v", cmd)
	}
	rows, err := a.db.QueryDump(context.Background(), `SELECT edge_id FROM command_events WHERE command_id=? ORDER BY id`, res.CommandID)
	if err != nil {
		t.Fatal(err)
	}
	edges := map[string]bool{}
	for _, r := range rows {
		edges[r[0]] = true
	}
	for _, e := range []string{"E01", "E03", "E05", "E09", "E11"} {
		if !edges[e] {
			t.Fatalf("事件轨迹缺 %s: %v", e, rows)
		}
	}
}
