// T3.8 cron 时区/DST 锁测（docs/17 §2.6 M1+M2）：按任务声明时区本地时刻触发、
// 时区校验拒 Local/乱串、DST 缺口顺延/重复取首次、落库恒绝对纪元毫秒。
// Windows/精简宿主无系统 zoneinfo——scheduler 包嵌入 time/tzdata，IANA 区
// 解析跨部署可复现。
package scheduler

import (
	"context"
	"strconv"
	"strings"
	"testing"
	"time"
)

func zoneAuditKinds(t *testing.T, f *fixture) map[string]string {
	t.Helper()
	rows, err := f.db.QueryDump(context.Background(),
		`SELECT kind, detail FROM audit_log WHERE kind IN ('cron_dst_skipped','cron_dst_ambiguous')`)
	if err != nil {
		t.Fatal(err)
	}
	out := map[string]string{}
	for _, r := range rows {
		out[r[0]] = r[1]
	}
	return out
}

// TestCronJobZoneLocalFire M1：Asia/Shanghai「0 9 * * *」在本地 09:00（= UTC
// 01:00）触发，而非服务端 UTC 09:00——当前实现（v9 前）该断言失败（红前绿后）。
func TestCronJobZoneLocalFire(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	*f.now = time.Date(2026, 11, 12, 16, 30, 0, 0, time.UTC) // 上海 11-13 00:30
	job, err := f.svc.CreateCronJob(ctx, CronJobInput{
		Name: "上海早报", Tenant: "tn1", Actor: "op-1", Target: testTarget,
		CommandType: 203, Payload: `{"type":203,"targetRoom":"群","receivedContent":"早"}`,
		CronExpr: "0 9 * * *", Timezone: "Asia/Shanghai",
	})
	if err != nil {
		t.Fatalf("创建时区任务失败: %v", err)
	}
	if job.Timezone != "Asia/Shanghai" {
		t.Fatalf("任务须携带时区: %q", job.Timezone)
	}
	// 下一触发 = 上海 11-13 09:00 = UTC 01:00。
	want := time.Date(2026, 11, 13, 1, 0, 0, 0, time.UTC)
	if !job.NextFireAt.Equal(want) {
		t.Fatalf("next_fire 须按本地墙钟（UTC 01:00）: %v", job.NextFireAt.UTC())
	}
	// 未到点（UTC 00:59）不触发；到点（UTC 01:00）触发。
	*f.now = time.Date(2026, 11, 13, 0, 59, 0, 0, time.UTC)
	if fired, _ := f.svc.TickCron(ctx); len(fired) != 0 {
		t.Fatalf("未到点不应触发（本地 08:59）")
	}
	*f.now = want
	fired, err := f.svc.TickCron(ctx)
	if err != nil || len(fired) != 1 {
		t.Fatalf("本地 09:00 应触发: %v %v", fired, err)
	}
	// 触发后 next 推进到次日本地 09:00 = UTC 01:00（DST-free 区稳定 +8h）。
	jobs, _ := f.svc.CronJobs(ctx)
	nextWant := time.Date(2026, 11, 14, 1, 0, 0, 0, time.UTC)
	if !jobs[0].NextFireAt.Equal(nextWant) {
		t.Fatalf("next_fire 推进须同区口径: %v", jobs[0].NextFireAt.UTC())
	}
}

