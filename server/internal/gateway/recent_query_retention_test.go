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
func TestRecent505RetentionGatewayAdmissionValidation(t *testing.T) {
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
	e = db.InsertCommand(ctx, nil, sqlite.Command{CommandID: "query", Target: "device-9f2c7b41", CommandType: 505, Payload: `{"messageId":"request"}`, State: "execution_unknown", CreatedAt: now})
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
		{"valid", "query", `[{"type":505,"messageList":[],"messageId":"request"}]`, 1, true},
		{"wrong-type", "query", `[{"type":507,"nameList":[]}]`, 1, false},
		{"unbound", "", `[{"type":505,"messageList":[]}]`, 1, false},
		{"forged-mid", "query", `[{"type":505,"messageList":[],"messageId":"forged"}]`, 1, false},
		{"stale-token", "query", `[{"type":505,"messageList":[]}]`, 2, false},
		{"multi-body", "query", `[{"type":505,"messageList":[]},{"type":505,"messageList":[]}]`, 1, false},
		{"unknown-field", "query", `[{"type":505,"messageList":[],"rawMsg":"private"}]`, 1, false},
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

	// Real inbox admission invokes the actual pre-ACK validator. Rejected
	for _, source := range []struct {
		target, id string
		want       bool
	}{{"device-9f2c7b41", "query", true}, {"other-device", "query", false}, {"device-9f2c7b41", "unknown", false}, {"device-9f2c7b41", "", false}} {
		err := h.validateRecentQueryFrame(ctx, source.target, source.id, []json.RawMessage{json.RawMessage(`{"type":505,"errorCode":0}`)})
		if (err == nil) != source.want {
			t.Fatal("ordinary receipt binding", source, err)
		}
	}
	// Real inbox admission invokes the actual pre-ACK validator. Rejected
	// extra-body receipts/mixed reports must not create a durable raw copy.
	for _, tc := range []struct {
		name, purpose, payload string
		want                   bool
	}{
		{"receipt-valid", "result", `[{"type":505,"errorCode":0,"rawMsg":null}]`, true},
		{"receipt-extra", "result", `[{"type":505,"errorCode":0,"messageList":["synthetic-secret"]}]`, false},
		{"receipt-raw", "result", `[{"type":505,"errorCode":0,"rawMsg":"synthetic-secret"}]`, false},
		{"mixed", "report", `[{"type":505,"messageList":["synthetic-secret"]},{"type":101,"list":[]}]`, false},
		{"disguised-log", "report", `[{"type":301,"messageList":["synthetic-secret"]}]`, false},
		{"disguised-report", "report", `[{"type":101,"messageList":["synthetic-secret"]}]`, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ev := &wire.ReliableEvent{ReliableBinding: wire.ReliableBinding{DeviceID: "device-9f2c7b41", CommandID: "query", TokenVersion: 1, Purpose: tc.purpose}, Payload: json.RawMessage(tc.payload)}
			identity, _ := json.Marshal(ev.ReliableBinding)
			r := sqlite.ReliableRecord{Scope: "synthetic", DeviceID: ev.DeviceID, EventID: tc.name, Identity: string(identity), Payload: tc.payload, Receipt: "synthetic-receipt", LogicalBytes: 1024}
			ack, err := h.reliable.inbox.Admit(ctx, r, now, func(tx *sql.Tx) error { return h.validateReliable(ctx, tx, ev) })
			if (err == nil) != tc.want || (ack != "") != tc.want {
				t.Fatal("incorrect durable ACK", ack, err)
			}
			rows, err := db.QueryDump(ctx, `SELECT payload FROM reliable_inbox_v1 WHERE event_id=?`, tc.name)
			if err != nil || ((len(rows) == 1) != tc.want) {
				t.Fatal("rejected raw copy", rows, err)
			}
		})
	}
	// The foreign command is legitimate for a different trusted pairing;
	// admission must reject its source binding, not fail fixture creation.
	if e = db.RegisterDevicePair(ctx, sqlite.Device{DeviceID: "other-device", RobotID: "synthetic-other-owner", Ed25519PublicKey: "synthetic-other-key", TokenHash: "synthetic-other-hash", TokenVersion: 1, Status: "active", PairedAt: now, UpdatedAt: now}, sqlite.Session{SessionID: "synthetic-other-session", DeviceID: "other-device", CreatedAt: now}); e != nil {
		t.Fatal(e)
	}
	for _, c := range []sqlite.Command{
		{CommandID: "dry", Target: "device-9f2c7b41", CommandType: 505, Payload: `{}`, State: "running", CreatedAt: now, DryRun: true},
		{CommandID: "foreign", Target: "other-device", CommandType: 505, Payload: `{}`, State: "running", CreatedAt: now},
	} {
		if e = db.InsertCommand(ctx, nil, c); e != nil {
			t.Fatal(e)
		}
		tx, e := db.Tx(ctx)
		if e != nil {
			t.Fatal(e)
		}
		e = h.validateReliable(ctx, tx, &wire.ReliableEvent{ReliableBinding: wire.ReliableBinding{DeviceID: "device-9f2c7b41", CommandID: c.CommandID, TokenVersion: 1, Purpose: "report"}, Payload: json.RawMessage(`[{"type":505,"messageList":[]}]`)})
		tx.Rollback()
		if e == nil {
			t.Fatal("accepted dryrun/foreign owner")
		}
	}
}
