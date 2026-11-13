// W6 F-1 回归锁测：兼容面插队 T3.7 语义对齐——created_at 永不改写、sort_key
// 排序生效、快照 revision 条件门防并发编辑丢更（无 revision 的旧插队遇并发
// 编辑会静默覆盖并发方的 sort_key/状态推进；条件门下 0 行生效 → 冲突上抛）。
package api

import (
	"context"
	"errors"
	"net/http"
	"testing"

	"cn.worktool.open/server/internal/store/sqlite"
)

// TestOpenAPIQueuePrioritySortKeyAlignment REST 兼容面插队：created_at 不可变
// + 排序生效 + originalCreateTime=真实创建时刻。
func TestOpenAPIQueuePrioritySortKeyAlignment(t *testing.T) {
	f := newOpenAPIFixture(t)
	ctx := context.Background()
	var ids []string
	for _, content := range []string{"a1", "a2", "a3"} {
		_, env := f.post(t, `{"type":203,"targetRoom":"队列群","receivedContent":"`+content+`"}`, nil)
		ids = append(ids, dataMap(t, env)["commandId"].(string))
	}
	before, _, _ := f.db.GetCommand(ctx, ids[2])
	status, env := f.rest(t, http.MethodPost, "queue/priority", `{"commandId":"`+ids[2]+`"}`, nil)
	if status != http.StatusOK || codeOf(t, env) != 0 {
		t.Fatalf("priority: %d %v", status, env)
	}
	d := dataMap(t, env)
	if d["adjusted"] != true || d["previousPosition"].(float64) != 3 {
		t.Fatalf("priority 结果: %v", d)
	}
	after, _, _ := f.db.GetCommand(ctx, ids[2])
	if !after.CreatedAt.Equal(before.CreatedAt) {
		t.Fatalf("兼容面插队不得改写 created_at（W6 F-1）: %v != %v", after.CreatedAt, before.CreatedAt)
	}
	if after.SortKey >= 0 {
		t.Fatalf("插队行 sort_key 须为负: %d", after.SortKey)
	}
	if d["originalCreateTime"].(float64) != float64(before.CreatedAt.UnixMilli()) {
		t.Fatalf("originalCreateTime 须为真实创建时刻: %v vs %v", d["originalCreateTime"], before.CreatedAt.UnixMilli())
	}
	// 兼容面队列视图（同一排序公式）插队行在队首。
	_, env = f.rest(t, http.MethodGet, "queue", "", nil)
	if got := dataMap(t, env)["list"].([]any)[0].(map[string]any)["commandId"]; got != ids[2] {
		t.Fatalf("插队后队首: %v", got)
	}
}

// TestQueuePriorityStaleRevisionDoesNotClobber 并发编辑不失更（W6 F-1 核心
// 断言）：持过期 revision 的插队条件更新 0 行生效 → 冲突上抛，并发方已落
// 的 sort_key/revision 推进原样保留（旧无门实现会把并发编辑静默覆盖）。
func TestQueuePriorityStaleRevisionDoesNotClobber(t *testing.T) {
	f := newOpenAPIFixture(t)
	ctx := context.Background()
	var ids []string
	for _, content := range []string{"c1", "c2"} {
		_, env := f.post(t, `{"type":203,"targetRoom":"队列群","receivedContent":"`+content+`"}`, nil)
		ids = append(ids, dataMap(t, env)["commandId"].(string))
	}
	cmd2 := ids[1]
	// 快照（模拟兼容面 handler 的读取点）；target 取指令行自身（与
	// resolveTarget 归一口径一致——无设备绑定时为 v1:<robotId>）。
	snap, _, _ := f.db.GetCommand(ctx, cmd2)
	target := snap.Target
	staleRev := snap.Revision
	// 并发编辑先落：管理面插队推进 revision（staleRev+1）并写 sort_key。
	if _, _, err := f.api.Pipeline.SetQueuePriorityIfMatch(ctx, cmd2, -1); err != nil {
		t.Fatalf("并发编辑（管理面插队）失败: %v", err)
	}
	concurrent, _, _ := f.db.GetCommand(ctx, cmd2)
	if concurrent.Revision != staleRev+1 || concurrent.SortKey >= 0 {
		t.Fatalf("并发编辑前置异常: rev=%d sortKey=%d", concurrent.Revision, concurrent.SortKey)
	}
	// 持过期 revision 的插队（compat 面同款条件门）：0 行生效 → 冲突。
	tx, err := f.db.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	_, err = f.db.SetQueueSortKeyFrontTx(ctx, tx, cmd2, target, staleRev)
	_ = tx.Rollback()
	if !errors.Is(err, sqlite.ErrRevisionConflict) {
		t.Fatalf("过期 revision 插队须冲突: %v", err)
	}
	// 并发编辑不失更：revision/sort_key 原样保留。
	survivor, _, _ := f.db.GetCommand(ctx, cmd2)
	if survivor.Revision != concurrent.Revision || survivor.SortKey != concurrent.SortKey || survivor.State != concurrent.State {
		t.Fatalf("并发编辑被静默覆盖（失更）: %+v vs %+v", survivor, concurrent)
	}
	// 新鲜 revision 重试成功（收敛路径）。
	if _, _, err := f.api.Pipeline.SetQueuePriorityIfMatch(ctx, cmd2, -1); err != nil {
		t.Fatalf("新鲜 revision 插队失败: %v", err)
	}
	final, _, _ := f.db.GetCommand(ctx, cmd2)
	if final.SortKey >= concurrent.SortKey {
		t.Fatalf("重试插队未提前: %d vs %d", final.SortKey, concurrent.SortKey)
	}
}