// TestCronJobZoneValidation M1：拒 "Local" 与乱串（不可加载）；空 = UTC 现状兼容。
func TestCronJobZoneValidation(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	base := CronJobInput{
		Name: "tz", Tenant: "tn1", Actor: "op-1", Target: testTarget,
		CommandType: 203, Payload: `{"type":203,"targetRoom":"群","receivedContent":"x"}`,
		CronExpr: "0 9 * * *",
	}
	for _, bad := range []string{"Local", "Not/AZone", "utc+8", "Shanghai"} {
		in := base
		in.Timezone = bad
		_, err := f.svc.CreateCronJob(ctx, in)
		if err == nil || !strings.Contains(err.Error(), "timezone") {
			t.Fatalf("时区 %q 须拒绝: %v", bad, err)
		}
		var inputErr *CronInputError
		if !asCronInputError(err, &inputErr) {
			t.Fatalf("时区拒绝须为输入错误（400 口径）: %T", err)
		}
	}
	// 空 = UTC（现状兼容，行为零变化）。
	in := base
	job, err := f.svc.CreateCronJob(ctx, in)
	if err != nil || job.Timezone != "UTC" {
		t.Fatalf("空时区须回落 UTC: %v %v", job.Timezone, err)
	}
	if want := time.Date(2026, 11, 3, 9, 0, 0, 0, time.UTC); !job.NextFireAt.Equal(want) {
		t.Fatalf("UTC 任务 next_fire 现状口径: %v", job.NextFireAt.UTC())
	}
	// 显式 "UTC" 与空等价；合法 IANA 区接受。
	in.Timezone = "UTC"
	if _, err = f.svc.CreateCronJob(ctx, in); err != nil {
		t.Fatal(err)
	}
	in.Timezone = "America/New_York"
	if _, err = f.svc.CreateCronJob(ctx, in); err != nil {
		t.Fatalf("合法 IANA 区须接受: %v", err)
	}
}

func asCronInputError(err error, target **CronInputError) bool {
	if e, ok := err.(*CronInputError); ok {
		*target = e
		return true
	}
	return false
}

// TestCronDSTNonexistentTimeDeferred M2：2026-03-08 America/New_York 春跳缺口
// （02:00→03:00）内计划 02:30 → 实际触发 03:00 本地（缺口终点第一个存在整分）
// + cron_dst_skipped 审计。
func TestCronDSTNonexistentTimeDeferred(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	*f.now = time.Date(2026, 3, 7, 12, 0, 0, 0, time.UTC)
	job, err := f.svc.CreateCronJob(ctx, CronJobInput{
		Name: "缺口顺延", Tenant: "tn1", Actor: "op-1", Target: testTarget,
		CommandType: 203, Payload: `{"type":203,"targetRoom":"群","receivedContent":"x"}`,
		CronExpr: "30 2 8 3 *", Timezone: "America/New_York",
	})
	if err != nil {
		t.Fatalf("创建失败: %v", err)
	}
	// 计划墙钟 02:30 不存在 → 顺延 03:00 EDT = 07:00Z。
	want := time.Date(2026, 3, 8, 7, 0, 0, 0, time.UTC)
	if !job.NextFireAt.Equal(want) {
		t.Fatalf("缺口时刻须顺延至缺口终点（本地 03:00 = 07:00Z）: %v", job.NextFireAt.UTC())
	}
	kinds := zoneAuditKinds(t, f)
	if _, ok := kinds["cron_dst_skipped"]; !ok {
		t.Fatalf("创建即须落 cron_dst_skipped 审计: %v", kinds)
	}
	// 到缺口终点触发一次。
	*f.now = want
	fired, err := f.svc.TickCron(ctx)
	if err != nil || len(fired) != 1 {
		t.Fatalf("缺口终点应触发: %v %v", fired, err)
	}
	// 落库恒绝对纪元毫秒（TestCronNextFireStoredAsUTC 另锁；此处抽查推进值）。
	jobs, _ := f.svc.CronJobs(ctx)
	if !jobs[0].NextFireAt.After(want) {
		t.Fatalf("触发后 next_fire 须推进: %v", jobs[0].NextFireAt)
	}
}

