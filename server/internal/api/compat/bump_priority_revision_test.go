// W6 F-1 回归锁测（compat 面）：sendRawMessage up:true 的插队原语
// bumpQueuePriority——created_at 永不改写、sort_key 排序生效、并发窗口下
// revision 条件门冲突上抛不静默覆盖。包内测试（bumpQueuePriority 非导出）。
package compat

import (
	"context"
	"errors"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/statemachine"
	"cn.worktool.open/server/internal/store/sqlite"
)

type bumpFixture struct {
	db       *sqlite.DB
	pipeline *scheduler.Service
	rt       *router
	now      *time.Time
}

func newBumpFixture(t *testing.T) *bumpFixture {
	t.Helper()
	db, err := sqlite.Open(filepath.Join(t.TempDir(), "wt.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = db.Close() })
	base := time.Date(2026, 11, 3, 10, 0, 0, 0, time.UTC)
	now := &base
	machine := statemachine.Default()
	pipeline := scheduler.New(db, machine)
	pipeline.Now = func() time.Time { return *now }
	deps := Deps{
		DB: db, Pipeline: pipeline,
		Now: func() time.Time { return *now },
		Log: testBumpLogger{t},
	}
	return &bumpFixture{db: db, pipeline: pipeline, rt: &router{deps: deps}, now: now}
}

type testBumpLogger struct{ t *testing.T }

func (l testBumpLogger) Printf(format string, args ...any) { l.t.Logf(format, args...) }

func (f *bumpFixture) submit(t *testing.T, key, content string) string {
	t.Helper()
	res, err := f.pipeline.Submit(context.Background(), scheduler.SubmitRequest{
		Tenant: "tenant-a", Actor: "op-bump", Operation: "compat.bump.test", Key: key,
		Target: "v1:robot-bump-01", CommandType: 203,
		Payload: `{"type":203,"targetRoom":"队列群","receivedContent":"` + content + `"}`,
	})
	if err != nil {
		t.Fatalf("提交失败: %v", err)
	}
	return res.CommandID
}

// TestBumpQueuePrioritySortKeyAlignment：up:true 插队后 created_at 不变、
// sort_key 为负、派发序最前。
func TestBumpQueuePrioritySortKeyAlignment(t *testing.T) {
	f := newBumpFixture(t)
	ctx := context.Background()
	cmd1 := f.submit(t, "b1", "s1")
	*f.now = (*f.now).Add(time.Minute)
	cmd2 := f.submit(t, "b2", "s2")

	before, _, _ := f.db.GetCommand(ctx, cmd2)
	if err := f.rt.bumpQueuePriority(ctx, "robot-bump-01", "v1:robot-bump-01", cmd2); err != nil {
		t.Fatalf("up:true 插队失败: %v", err)
	}
	after, _, _ := f.db.GetCommand(ctx, cmd2)
	if !after.CreatedAt.Equal(before.CreatedAt) {
		t.Fatalf("compat up:true 插队不得改写 created_at（W6 F-1）: %v != %v", after.CreatedAt, before.CreatedAt)
	}
	if after.SortKey >= 0 {
		t.Fatalf("插队行 sort_key 须为负: %d", after.SortKey)
	}
	queued, err := f.pipeline.QueuedForTarget(ctx, "v1:robot-bump-01", 10)
	if err != nil || len(queued) != 2 || queued[0].CommandID != cmd2 {
		t.Fatalf("派发序须插队优先: %v %v", queued, err)
	}
	_ = cmd1
	// 审计口径：留痕 sort_key 与未改写的 created_at。
	rows, err := f.db.QueryDump(ctx, `SELECT detail FROM audit_log WHERE kind='`+auditKindPriority+`'`)
	if err != nil || len(rows) != 1 {
		t.Fatalf("插队审计: %v %v", rows, err)
	}
	if !strings.Contains(rows[0][0], "sort_key=") || !strings.Contains(rows[0][0], "未改写") {
		t.Fatalf("审计须留痕 sort_key 语义与 created_at 未改写: %s", rows[0][0])
	}
}

// TestBumpQueuePriorityConcurrentEditSurvives：快照后并发编辑（revision 推进）
// 再插队——条件门冲突上抛、并发编辑不失更；新鲜快照重试成功。
func TestBumpQueuePriorityConcurrentEditSurvives(t *testing.T) {
	f := newBumpFixture(t)
	ctx := context.Background()
	f.submit(t, "c1", "t1")
	*f.now = (*f.now).Add(time.Minute)
	cmd2 := f.submit(t, "c2", "t2")

	// 快照 revision（bumpQueuePriority 内部读取点同款）。
	snap, _, _ := f.db.GetCommand(ctx, cmd2)
	staleRev := snap.Revision
	// 并发编辑：管理面插队推进 revision 并写 sort_key。
	if _, _, err := f.pipeline.SetQueuePriorityIfMatch(ctx, cmd2, -1); err != nil {
		t.Fatalf("并发编辑失败: %v", err)
	}
	concurrent, _, _ := f.db.GetCommand(ctx, cmd2)
	// 持过期 revision 的同款条件写（模拟快照-更新窗口内并发先落）。
	tx, err := f.db.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	_, err = f.db.SetQueueSortKeyFrontTx(ctx, tx, cmd2, snap.Target, staleRev)
	_ = tx.Rollback()
	if !errors.Is(err, sqlite.ErrRevisionConflict) {
		t.Fatalf("过期 revision 插队须冲突: %v", err)
	}
	survivor, _, _ := f.db.GetCommand(ctx, cmd2)
	if survivor.Revision != concurrent.Revision || survivor.SortKey != concurrent.SortKey {
		t.Fatalf("并发编辑被静默覆盖（失更）: %+v vs %+v", survivor, concurrent)
	}
	// 新鲜快照重试（真实 bump 路径）成功。
	if err := f.rt.bumpQueuePriority(ctx, "robot-bump-01", snap.Target, cmd2); err != nil {
		t.Fatalf("新鲜快照插队失败: %v", err)
	}
}
