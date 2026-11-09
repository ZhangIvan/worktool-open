package main

// Real cmd/server assembly, restricted to ephemeral synthetic acceptance.
import (
	"cn.worktool.open/server/internal/api"
	"cn.worktool.open/server/internal/config"
	"cn.worktool.open/server/internal/gateway"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"time"
)

const syntheticDevice = "synthetic-retention-device"

func assembleControlledRetention(ctx context.Context, cfg config.Config, db *sqlite.DB, srv *api.Server, hub *gateway.Hub) (*sqlite.QueryRetention, error) {
	if !cfg.ControlledQueryRetentionSynthetic {
		return nil, nil
	}
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	file, err := os.Open(filepath.Join(cfg.AdminUIDir, "index.html"))
	if err != nil {
		return nil, errors.New("controlled D2 requires readable Admin index.html")
	}
	info, statErr := file.Stat()
	closeErr := file.Close()
	if statErr != nil || closeErr != nil || !info.Mode().IsRegular() {
		return nil, errors.New("controlled D2 requires regular Admin index.html")
	}
	if srv == nil || hub == nil || srv.Outbox == nil || srv.Pipeline == nil {
		return nil, errors.New("incomplete controlled D2 assembly")
	}
	key := make([]byte, 32)
	if _, err := rand.Read(key); err != nil {
		return nil, err
	}
	q, err := db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: time.Now().UTC(), Digest: func(body []byte) (string, error) {
		mac := hmac.New(sha256.New, key)
		_, _ = mac.Write(body)
		return hex.EncodeToString(mac.Sum(nil)), nil
	}})
	if err != nil {
		return nil, err
	}
	if err = q.ValidateAssembly(db); err != nil {
		return nil, err
	}
	if err = hub.EnableSyntheticReliableIngest(ctx, "synthetic-controlled-retention", map[string]string{syntheticDevice: "synthetic-incarnation"}, sqlite.DefaultReliableLimits(), srv.HandleEventFrameItemsTx); err != nil {
		return nil, err
	}
	if err = srv.EnableSyntheticQueryRetention(q); err != nil {
		return nil, err
	}
	return q, nil
}
func runControlledRetention(ctx context.Context, hub *gateway.Hub, interval time.Duration) error {
	if interval <= 0 {
		return errors.New("invalid controlled lifecycle interval")
	}
	tick := time.NewTicker(interval)
	defer tick.Stop()
	for {
		if err := controlledRetentionTick(ctx, hub); err != nil {
			return err
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-tick.C:
		}
	}
}
func controlledRetentionTick(ctx context.Context, hub *gateway.Hub) error {
	if err := hub.SweepSyntheticQueryRetention(ctx); err != nil {
		return err
	}
	_, err := hub.ProcessSyntheticReliableBatch(ctx, 32)
	return err
}

func seedControlledRetention(ctx context.Context, db *sqlite.DB, q *sqlite.QueryRetention) error {
	now := time.Now().UTC()
	if err := db.RegisterDevicePair(ctx, sqlite.Device{DeviceID: syntheticDevice, DeviceName: "Synthetic D2 acceptance", Status: "active", TokenVersion: 1, TokenHash: "synthetic-unusable-token", Ed25519PublicKey: "synthetic-unusable-key", DeviceX25519Public: "synthetic-unusable-x", PairedAt: now, UpdatedAt: now}, sqlite.Session{SessionID: "synthetic-retention-session", DeviceID: syntheticDevice, State: "closed", CreatedAt: now}); err != nil {
		return err
	}
	owner, found, err := db.CurrentPairingOwnerTx(ctx, nil, syntheticDevice)
	if err != nil || !found {
		return fmt.Errorf("synthetic owner missing: %v", err)
	}
	ownerCtx := sqlite.WithPairingOwner(ctx, owner)
	for _, item := range []struct {
		id       string
		typ      int
		body     string
		terminal bool
	}{
		{"synthetic-query-profile", 503, `{"type":503,"name":"Synthetic Person","corporation":"Synthetic Corp","alias":"","gender":"","job":"","phone":"","showName":"Synthetic Person","sumInfo":"","workSign":""}`, true},
		{"synthetic-query-corps", 506, `{"type":506,"corpList":["Synthetic Corp"]}`, true},
		{"synthetic-query-customers", 507, `{"type":507,"nameList":["Synthetic Customer"]}`, false},
	} {
		c := sqlite.Command{CommandID: item.id, Target: syntheticDevice, CommandType: item.typ, Payload: fmt.Sprintf(`{"type":%d}`, item.typ), State: "running", RiskClass: "L0", CreatedAt: now}
		if err := db.InsertCommand(ctx, nil, c); err != nil {
			return err
		}
		if _, err := q.Admit(ownerCtx, syntheticDevice, item.id, json.RawMessage(item.body), now); err != nil {
			return err
		}
		if item.terminal {
			c.State = "succeeded"
			c.TerminalState = sql.NullString{String: "succeeded", Valid: true}
			c.TerminalAt = sql.NullTime{Time: now, Valid: true}
			if err := db.UpdateCommandState(ctx, nil, c); err != nil {
				return err
			}
			if _, err := q.Record(ctx, syntheticDevice, item.id, now, false); err != nil {
				return err
			}
		}
	}
	return nil
}

type denySyntheticNetwork struct{}

func (denySyntheticNetwork) RoundTrip(*http.Request) (*http.Response, error) {
	return nil, errors.New("synthetic acceptance forbids outbound network")
}
func controlledCallbackClient(enabled bool) *http.Client {
	if !enabled {
		return nil
	}
	return &http.Client{Transport: denySyntheticNetwork{}, Timeout: time.Second}
}
func controlledAdminHandler(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// Only policy switches may mutate this isolated acceptance fixture.
		// In particular callback test, token issuance, pairing and device actions are blocked.
		if r.Method != http.MethodGet && r.Method != http.MethodHead && !(r.Method == http.MethodPut && (r.URL.Path == "/api/v1/admin/settings/query-retention" || r.URL.Path == "/api/v1/admin/settings/event-callbacks")) {
			http.Error(w, "synthetic acceptance route disabled", http.StatusForbidden)
			return
		}

		next.ServeHTTP(w, r)
	})
}
