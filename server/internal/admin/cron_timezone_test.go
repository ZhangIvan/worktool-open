// T3.8 管理面透传锁测：创建端点 timezone 字段透传 scheduler 校验门
// （Local/乱串 400；合法 IANA 接受且投影回显），列表投影带时区与本地墙钟。
package admin

import (
	"net/http"
	"testing"
)

func TestCronJobTimezoneAdminPassthrough(t *testing.T) {
	f := newFixture(t)
	const body = `{"name":"tz","target":"dev-tz-00000001","type":203,"params":{"targetRoom":"g","receivedContent":"x"},"cronExpr":"0 9 * * *","timezone":`
	// 拒 Local / 乱串（scheduler 校验门经 CronInputError → 400 INVALID_CRON_INPUT）。
	for _, bad := range []string{`"Local"`, `"Not/AZone"`} {
		st, out := f.call(t, http.MethodPost, "/api/v1/admin/cron-jobs", body+bad+"}", true)
		if st != http.StatusBadRequest {
			t.Fatalf("timezone %s 须 400: %d %v", bad, st, out)
		}
	}
	// 合法 IANA 接受：job 投影带 timezone + 本地墙钟（上海 09:00 = UTC+8）。
	st, out := f.call(t, http.MethodPost, "/api/v1/admin/cron-jobs", body+`"Asia/Shanghai"}`, true)
	if st != http.StatusCreated {
		t.Fatalf("合法时区创建失败: %d %v", st, out)
	}
	job := out["job"].(map[string]any)
	if job["timezone"] != "Asia/Shanghai" {
		t.Fatalf("job 投影须带时区: %v", job["timezone"])
	}
	if local, _ := job["nextFireLocal"].(string); local != "2026-11-04T09:00:00+08:00" {
		t.Fatalf("本地墙钟投影（创建 now=2026-11-03T12:00Z → 次日上海 09:00）: %q", local)
	}
	// 列表投影同口径。
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/cron-jobs", "", true)
	if st != http.StatusOK {
		t.Fatal(st)
	}
	jobs := out["jobs"].([]any)
	if len(jobs) != 1 {
		t.Fatalf("列表行数: %d", len(jobs))
	}
	row := jobs[0].(map[string]any)
	if row["timezone"] != "Asia/Shanghai" || row["nextFireLocal"] == "" {
		t.Fatalf("列表投影缺时区: %v", row)
	}
}
