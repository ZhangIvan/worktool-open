package scheduler

import (
	"context"
	"errors"
	"strings"
	"testing"
)

// TestCronUpdateTypeChangeOnNullStoredPayloadIsAnInputError：库里的 payload 是字面量 null（创建/更新面都会拒绝，
// 只有手改库才会出现）时，「只改 type」的更新必须返回 CronInputError，而不是对 nil map 赋值 panic
//（2026-11-28 独立审计：console.go / batches_admin.go 的同款守卫漏了这里）。
// 判别力：去掉 cron_update.go 的 `if obj == nil` 守卫 → 本用例以 panic 失败。
func TestCronUpdateTypeChangeOnNullStoredPayloadIsAnInputError(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	job, err := f.svc.CreateCronJob(ctx, CronJobInput{
		Name: "被手改库的任务", Tenant: "tn1", Actor: "op-1", Target: testTarget,
		CommandType: 203, Payload: `{"type":203}`, CronExpr: "30 9 * * *",
	})
	if err != nil {
		t.Fatalf("创建 cron 任务失败: %v", err)
	}
	if _, err := f.db.Exec(ctx, `UPDATE cron_jobs SET payload='null' WHERE job_id=?`, job.JobID); err != nil {
		t.Fatalf("手改库把 payload 换成字面量 null: %v", err)
	}
	// 管理面变更须持有效的管理员令牌（api_tokens 里 robot_id=admin、scope=admin、active 的一行）。
	if _, err := f.db.Exec(ctx, `INSERT INTO api_tokens(token_hash,robot_id,tenant,status,created_ms,scope) VALUES('test-admin-hash','admin','tn1','active',0,'admin')`); err != nil {
		t.Fatalf("登记管理员令牌: %v", err)
	}
	newType := 513
	_, _, err = f.svc.UpdateAuthorizedAdminCronJob(ctx, job.JobID, CronJobPatch{CommandType: &newType}, job.NextFireAt.UnixMilli(), "test-admin-hash")
	var inputErr *CronInputError
	if err == nil || !errors.As(err, &inputErr) {
		t.Fatalf("应为 CronInputError（而不是 panic 或成功），got %v", err)
	}
	if strings.Contains(err.Error(), "%!w(") {
		t.Fatalf("错误文案不得带 %%!w(<nil>): %v", err)
	}
	// 任务原样未动（输入错不落库）。
	jobs, err := f.svc.CronJobs(ctx)
	if err != nil || len(jobs) != 1 || jobs[0].CommandType != 203 || jobs[0].Payload != "null" {
		t.Fatalf("输入错不得改动任务: %+v %v", jobs, err)
	}
}
