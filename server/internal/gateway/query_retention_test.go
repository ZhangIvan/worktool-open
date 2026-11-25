package gateway

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"testing"
	"time"
)

// Exercises the admission validator called before inbox ACK, without sockets.
func TestQueryRetentionGatewayAdmissionValidation(t *testing.T) {
	ctx := context.Background()
	db, e := sqlite.OpenMem()
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	now := time.Unix(1800000000, 0)
	e = db.RegisterDevicePair(ctx, sqlite.Device{DeviceID: "device-9f2c7b41", RobotID: "synthetic-query-owner", Ed25519PublicKey: "synthetic-query-key", TokenHash: "synthetic-query-hash", TokenVersion: 1, Status: "active", PairedAt: now, UpdatedAt: now}, sqlite.Session{SessionID: "synthetic-query-session", DeviceID: "device-9f2c7b41", CreatedAt: now})
	if e != nil {
		t.Fatal(e)
	}
	owner, trusted, e := db.CurrentPairingOwnerTx(ctx, nil, "device-9f2c7b41")
	if e != nil || !trusted {
		t.Fatal("missing fixture pairing owner", e)
	}
	ctx = sqlite.WithPairingOwner(ctx, owner)
	q, e := db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if e != nil {
		t.Fatal(e)
	}
	e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "query", Target: "device-9f2c7b41", CommandType: 506, Payload: `{"messageId":"request"}`, State: "execution_unknown", CreatedAt: now})
	if e != nil {
		t.Fatal(e)
	}
	h := New(db, nil, nil, nil)
	h.SetNow(func() time.Time { return now })
	if e = h.EnableSyntheticReliableIngest(ctx, "synthetic", map[string]string{"device-9f2c7b41": "synthetic-incarnation"}, sqlite.DefaultReliableLimits(), func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error) { return 0, nil }); e != nil {
		t.Fatal(e)
	}
	if e = h.EnableSyntheticQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	for _, tc := range []struct {
		name, id, payload string
		token             int64
		want              bool
	}{
		{"valid", "query", `[{"type":506,"corpList":[],"messageId":"request"}]`, 1, true},
		{"wrong-type", "query", `[{"type":507,"nameList":[]}]`, 1, false},
		{"unbound", "", `[{"type":506,"corpList":[]}]`, 1, false},
		{"forged-mid", "query", `[{"type":506,"corpList":[],"messageId":"forged"}]`, 1, false},
		{"stale-token", "query", `[{"type":506,"corpList":[]}]`, 2, false},
		{"multi-body", "query", `[{"type":506,"corpList":[]},{"type":506,"corpList":[]}]`, 1, false},
		{"unknown-field", "query", `[{"type":506,"corpList":[],"rawMsg":"private"}]`, 1, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			tx, e := db.Tx(ctx)
			if e != nil {
				t.Fatal(e)
			}
			defer tx.Rollback()
			ev := &wire.ReliableEvent{ReliableBinding: wire.ReliableBinding{DeviceID: "device-9f2c7b41", CommandID: tc.id, TokenVersion: tc.token, Purpose: "report"}, Payload: json.RawMessage(tc.payload)}
			e = h.validateReliable(ctx, tx, ev)
			if (e == nil) != tc.want {
				t.Fatal("unexpected validation", e)
			}
		})
	}

	// The foreign command is legitimate for a different trusted pairing;
	// admission must reject its source binding, not fail fixture creation.
	if e = db.RegisterDevicePair(ctx, sqlite.Device{DeviceID: "other-device", RobotID: "synthetic-other-owner", Ed25519PublicKey: "synthetic-other-key", TokenHash: "synthetic-other-hash", TokenVersion: 1, Status: "active", PairedAt: now, UpdatedAt: now}, sqlite.Session{SessionID: "synthetic-other-session", DeviceID: "other-device", CreatedAt: now}); e != nil {
		t.Fatal(e)
	}
	for _, c := range []sqlite.Command{
		{CommandID: "dry", Target: "device-9f2c7b41", CommandType: 506, Payload: `{}`, State: "running", CreatedAt: now, DryRun: true},
		{CommandID: "foreign", Target: "other-device", CommandType: 506, Payload: `{}`, State: "running", CreatedAt: now},
	} {
		if e = db.InsertCommand(ctx, nil, c); e != nil {
			t.Fatal(e)
		}
		tx, e := db.Tx(ctx)
		if e != nil {
			t.Fatal(e)
		}
		e = h.validateReliable(ctx, tx, &wire.ReliableEvent{ReliableBinding: wire.ReliableBinding{DeviceID: "device-9f2c7b41", CommandID: c.CommandID, TokenVersion: 1, Purpose: "report"}, Payload: json.RawMessage(`[{"type":506,"corpList":[]}]`)})
		tx.Rollback()
		if e == nil {
			t.Fatal("accepted dryrun/foreign owner")
		}
	}
}

func TestQueryRetentionGatewayOrdinaryAssemblyRejectsCrossDatabase(t *testing.T) {
	ctx := context.Background()
	first, err := sqlite.OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer first.Close()
	second, err := sqlite.OpenMem()
	if err != nil {
		t.Fatal(err)
	}
	defer second.Close()
	options := sqlite.QueryRetentionOptions{CohortStart: time.Unix(1800000000, 0), Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }}
	foreign, err := second.OpenSyntheticQueryRetention(ctx, options)
	if err != nil {
		t.Fatal(err)
	}
	h := New(first, nil, nil, nil)
	if err := h.EnableSyntheticQueryRetention(foreign); err == nil {
		t.Fatal("accepted cross-database ordinary retention")
	}
	if h.queryRetention != nil || h.reliable != nil {
		t.Fatal("failed assembly published runtime state")
	}
	local, err := first.OpenSyntheticQueryRetention(ctx, options)
	if err != nil {
		t.Fatal(err)
	}
	if err := h.EnableSyntheticQueryRetention(local); err != nil {
		t.Fatal(err)
	}
	if h.queryRetention != local || h.reliable != nil {
		t.Fatal("ordinary assembly implicitly enabled reliable ingest")
	}
	if err := h.EnableSyntheticQueryRetention(local); err == nil {
		t.Fatal("accepted duplicate assembly")
	}
	if h.queryRetention != local {
		t.Fatal("duplicate assembly changed retention owner")
	}
}
