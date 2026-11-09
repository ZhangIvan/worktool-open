package gateway

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"database/sql"
	"encoding/json"
	"io"
	"log"
	"testing"
	"time"
)

// Bounded business-route regression, not a canonicalization investigation.
// Existing durable inbox admission and processor, no sockets or external data.
func TestIndependentD2PreservesUnboundNonQueryDrain(t *testing.T) {
	ctx := context.Background()
	db, e := sqlite.OpenMem()
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	now := time.Unix(1800000000, 0)
	device := "synthetic-drain-device"
	if e = db.UpsertDevice(ctx, sqlite.Device{DeviceID: device, Status: "active", TokenVersion: 1, TokenHash: "synthetic-only", PairedAt: now}); e != nil {
		t.Fatal(e)
	}
	h := New(db, nil, nil, log.New(io.Discard, "", 0))
	h.Now = func() time.Time { return now }
	calls := 0
	if e = h.EnableSyntheticReliableIngest(ctx, "synthetic-drain", map[string]string{device: "synthetic-incarnation"}, sqlite.DefaultReliableLimits(), func(context.Context, *sql.Tx, string, string, json.RawMessage) (int, error) { calls++; return 1, nil }); e != nil {
		t.Fatal(e)
	}
	q, e := db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{CohortStart: now, Digest: func([]byte) (string, error) { return "synthetic-digest", nil }})
	if e != nil {
		t.Fatal(e)
	}
	if e = h.EnableSyntheticQueryRetention(q); e != nil {
		t.Fatal(e)
	}
	payload := json.RawMessage(`[{"list":[],"type":101}]`)
	digest, e := wire.PayloadDigest(0, payload, "")
	if e != nil {
		t.Fatal(e)
	}
	event := &wire.ReliableEvent{Kind: "reliable_event", ReliableBinding: wire.ReliableBinding{Protocol: wire.ReliableProtocol, Scope: "synthetic-drain", PairingIncarnation: "synthetic-incarnation", DeviceID: device, TokenVersion: 1, LogicalEventID: "11111111-aaaa-4bbb-8ccc-000000000001", Purpose: "report", SocketType: wire.SocketMessageList, EncryptType: 2, CreatedAt: now.UnixMilli(), PayloadDigest: digest}, Payload: payload}
	identity, e := event.Identity()
	if e != nil {
		t.Fatal(e)
	}
	receipt, e := event.Receipt()
	if e != nil {
		t.Fatal(e)
	}
	_, e = h.reliable.inbox.Admit(ctx, sqlite.ReliableRecord{LogicalBytes: 1024, Scope: event.Scope, DeviceID: device, EventID: event.LogicalEventID, Identity: identity, Payload: string(payload), Receipt: receipt}, now, func(tx *sql.Tx) error { return h.validateReliable(ctx, tx, event) })
	if e != nil {
		t.Fatal("valid non-D2 event was not admitted", e)
	}
	n, e := h.ProcessSyntheticReliableBatch(ctx, 1)
	if e != nil || n != 1 || calls != 1 {
		t.Fatalf("NON_QUERY_DRAIN_REGRESSION: n=%d callback=%d err=%v", n, calls, e)
	}
	rows, e := db.QueryDump(ctx, `SELECT state FROM reliable_inbox_v1`)
	if e != nil || len(rows) != 1 || rows[0][0] != "DONE" {
		t.Fatal(rows, e)
	}
}
