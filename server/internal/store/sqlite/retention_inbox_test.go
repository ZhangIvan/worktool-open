package sqlite

import (
	"cn.worktool.open/server/internal/wire"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"testing"
	"time"
)

func TestQueryRetentionInboxProcessedExpiryAndReplay(t *testing.T) {
	for _, mode := range []string{"processed", "pending", "held", "rollback"} {
		t.Run(mode, func(t *testing.T) {
			ctx := context.Background()
			db, in := reliableStore(t)
			now := time.Unix(1800000000, 0)
			q, e := db.OpenSyntheticQueryRetention(ctx, QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
			if e != nil {
				t.Fatal(e)
			}
			if e = in.EnableSyntheticQueryRetention(ctx, q); e != nil {
				t.Fatal(e)
			}
			queryRetentionOwnedDevice(t, db, "synthetic-device", now)
			e = db.InsertCommand(ctx, nil, Command{CommandID: "retained", Target: "synthetic-device", CommandType: 506, Payload: `{}`, State: "execution_unknown", CreatedAt: now})
			if e != nil {
				t.Fatal(e)
			}
			item := json.RawMessage(`{"type":506,"corpList":["synthetic-only"]}`)
			identity, _ := json.Marshal(wire.ReliableBinding{CommandID: "retained", Purpose: "report", DeviceID: "synthetic-device", PayloadDigest: "synthetic-protocol-fingerprint"})
			r := ReliableRecord{Scope: "synthetic", DeviceID: "synthetic-device", EventID: "event", Identity: string(identity), Payload: "[" + string(item) + "]", Receipt: "synthetic-receipt", LogicalBytes: 1024}
			ack, e := in.Admit(ctx, r, now, noValidation)
			if e != nil || ack != r.Receipt {
				t.Fatal(ack, e)
			}
			if mode == "processed" {
				ok, e := in.ProcessOne(ctx, now.Add(time.Hour), func(tx *sql.Tx, r ReliableRecord) error {
					_, err := q.AdmitTx(ctx, tx, r.DeviceID, "retained", item, now.Add(time.Hour), now.Add(time.Hour))
					return err
				})
				if e != nil || !ok {
					t.Fatal(ok, e)
				}
			}
			if mode == "held" {
				if _, e = db.Exec(ctx, `UPDATE reliable_inbox_v1 SET state='HELD'`); e != nil {
					t.Fatal(e)
				}
			}
			if mode == "rollback" {
				ok, e := in.ProcessOne(ctx, now, func(tx *sql.Tx, r ReliableRecord) error {
					if _, err := q.AdmitTx(ctx, tx, r.DeviceID, "retained", item, now, now); err != nil {
						return err
					}
					return errors.New("synthetic rollback")
				})
				if e == nil || !ok {
					t.Fatal(ok, e)
				}
			}
			if mode == "processed" {
				rows, e := db.QueryDump(ctx, `SELECT payload,state FROM reliable_inbox_v1`)
				if e != nil || rows[0][0] != "{}" || rows[0][1] != "DONE" {
					t.Fatal(rows, e)
				}
			}
			if e = in.SweepSyntheticQueryRetention(ctx, now.Add(48*time.Hour)); e != nil {
				t.Fatal(e)
			}
			rows, e := db.QueryDump(ctx, `SELECT payload,state FROM reliable_inbox_v1`)
			if e != nil || rows[0][0] != "{}" || rows[0][1] != "DONE" {
				t.Fatal(rows, e)
			}
			record, e := q.Record(ctx, r.DeviceID, "retained", now.Add(48*time.Hour), true)
			if e != nil || len(record.Body) != 0 || record.FirstAdmit != now.UnixMilli() {
				t.Fatal(record, e)
			}
			if ack, e = in.Admit(ctx, r, now.Add(49*time.Hour), noValidation); e != nil || ack != r.Receipt {
				t.Fatal("replay", ack, e)
			}
			bad := r
			bad.Payload = `[{"type":506,"corpList":["changed"]}]`
			if ack, e = in.Admit(ctx, bad, now.Add(49*time.Hour), noValidation); e == nil || ack != "" {
				t.Fatal("mutated replay", ack, e)
			}
			cmd, _, e := db.GetCommand(ctx, "retained")
			if e != nil || cmd.State != "execution_unknown" {
				t.Fatal("expiry inferred execution", cmd, e)
			}
		})
	}
}
func TestQueryRetentionInboxAOffNoBody(t *testing.T) {
	ctx := context.Background()
	db, in := reliableStore(t)
	now := time.Unix(1800000000, 0)
	q, e := db.OpenSyntheticQueryRetention(ctx, QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if e != nil {
		t.Fatal(e)
	}
	if e = in.EnableSyntheticQueryRetention(ctx, q); e != nil {
		t.Fatal(e)
	}
	tx, e := db.Tx(ctx)
	if e != nil {
		t.Fatal(e)
	}
	if e = q.SetConfigTx(ctx, tx, 1, "A", false, "synthetic-admin", now); e != nil {
		t.Fatal(e)
	}
	if e = tx.Commit(); e != nil {
		t.Fatal(e)
	}
	queryRetentionOwnedDevice(t, db, "synthetic-device", now)
	e = db.InsertCommand(ctx, nil, Command{CommandID: "off", Target: "synthetic-device", CommandType: 507, Payload: `{}`, State: "execution_unknown", CreatedAt: now})
	if e != nil {
		t.Fatal(e)
	}
	item := json.RawMessage(`{"type":507,"nameList":[]}`)
	identity, _ := json.Marshal(wire.ReliableBinding{CommandID: "off", Purpose: "report"})
	r := ReliableRecord{Scope: "synthetic", DeviceID: "synthetic-device", EventID: "off-event", Identity: string(identity), Payload: "[" + string(item) + "]", Receipt: "receipt", LogicalBytes: 1024}
	if _, e = in.Admit(ctx, r, now, noValidation); e != nil {
		t.Fatal(e)
	}
	if _, e = in.ProcessOne(ctx, now, func(tx *sql.Tx, r ReliableRecord) error {
		_, err := q.AdmitTx(ctx, tx, r.DeviceID, "off", item, now, now)
		return err
	}); e != nil {
		t.Fatal(e)
	}
	record, e := q.Record(ctx, r.DeviceID, "off", now, true)
	if e != nil || len(record.Body) != 0 || record.DeliveryState != "suppressed" {
		t.Fatal(record, e)
	}
	rows, e := db.QueryDump(ctx, `SELECT payload,state FROM reliable_inbox_v1`)
	if e != nil || rows[0][0] != "{}" || rows[0][1] != "DONE" {
		t.Fatal(rows, e)
	}
}

// Admission, not later business drain, freezes the policy and earliest anchor.
func TestQueryRetentionInboxConfigChangesBeforeDrain(t *testing.T) {
	ctx := context.Background()
	db, in := reliableStore(t)
	first := time.Unix(1800000000, 0)
	q, e := db.OpenSyntheticQueryRetention(ctx, QueryRetentionOptions{CohortStart: first, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if e != nil {
		t.Fatal(e)
	}
	if e = in.EnableSyntheticQueryRetention(ctx, q); e != nil {
		t.Fatal(e)
	}
	queryRetentionOwnedDevice(t, db, "synthetic-device", first)
	e = db.InsertCommand(ctx, nil, Command{CommandID: "frozen", Target: "synthetic-device", CommandType: 506, Payload: `{}`, State: "execution_unknown", CreatedAt: first})
	if e != nil {
		t.Fatal(e)
	}
	item := json.RawMessage(`{"type":506,"corpList":["synthetic"]}`)
	identity, _ := json.Marshal(wire.ReliableBinding{CommandID: "frozen", Purpose: "report"})
	r := ReliableRecord{Scope: "synthetic", DeviceID: "synthetic-device", EventID: "frozen", Identity: string(identity), Payload: "[" + string(item) + "]", Receipt: "synthetic-receipt", LogicalBytes: 1024}
	if _, e = in.Admit(ctx, r, first, noValidation); e != nil {
		t.Fatal(e)
	}
	before, e := q.Record(ctx, r.DeviceID, "frozen", first, true)
	if e != nil || before.Mode != "B" || before.PolicyVersion != 1 || before.FirstAdmit != first.UnixMilli() {
		t.Fatal("reservation missing", before, e)
	}
	now := first.Add(time.Hour)
	for _, change := range []struct {
		mode    string
		enabled bool
	}{{"A", true}, {"A", false}, {"A", true}} {
		cfg, e := q.Config(ctx)
		if e != nil {
			t.Fatal(e)
		}
		tx, e := db.Tx(ctx)
		if e != nil {
			t.Fatal(e)
		}
		if e = q.SetConfigTx(ctx, tx, cfg.Version, change.mode, change.enabled, "synthetic-admin", now); e != nil {
			tx.Rollback()
			t.Fatal(e)
		}
		if e = tx.Commit(); e != nil {
			t.Fatal(e)
		}
	}
	queryRetentionTerminal(t, db, "frozen", "succeeded", now)
	if processed, e := in.ProcessOne(ctx, now, func(tx *sql.Tx, r ReliableRecord) error {
		_, e := q.AdmitTx(ctx, tx, r.DeviceID, "frozen", item, now, now)
		return e
	}); e != nil || !processed {
		t.Fatal(processed, e)
	}
	after, e := q.Record(ctx, r.DeviceID, "frozen", now, true)
	if e != nil || after.Mode != "B" || after.PolicyVersion != 1 || after.FirstAdmit != first.UnixMilli() || after.BodyExpires != first.Add(7*24*time.Hour).UnixMilli() || after.DeliveryState != "suppressed" {
		t.Fatal("drain changed frozen policy or replayed", after, e)
	}
	if _, ok, e := q.AcquirePermit(ctx, "frozen", now); e != nil || ok {
		t.Fatal("re-enable replayed", ok, e)
	}
	rows, e := db.QueryDump(ctx, `SELECT payload,state FROM reliable_inbox_v1`)
	if e != nil || rows[0][0] != "{}" || rows[0][1] != "DONE" {
		t.Fatal(rows, e)
	}
}

func TestQueryRetentionTerminalPurgeRejectsReliableReplay(t *testing.T) {
	ctx := context.Background()
	db, in := reliableStore(t)
	now := time.Unix(1800000000, 0)
	q, err := db.OpenSyntheticQueryRetention(ctx, QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }})
	if err != nil {
		t.Fatal(err)
	}
	if err = in.EnableSyntheticQueryRetention(ctx, q); err != nil {
		t.Fatal(err)
	}
	queryRetentionConfig(t, q, "A", true, now)
	queryRetentionCommand(t, db, "purge", now)
	queryRetentionTerminal(t, db, "purge", "succeeded", now)
	item := json.RawMessage(`{"type":506,"corpList":["synthetic"]}`)
	identity, _ := json.Marshal(wire.ReliableBinding{CommandID: "purge", Purpose: "report"})
	rec := ReliableRecord{Scope: "synthetic", DeviceID: "synthetic-device", EventID: "purge-event", Identity: string(identity), Payload: "[" + string(item) + "]", Receipt: "original-durable-receipt", LogicalBytes: 1024}
	if ack, err := in.Admit(ctx, rec, now, noValidation); err != nil || ack != rec.Receipt {
		t.Fatal(ack, err)
	}
	if err = in.SweepSyntheticQueryRetention(ctx, now.Add(7*24*time.Hour)); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{"query_retention_v1", "query_retention_enrollment_v1", "reliable_inbox_v1", "d2_inbox_disposition_v1"} {
		rows, err := db.QueryDump(ctx, "SELECT count(*) FROM "+table)
		if err != nil || rows[0][0] != "0" {
			t.Fatal("terminal evidence retained", table, rows, err)
		}
	}
	for _, event := range []string{"purge-event", "different-event"} {
		rec.EventID = event
		if ack, err := in.Admit(ctx, rec, now.Add(7*24*time.Hour), noValidation); err == nil || ack != "" {
			t.Fatal("expired event fabricated fresh durable ACK", ack, err)
		}
	}
	rows, err := db.QueryDump(ctx, `SELECT count(*) FROM reliable_inbox_v1`)
	if err != nil || rows[0][0] != "0" {
		t.Fatal("replay persisted body", rows, err)
	}
	// Protocol limitation: expired events are rejected, not terminally ACKed. The
	// old client may keep retrying; this is an explicit rollout gate, not success.
}