// TestCronDSTAmbiguousFirstOccurrence M2：2026-11-01 America/New_York 秋跳
// （02:00→01:00 重复）本地 01:30 出现两次 → 取首次出现（EDT -04:00 = 05:30Z，
// 非 EST -05:00 = 06:30Z）+ cron_dst_ambiguous 审计。
func TestCronDSTAmbiguousFirstOccurrence(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	*f.now = time.Date(2026, 10, 30, 12, 0, 0, 0, time.UTC)
	job, err := f.svc.CreateCronJob(ctx, CronJobInput{
		Name: "重复取首次", Tenant: "tn1", Actor: "op-1", Target: testTarget,
		CommandType: 203, Payload: `{"type":203,"targetRoom":"群","receivedContent":"x"}`,
		CronExpr: "30 1 1 11 *", Timezone: "America/New_York",
	})
	if err != nil {
		t.Fatalf("创建失败: %v", err)
	}
	first := time.Date(2026, 11, 1, 5, 30, 0, 0, time.UTC)  // 01:30 EDT
	second := time.Date(2026, 11, 1, 6, 30, 0, 0, time.UTC) // 01:30 EST
	if !job.NextFireAt.Equal(first) {
		t.Fatalf("重复墙钟须取首次出现（05:30Z EDT）: %v（第二次=%v）", job.NextFireAt.UTC(), second)
	}
	kinds := zoneAuditKinds(t, f)
	if _, ok := kinds["cron_dst_ambiguous"]; !ok {
		t.Fatalf("创建即须落 cron_dst_ambiguous 审计: %v", kinds)
	}
	// 首次出现触发；幂等键绑定绝对毫秒（两次出现自然不同键，无重放碰撞）。
	*f.now = first
	fired, err := f.svc.TickCron(ctx)
	if err != nil || len(fired) != 1 {
		t.Fatalf("首次出现应触发: %v %v", fired, err)
	}
	// 幂等重放：回拨 next_fire 到同一计划时刻再 Tick → 重放同 commandId。
	cmdID := fired[0]
	f.finish(t, cmdID)
	jobs, _ := f.svc.CronJobs(ctx)
	if err := f.db.UpdateCronJobFire(ctx, jobs[0].JobID, jobs[0].LastCommandID, jobs[0].LastFireAt.Time, first); err != nil {
		t.Fatal(err)
	}
	firedAgain, err := f.svc.TickCron(ctx)
	if err != nil || len(firedAgain) != 1 || firedAgain[0] != cmdID {
		t.Fatalf("同一计划时刻重 Tick 须幂等重放: %v %v", firedAgain, err)
	}
}

// TestCronNextFireStoredAsUTC M2：next_fire 落库恒绝对纪元毫秒（UTC 时刻），
// 永不存本地墙钟；读回同一时刻。
func TestCronNextFireStoredAsUTC(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	*f.now = time.Date(2026, 11, 12, 16, 30, 0, 0, time.UTC)
	job, err := f.svc.CreateCronJob(ctx, CronJobInput{
		Name: "落库UTC", Tenant: "tn1", Actor: "op-1", Target: testTarget,
		CommandType: 203, Payload: `{"type":203,"targetRoom":"群","receivedContent":"x"}`,
		CronExpr: "0 9 * * *", Timezone: "Asia/Shanghai",
	})
	if err != nil {
		t.Fatal(err)
	}
	wantMs := time.Date(2026, 11, 13, 1, 0, 0, 0, time.UTC).UnixMilli()
	rows, err := f.db.QueryDump(ctx, `SELECT next_fire_ms, timezone FROM cron_jobs WHERE job_id=?`, job.JobID)
	if err != nil || len(rows) != 1 {
		t.Fatalf("读 cron_jobs 失败: %v %v", rows, err)
	}
	if rows[0][0] != itoa64(wantMs) {
		t.Fatalf("next_fire_ms 须为绝对纪元毫秒 %d, got %s", wantMs, rows[0][0])
	}
	if rows[0][1] != "Asia/Shanghai" {
		t.Fatalf("timezone 列须落声明区: %s", rows[0][1])
	}
	// 触发推进后再次核对（advance 后仍绝对毫秒）。
	*f.now = time.UnixMilli(wantMs)
	if _, err := f.svc.TickCron(ctx); err != nil {
		t.Fatal(err)
	}
	rows, err = f.db.QueryDump(ctx, `SELECT next_fire_ms FROM cron_jobs WHERE job_id=?`, job.JobID)
	if err != nil || len(rows) != 1 {
		t.Fatal(rows, err)
	}
	nextWant := time.Date(2026, 11, 14, 1, 0, 0, 0, time.UTC)
	if rows[0][0] != itoa64(nextWant.UnixMilli()) {
		t.Fatalf("推进后 next_fire_ms 须为 %d, got %s", nextWant.UnixMilli(), rows[0][0])
	}
	// 读回与存储同一时刻（GetCronJob → NextFireAt）。
	got, ok, err := f.db.GetCronJob(ctx, job.JobID)
	if err != nil || !ok || !got.NextFireAt.Equal(nextWant) {
		t.Fatalf("读回漂移: %v %v %v", got.NextFireAt, nextWant, err)
	}
}

func itoa64(v int64) string { return strconv.FormatInt(v, 10) }
