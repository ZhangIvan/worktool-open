package admin

import (
	"context"
	"net/http"
	"testing"
	"time"
)

func TestConfigReconcileHonorsUncertainPublication(t *testing.T) {
	f := newFixture(t)
	f.s.breakerSettingsUncertain = true
	before, _, err := f.db.GetConfigState(context.Background(), "guard")
	if err != nil {
		t.Fatal(err)
	}
	status, _ := f.call(t, http.MethodPost, "/api/v1/admin/settings/guard/reconcile", "", true)
	if status != http.StatusServiceUnavailable {
		t.Fatalf("uncertain configuration must not be replayed or confirmed: status=%d", status)
	}
	after, _, err := f.db.GetConfigState(context.Background(), "guard")
	if err != nil || after != before {
		t.Fatalf("refusal mutated metadata: %v %+v %+v", err, before, after)
	}
}

func TestConfigReconcileSharesPublicationLock(t *testing.T) {
	f := newFixture(t)
	f.s.breakerSettingsMu.Lock()
	locked := true
	defer func() {
		if locked {
			f.s.breakerSettingsMu.Unlock()
		}
	}()
	started := make(chan struct{})
	done := make(chan int, 1)
	go func() {
		close(started)
		status, _ := f.call(t, http.MethodPost, "/api/v1/admin/settings/guard/reconcile", "", true)
		done <- status
	}()
	<-started
	select {
	case status := <-done:
		t.Fatalf("reconcile bypassed the live setting publication lock: %d", status)
	case <-time.After(100 * time.Millisecond):
	}
	f.s.breakerSettingsMu.Unlock()
	locked = false
	select {
	case status := <-done:
		if status != http.StatusOK {
			t.Fatal(status)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("reconcile did not resume after publication completed")
	}
}
