package admin

import (
	"cn.worktool.open/server/internal/scheduler"
	"context"
	"encoding/json"
	"net/http"
	"sync"
	"testing"
)

func TestBreakerSettingsPersistenceFailureDoesNotPublish(t *testing.T) {
	for _, table := range []string{"admin_settings", "audit_log"} {
		t.Run(table, func(t *testing.T) {
			f := newFixture(t)
			before := f.s.pipeline.Breaker().Config()
			if _, err := f.s.db.Exec(context.Background(), "CREATE TRIGGER fail_breaker BEFORE INSERT ON "+table+" BEGIN SELECT RAISE(ABORT,'test failure'); END"); err != nil {
				t.Fatal(err)
			}
			st, _ := f.call(t, http.MethodPut, "/api/v1/admin/settings/breaker", `{"windowSeconds":600,"minSamples":20,"threshold":0.8,"cooldownSeconds":120,"closeSamples":5}`, true)
			if st != 500 {
				t.Fatalf("status=%d", st)
			}
			if got := f.s.pipeline.Breaker().Config(); got != before {
				t.Fatalf("uncommitted published: %v", got)
			}
			_, found, err := f.s.settingGet(context.Background(), settingsKeyBreaker)
			if err != nil || found {
				t.Fatalf("partial setting %v %v", found, err)
			}
		})
	}
}
func TestBreakerSettingsConcurrentPersistenceMatchesRuntime(t *testing.T) {
	f := newFixture(t)
	var wg sync.WaitGroup
	for _, body := range []string{`{"windowSeconds":600,"minSamples":20,"threshold":0.8,"cooldownSeconds":120,"closeSamples":5}`, `{"windowSeconds":900,"minSamples":30,"threshold":0.6,"cooldownSeconds":180,"closeSamples":6}`} {
		wg.Add(1)
		go func(body string) {
			defer wg.Done()
			st, _ := f.call(t, http.MethodPut, "/api/v1/admin/settings/breaker", body, true)
			if st != 200 {
				t.Errorf("status=%d", st)
			}
		}(body)
	}
	wg.Wait()
	raw, found, err := f.s.settingGet(context.Background(), settingsKeyBreaker)
	if err != nil || !found {
		t.Fatalf("missing setting %v", err)
	}
	var persisted scheduler.BreakerConfig
	if err := json.Unmarshal([]byte(raw), &persisted); err != nil {
		t.Fatal(err)
	}
	if got := f.s.pipeline.Breaker().Config(); got != persisted {
		t.Fatalf("runtime=%v persisted=%v", got, persisted)
	}
	if err := f.s.ApplyPersistedSettings(context.Background()); err != nil {
		t.Fatal(err)
	}
	if f.s.pipeline.Breaker().Config() != persisted {
		t.Fatal("restart mismatch")
	}
}
