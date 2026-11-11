// 回调日志 commandId 精确过滤（W4 缺口 B2）：按指令排查回调投递史，可与
// status 组合；空参 = 不过滤；未鉴权拒绝。
package admin

import (
	"context"
	"net/http"
	"testing"
	"time"
)

func TestCallbackLogsFilterByCommandID(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	now := time.Date(2026, 11, 11, 9, 0, 0, 0, time.UTC)
	seed := func(commandID any, status string, updated int64) {
		t.Helper()
		if _, err := f.db.Exec(ctx, `
INSERT INTO outbox(command_id, kind, payload, attempts, next_attempt, status, last_error, created_at, updated_at, http_status)
VALUES (?,'exec_result','{}',1,0,?,'',?,?,NULL)`, commandID, status, now.UnixMilli(), updated); err != nil {
			t.Fatal(err)
		}
	}
	seed("cmd-filter-a", "delivered", now.UnixMilli())
	seed("cmd-filter-a", "dead", now.Add(1*time.Second).UnixMilli())
	seed("cmd-filter-b", "pending", now.Add(2*time.Second).UnixMilli())
	seed("", "delivered", now.Add(3*time.Second).UnixMilli()) // 非指令回调行（command_id 空串）

	call := func(path string, auth bool) (int, map[string]any) {
		t.Helper()
		return f.call(t, http.MethodGet, path, "", auth)
	}
	commandIDs := func(body map[string]any) []string {
		t.Helper()
		out := []string{}
		if logs, ok := body["logs"].([]any); ok {
			for _, raw := range logs {
				if cid, ok := raw.(map[string]any)["commandId"].(string); ok {
					out = append(out, cid)
				}
			}
		}
		return out
	}

	st, b := call("/api/v1/admin/callbacks/logs?commandId=cmd-filter-a", true)
	if st != http.StatusOK {
		t.Fatalf("精确过滤应 200，got %d %v", st, b)
	}
	ids := commandIDs(b)
	if len(ids) != 2 || ids[0] != "cmd-filter-a" || ids[1] != "cmd-filter-a" {
		t.Fatalf("commandId=cmd-filter-a 应恰返回该指令 2 行: %v", ids)
	}

	if st, b = call("/api/v1/admin/callbacks/logs?commandId=cmd-filter-a&status=dead", true); st != http.StatusOK || len(commandIDs(b)) != 1 {
		t.Fatalf("commandId+status 组合过滤失败: %d %v", st, b)
	}
	if st, b = call("/api/v1/admin/callbacks/logs?commandId=cmd-filter-missing", true); st != http.StatusOK || len(commandIDs(b)) != 0 {
		t.Fatalf("无匹配应返回空列表: %d %v", st, b)
	}
	if st, b = call("/api/v1/admin/callbacks/logs?commandId=", true); st != http.StatusOK || len(commandIDs(b)) != 4 {
		t.Fatalf("空 commandId 参数 = 不过滤（应 4 行）: %d %v", st, b)
	}
	if st, b = call("/api/v1/admin/callbacks/logs?status=delivered", true); st != http.StatusOK || len(commandIDs(b)) != 2 {
		t.Fatalf("既有 status 过滤行为漂移: %d %v", st, b)
	}
	if st, _ = call("/api/v1/admin/callbacks/logs?commandId=cmd-filter-a", false); st != http.StatusUnauthorized {
		t.Fatalf("未鉴权应 401，got %d", st)
	}
}
