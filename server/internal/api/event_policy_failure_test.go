package api

import (
	"context"
	"encoding/json"
	"testing"
)

func TestEventCallbackPolicyUnavailableDoesNotEnable(t *testing.T) {
	for _, failure := range []string{"corrupt", "missing-table", "closed-db"} {
		t.Run(failure, func(t *testing.T) {
			s, db := newEventsServer(t)
			ctx := context.Background()
			setEventSwitches(t, db, false, false)
			switch failure {
			case "corrupt":
				if _, e := db.Exec(ctx, `UPDATE admin_settings SET value='not-json' WHERE key='event_callback_config'`); e != nil {
					t.Fatal(e)
				}
			case "missing-table":
				if _, e := db.Exec(ctx, `DROP TABLE admin_settings`); e != nil {
					t.Fatal(e)
				}
			case "closed-db":
				db.Close()
			}
			cfg := s.eventCallbackSettings(ctx)
			if cfg.PushEventCallback || cfg.PushImage {
				t.Fatal("unavailable policy enabled callback")
			}
			ok, e := s.HandleDeviceEvent(ctx, "synthetic", json.RawMessage(`{"type":102,"groupName":"synthetic"}`))
			if ok || e != nil {
				t.Fatalf("unavailable policy admitted %v %v", ok, e)
			}
		})
	}
}
func TestEventCallbackMissingKeyKeepsLegacyDefault(t *testing.T) {
	s, _ := newEventsServer(t)
	cfg := s.eventCallbackSettings(context.Background())
	if !cfg.PushEventCallback || cfg.PushImage {
		t.Fatal("missing key default changed")
	}
}
