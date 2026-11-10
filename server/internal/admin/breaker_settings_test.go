// S5 熔断参数读回/调整回归（2026-11-10）：GET settings 实时值+source；
// PUT settings/breaker 校验/即时应用/持久化/审计；越界整体拒绝；启动重放。
package admin

import (
	"context"
	"net/http"
	"testing"
	"time"

	"cn.worktool.open/server/internal/scheduler"
)

func schedulerDefaultBreaker() scheduler.BreakerConfig {
	return scheduler.BreakerConfig{Window: 5 * time.Minute, MinSamples: 8, Threshold: 0.5, Cooldown: 60 * time.Second, CloseSamples: 3}
}

func TestBreakerSettingsReadbackAndAdjust(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()

	// 默认：source=default，实时参数=默认值
	st, b := f.call(t, http.MethodGet, "/api/v1/admin/settings", "", true)
	if st != http.StatusOK {
		t.Fatalf("设置 status=%d", st)
	}
	br, _ := b["breaker"].(map[string]any)
	if br["source"] != "default" || br["minSamples"].(float64) != 8 || br["threshold"].(float64) != 0.5 {
		t.Fatalf("默认 breaker 应 default 8/0.5：%v", br)
	}

	// 合法调整：即时应用 + 持久化
	st, b = f.call(t, http.MethodPut, "/api/v1/admin/settings/breaker",
		`{"windowSeconds":600,"minSamples":20,"threshold":0.8,"cooldownSeconds":120,"closeSamples":5}`, true)
	if st != http.StatusOK || b["applied"] != true {
		t.Fatalf("breaker 更新应 200 applied，got %d %v", st, b)
	}
	st, b = f.call(t, http.MethodGet, "/api/v1/admin/settings", "", true)
	br, _ = b["breaker"].(map[string]any)
	if br["source"] != "persisted" || br["windowSeconds"].(float64) != 600 ||
		br["minSamples"].(float64) != 20 || br["threshold"].(float64) != 0.8 ||
		br["cooldownSeconds"].(float64) != 120 || br["closeSamples"].(float64) != 5 {
		t.Fatalf("更新后 breaker 应 persisted 600/20/0.8/120/5：%v", br)
	}

	// 进程内实时值确实生效（经 pipeline.Breaker().Config() 读回）
	if cfg := f.s.pipeline.Breaker().Config(); cfg.MinSamples != 20 || cfg.Threshold != 0.8 {
		t.Fatalf("实时熔断参数未生效：%v", cfg)
	}

	// 启动重放（ApplyPersistedSettings）恢复调整值
	f.s.pipeline.Breaker().SetConfig(schedulerDefaultBreaker())
	if err := f.s.ApplyPersistedSettings(ctx); err != nil {
		t.Fatalf("重放失败：%v", err)
	}
	if cfg := f.s.pipeline.Breaker().Config(); cfg.MinSamples != 20 {
		t.Fatalf("重放后应恢复 minSamples=20：%v", cfg)
	}

	// 越界整体拒绝（任一参数越界 400，不半应用）
	for _, bad := range []string{
		`{"windowSeconds":5,"minSamples":20,"threshold":0.8,"cooldownSeconds":120,"closeSamples":5}`,
		`{"windowSeconds":600,"minSamples":0,"threshold":0.8,"cooldownSeconds":120,"closeSamples":5}`,
		`{"windowSeconds":600,"minSamples":20,"threshold":1.5,"cooldownSeconds":120,"closeSamples":5}`,
		`{"windowSeconds":600,"minSamples":20,"threshold":0.8,"cooldownSeconds":1,"closeSamples":5}`,
		`{"windowSeconds":600,"minSamples":20,"threshold":0.8,"cooldownSeconds":120,"closeSamples":0}`,
	} {
		if st, _ := f.call(t, http.MethodPut, "/api/v1/admin/settings/breaker", bad, true); st != http.StatusBadRequest {
			t.Fatalf("越界 breaker 应 400：%s → %d", bad, st)
		}
	}
	// 越界拒绝后实时值保持上次合法调整
	if cfg := f.s.pipeline.Breaker().Config(); cfg.MinSamples != 20 {
		t.Fatalf("越界拒绝不应改变实时值：%v", cfg)
	}
}
