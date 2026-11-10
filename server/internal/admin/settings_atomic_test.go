package admin

import (
	"cn.worktool.open/server/internal/scheduler"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestSettingsAtomicAuditFailure(t *testing.T) {
	for _, tc := range []struct{ path, key, body string }{
		{"guard", settingsKeyGuard, `{"l1WindowSeconds":120,"l1MaxPerTx":5,"whitelistDefaultDeny":true}`},
		{"encryption", settingsKeyEncryption, `{"enabled":true}`},
		{"event-callbacks", settingsKeyEventCallbacks, `{"pushEventCallback":false}`},
	} {
		for _, table := range []string{"admin_settings", "audit_log"} {
			t.Run(tc.path+"/"+table, func(t *testing.T) {
				f := newFixture(t)
				before := f.s.pipeline.GuardConfig()
				if _, e := f.s.db.Exec(context.Background(), "CREATE TRIGGER fail_settings BEFORE INSERT ON "+table+" BEGIN SELECT RAISE(ABORT,'synthetic failure'); END"); e != nil {
					t.Fatal(e)
				}
				st, _ := f.call(t, http.MethodPut, "/api/v1/admin/settings/"+tc.path, tc.body, true)
				if st != 500 {
					t.Fatal(st)
				}
				if f.s.pipeline.GuardConfig() != before {
					t.Fatal("runtime published before durable audit")
				}
				_, found, e := f.s.settingGet(context.Background(), tc.key)
				if e != nil || found {
					t.Fatalf("partial setting %v %v", found, e)
				}
			})
		}
	}
}
func TestGuardConcurrentPersistenceAndRestartMatchesRuntime(t *testing.T) {
	f := newFixture(t)
	var wg sync.WaitGroup
	for _, body := range []string{`{"l1WindowSeconds":120,"l1MaxPerTx":5,"whitelistDefaultDeny":true}`, `{"l1WindowSeconds":180,"l1MaxPerTx":7,"whitelistDefaultDeny":false}`} {
		wg.Add(1)
		go func(b string) {
			defer wg.Done()
			st, _ := f.call(t, http.MethodPut, "/api/v1/admin/settings/guard", b, true)
			if st != 200 {
				t.Errorf("status=%d", st)
			}
		}(body)
	}
	wg.Wait()
	raw, _, e := f.s.settingGet(context.Background(), settingsKeyGuard)
	if e != nil {
		t.Fatal(e)
	}
	var want scheduler.GuardConfig
	if e = json.Unmarshal([]byte(raw), &want); e != nil {
		t.Fatal(e)
	}
	if f.s.pipeline.GuardConfig() != want {
		t.Fatal("runtime differs from durable")
	}
	f.s.pipeline.SetGuardConfig(scheduler.DefaultGuardConfig())
	if e = f.s.ApplyPersistedSettings(context.Background()); e != nil {
		t.Fatal(e)
	}
	if f.s.pipeline.GuardConfig() != want {
		t.Fatal("restart differs")
	}
}
func TestEncryptionSettingConsumerAndCorruption(t *testing.T) {
	f := newFixture(t)
	st, b := f.call(t, http.MethodPut, "/api/v1/admin/settings/encryption", `{"enabled":true}`, true)
	if st != 200 || b["enforced"] != true {
		t.Fatal(st, b)
	}
	required, e := f.s.db.EncryptionRequired(context.Background())
	if e != nil || !required {
		t.Fatal("gateway consumer did not read setting")
	}
	if e = f.s.ApplyPersistedSettings(context.Background()); e != nil {
		t.Fatal(e)
	}
	if _, e = f.s.db.Exec(context.Background(), `UPDATE admin_settings SET value='corrupt' WHERE key='comm_encryption_enabled'`); e != nil {
		t.Fatal(e)
	}
	if e = f.s.ApplyPersistedSettings(context.Background()); e == nil {
		t.Fatal("startup silently downgraded")
	}
	st, _ = f.call(t, http.MethodGet, "/api/v1/admin/settings", "", true)
	if st != 500 {
		t.Fatal("corruption projected as disabled", st)
	}
}

func TestAdminUnavailableCommandsRejectRealAndDryRun(t *testing.T) {
	f := newFixture(t)
	for _, typ := range []int{215, 216, 217, 231, 232, 241, 242} {
		for _, dry := range []bool{false, true} {
			st, b := f.call(t, http.MethodPost, "/api/v1/admin/commands", fmt.Sprintf(`{"target":"dev-x-00000001","type":%d,"params":{},"dryRun":%t}`, typ, dry), true)
			if st != 400 || !strings.Contains(fmt.Sprint(b), "COMMAND_UNAVAILABLE") {
				t.Fatalf("type%d dry%v status%d %v", typ, dry, st, b)
			}
		}
	}
	rows, e := f.s.db.CommandsByState(context.Background(), "queued")
	if e != nil || len(rows) != 0 {
		t.Fatal("unavailable command inserted")
	}
}
func TestCallbackUnavailableProjectionAndPartialUpdateRefused(t *testing.T) {
	f := newFixture(t)
	if e := f.s.settingPut(context.Background(), settingsKeyEventCallbacks, "corrupt"); e != nil {
		t.Fatal(e)
	}
	st, b := f.call(t, http.MethodGet, "/api/v1/admin/settings", "", true)
	if st != 200 {
		t.Fatal(st)
	}
	cfg := b["eventCallbacks"].(map[string]any)
	if cfg["source"] != "unavailable" || cfg["pushEventCallback"] != false || cfg["pushImage"] != false {
		t.Fatal(cfg)
	}
	st, _ = f.call(t, http.MethodPut, "/api/v1/admin/settings/event-callbacks", `{"pushImage":true}`, true)
	if st != 503 {
		t.Fatal("partial update guessed unavailable policy", st)
	}
	st, _ = f.call(t, http.MethodPut, "/api/v1/admin/settings/event-callbacks", `{"pushImage":false,"pushEventCallback":false}`, true)
	if st != 200 {
		t.Fatal("explicit complete repair rejected", st)
	}
}

func TestPersistedGuardInvalidBoundsRejectWithoutRuntimeMutation(t *testing.T) {
	for _, raw := range []string{`not-json`, `{}`, `{"L1Window":0,"L1MaxPerTx":5}`, `{"L1Window":-1,"L1MaxPerTx":5}`, `{"L1Window":9999999999999,"L1MaxPerTx":5}`, `{"L1Window":1000000000,"L1MaxPerTx":0}`, `{"L1Window":1000000000,"L1MaxPerTx":1001}`} {
		t.Run(raw, func(t *testing.T) {
			f := newFixture(t)
			before := scheduler.GuardConfig{L1Window: time.Minute, L1MaxPerTx: 7, WhitelistDefaultDeny: true}
			f.s.pipeline.SetGuardConfig(before)
			if e := f.s.settingPut(context.Background(), settingsKeyGuard, raw); e != nil {
				t.Fatal(e)
			}
			if e := f.s.ApplyPersistedSettings(context.Background()); e == nil {
				t.Fatal("invalid guard accepted")
			}
			if f.s.pipeline.GuardConfig() != before {
				t.Fatal("failed startup weakened prior runtime guard")
			}
		})
	}
}

func TestGuardSettingsReadFailureNeverShowsDefaults(t *testing.T) {
	for _, bad := range []string{"{", "{}", `{"L1Window":1,"L1MaxPerTx":10}`, "missing-table"} {
		t.Run(bad, func(t *testing.T) {
			f := newFixture(t)
			ctx := context.Background()
			if bad == "missing-table" {
				if _, e := f.s.db.Exec(ctx, `DROP TABLE admin_settings`); e != nil {
					t.Fatal(e)
				}
			} else {
				if _, e := f.s.db.Exec(ctx, `INSERT INTO admin_settings(key,value,updated_ms)VALUES(?,?,1)`, settingsKeyGuard, bad); e != nil {
					t.Fatal(e)
				}
			}
			st, out := f.call(t, "GET", "/api/v1/admin/settings", "", true)
			if st != 503 || out["guard"] != nil {
				t.Fatal(st, out)
			}
		})
	}
	f := newFixture(t)
	st, out := f.call(t, "GET", "/api/v1/admin/settings", "", true)
	if st != 200 || out["guard"].(map[string]any)["source"] != "default" {
		t.Fatal(st, out)
	}
}
func TestQuery239CatalogDisabledVisible(t *testing.T) {
	f := newFixture(t)
	st, out := f.call(t, "GET", "/api/v1/admin/catalog", "", true)
	if st != 200 {
		t.Fatal(st)
	}
	for _, raw := range out["commands"].([]any) {
		item := raw.(map[string]any)
		if item["type"] == float64(239) {
			if item["runtimeAvailable"] != false || item["runtimeReason"] == "" {
				t.Fatal(item)
			}
			return
		}
	}
	t.Fatal("239 missing")
}
