package sqlite

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"sync"
	"testing"
	"time"
)

func queryRetentionFixture(t *testing.T) (*DB, *QueryRetention, time.Time) {
	t.Helper()
	db := openTestDB(t)
	now := time.Date(2026, 11, 8, 1, 0, 0, 0, time.UTC)
	q, e := db.OpenSyntheticQueryRetention(context.Background(), QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { sum := sha256.Sum256(b); return hex.EncodeToString(sum[:]), nil }})
	if e != nil {
		t.Fatal(e)
	}
	return db, q, now
}
func queryRetentionCommand(t *testing.T, db *DB, id string, now time.Time) {
	t.Helper()
	queryRetentionOwnedDevice(t, db, "synthetic-device", now)
	e := db.InsertCommand(context.Background(), nil, Command{CommandID: id, Target: "synthetic-device", CommandType: 506, Payload: `{"type":506}`, State: "running", RiskClass: "L0", CreatedAt: now})
	if e != nil {
		t.Fatal(e)
	}
}
func queryRetentionTerminal(t *testing.T, db *DB, id, state string, now time.Time) {
	t.Helper()
	c, ok, e := db.GetCommand(context.Background(), id)
	if e != nil || !ok {
		t.Fatal("missing command", e)
	}
	c.State = state
	c.TerminalState = sql.NullString{String: state, Valid: true}
	c.TerminalAt = sql.NullTime{Time: now, Valid: true}
	e = db.UpdateCommandState(context.Background(), nil, c)
	if e != nil {
		t.Fatal(e)
	}
}
func queryRetentionConfig(t *testing.T, q *QueryRetention, mode string, on bool, now time.Time) {
	t.Helper()
	e := q.transaction(context.Background(), func(tx *sql.Tx) error {
		c, e := q.ConfigTx(context.Background(), tx)
		if e != nil {
			return e
		}
		return q.SetConfigTx(context.Background(), tx, c.Version, mode, on, "admin", now)
	})
	if e != nil {
		t.Fatal(e)
	}
}
func TestQueryRetentionDefaultsConfirmFreezeAndExpiry(t *testing.T) {
	ctx := context.Background()
	db, q, now := queryRetentionFixture(t)
	c, e := q.Config(ctx)
	if e != nil || c.Mode != "B" || !c.Enabled {
		t.Fatalf("default %+v %v", c, e)
	}
	queryRetentionCommand(t, db, "b", now)
	r, e := q.Admit(ctx, "synthetic-device", "b", json.RawMessage(`{"type":506,"corpList":["synthetic"]}`), now)
	if e != nil || r.DataState != "provisional" || r.BodyExpires != now.Add(48*time.Hour).UnixMilli() {
		t.Fatalf("admit %+v %v", r, e)
	}
	queryRetentionConfig(t, q, "A", true, now.Add(time.Hour))
	queryRetentionTerminal(t, db, "b", "succeeded", now.Add(2*time.Hour))
	r, e = q.Record(ctx, "synthetic-device", "b", now.Add(2*time.Hour), true)
	if e != nil || r.Mode != "B" || r.BodyExpires != now.Add(7*24*time.Hour).UnixMilli() || r.DeliveryState != "pending" {
		t.Fatalf("frozen %+v %v", r, e)
	}
	r, e = q.Record(ctx, "synthetic-device", "b", now.Add(7*24*time.Hour), true)
	if e != nil || len(r.Body) != 0 || r.DataState != "expired" {
		t.Fatalf("expiry %+v %v", r, e)
	}
	queryRetentionCommand(t, db, "a", now.Add(time.Hour))
	r, e = q.Admit(ctx, "synthetic-device", "a", json.RawMessage(`{"type":506,"corpList":[]}`), now.Add(time.Hour))
	if e != nil || r.Mode != "A" || r.BodyExpires != now.Add(25*time.Hour).UnixMilli() {
		t.Fatalf("A %+v %v", r, e)
	}
}
func TestQueryRetentionDuplicateConflictAndOwnership(t *testing.T) {
	ctx := context.Background()
	db, q, now := queryRetentionFixture(t)
	queryRetentionCommand(t, db, "x", now)
	body := json.RawMessage(`{"type":506,"corpList":["synthetic"]}`)
	r, e := q.Admit(ctx, "synthetic-device", "x", body, now)
	if e != nil {
		t.Fatal(e)
	}
	again, e := q.Admit(ctx, "synthetic-device", "x", json.RawMessage(`{ "corpList": ["synthetic"], "type":506 }`), now.Add(time.Hour))
	if e != nil || again.FirstAdmit != r.FirstAdmit || again.BodyExpires != r.BodyExpires {
		t.Fatalf("duplicate %+v %v", again, e)
	}
	if _, e = q.Admit(ctx, "other-device", "x", body, now); e == nil {
		t.Fatal("ownership accepted")
	}
	r, e = q.Admit(ctx, "synthetic-device", "x", json.RawMessage(`{"type":506,"corpList":["different"]}`), now.Add(time.Hour))
	if e != nil || r.DataState != "conflict" {
		t.Fatalf("conflict %+v %v", r, e)
	}
	queryRetentionTerminal(t, db, "x", "succeeded", now.Add(2*time.Hour))
	if _, ok, e := q.AcquirePermit(ctx, "x", now.Add(2*time.Hour)); e != nil || ok {
		t.Fatal("conflict released", e)
	}
}
func TestQueryRetentionUnknownDoesNotReviveAndCapacity(t *testing.T) {
	ctx := context.Background()
	db, q, now := queryRetentionFixture(t)
	queryRetentionCommand(t, db, "unknown", now)
	queryRetentionCommand(t, db, "extra", now)
	q.options.MaxRows = 1
	body := json.RawMessage(`{"type":506,"corpList":[]}`)
	if _, e := q.Admit(ctx, "synthetic-device", "unknown", body, now); e != nil {
		t.Fatal(e)
	}
	queryRetentionTerminal(t, db, "unknown", "execution_unknown", now.Add(time.Hour))
	if e := q.Sweep(ctx, now.Add(60*24*time.Hour)); e != nil {
		t.Fatal(e)
	}
	r, e := q.Record(ctx, "synthetic-device", "unknown", now.Add(60*24*time.Hour), true)
	if e != nil || r.digest == "" || r.TerminalAt != 0 || len(r.Body) != 0 {
		t.Fatalf("unknown %+v %v", r, e)
	}
	if _, e = q.Admit(ctx, "synthetic-device", "extra", body, now.Add(60*24*time.Hour)); !errors.Is(e, ErrQueryRetentionFull) {
		t.Fatal("capacity", e)
	}
	queryRetentionTerminal(t, db, "unknown", "succeeded", now.Add(60*24*time.Hour))
	r, e = q.Record(ctx, "synthetic-device", "unknown", now.Add(60*24*time.Hour), true)
	if e != nil || len(r.Body) != 0 || r.DataState != "expired" {
		t.Fatal("resurrected", r, e)
	}
}
func TestQueryRetentionOffPermitModeSwitchAndRecovery(t *testing.T) {
	ctx := context.Background()
	db, q, now := queryRetentionFixture(t)
	body := json.RawMessage(`{"type":506,"corpList":[]}`)
	for _, id := range []string{"inflight", "pending", "retry", "crash"} {
		queryRetentionCommand(t, db, id, now)
		queryRetentionTerminal(t, db, id, "succeeded", now)
		if _, e := q.Admit(ctx, "synthetic-device", id, body, now); e != nil {
			t.Fatal(e)
		}
	}
	p, ok, e := q.AcquirePermit(ctx, "inflight", now)
	if e != nil || !ok {
		t.Fatal(e)
	}
	if _, ok, e = q.AcquirePermit(ctx, "inflight", now); e != nil || ok {
		t.Fatal("second permit", e)
	}
	retry, ok, e := q.AcquirePermit(ctx, "retry", now)
	if e != nil || !ok {
		t.Fatal(e)
	}
	queryRetentionConfig(t, q, "A", true, now)
	if e = q.CompletePermit(ctx, retry, 503, true, now); e != nil {
		t.Fatal(e)
	}
	r, _ := q.Record(ctx, "synthetic-device", "retry", now, false)
	if r.DeliveryState != "retry" {
		t.Fatal("mode-only switch suppressed", r)
	}
	queryRetentionConfig(t, q, "A", false, now)
	queryRetentionConfig(t, q, "B", true, now)
	if e = q.CompletePermit(ctx, p, 503, true, now); e != nil {
		t.Fatal(e)
	}
	for _, id := range []string{"inflight", "pending", "retry", "crash"} {
		r, e = q.Record(ctx, "synthetic-device", id, now, false)
		if e != nil || r.DeliveryState != "suppressed" {
			t.Fatal(id, r, e)
		}
	}
	queryRetentionCommand(t, db, "new", now)
	queryRetentionTerminal(t, db, "new", "succeeded", now)
	q.Admit(ctx, "synthetic-device", "new", body, now)
	if _, ok, e = q.AcquirePermit(ctx, "new", now); e != nil || !ok {
		t.Fatal(e)
	}
	if e = q.RecoverInflight(ctx, now); e != nil {
		t.Fatal(e)
	}
	r, _ = q.Record(ctx, "synthetic-device", "new", now, false)
	if r.DeliveryState != "delivery_unknown" {
		t.Fatal(r)
	}
}
func TestQueryRetentionDisabledABAndTerminalFingerprintExpiry(t *testing.T) {
	ctx := context.Background()
	db, q, now := queryRetentionFixture(t)
	body := json.RawMessage(`{"type":506,"corpList":[]}`)
	queryRetentionConfig(t, q, "A", false, now)
	queryRetentionCommand(t, db, "a", now)
	r, e := q.Admit(ctx, "synthetic-device", "a", body, now)
	if e != nil || len(r.Body) != 0 || r.DeliveryState != "suppressed" {
		t.Fatal(r, e)
	}
	queryRetentionConfig(t, q, "B", false, now)
	queryRetentionCommand(t, db, "b", now)
	queryRetentionTerminal(t, db, "b", "succeeded", now)
	r, e = q.Admit(ctx, "synthetic-device", "b", body, now)
	if e != nil || len(r.Body) == 0 || r.DeliveryState != "suppressed" {
		t.Fatal(r, e)
	}
	_, e = q.Record(ctx, "synthetic-device", "b", now.Add(30*24*time.Hour), true)
	if !errors.Is(e, sql.ErrNoRows) {
		t.Fatal("terminal evidence retained", e)
	}
	rows, e := db.QueryDump(ctx, `SELECT count(*) FROM query_retention_enrollment_v1 WHERE command_id='b'`)
	if e != nil || rows[0][0] != "0" {
		t.Fatal("permanent enrollment fence", rows, e)
	}
	if _, e = q.Admit(ctx, "synthetic-device", "b", body, now.Add(31*24*time.Hour)); e == nil {
		t.Fatal("retired body readmitted")
	}
	// An old writer recreates rows without the new creation hook: still no cohort.
	if _, e = db.Exec(ctx, `DELETE FROM commands WHERE command_id='b'`); e != nil {
		t.Fatal(e)
	}
	if _, e = db.Exec(ctx, `INSERT INTO commands(command_id,target,command_type,payload,state,created_at) VALUES('b','synthetic-device',506,'{}','running',?)`, now.Add(31*24*time.Hour).UnixMilli()); e != nil {
		t.Fatal(e)
	}
	if _, e = q.Admit(ctx, "synthetic-device", "b", body, now.Add(31*24*time.Hour)); e == nil {
		t.Fatal("old writer reenrolled retired identity")
	}
}
func TestQueryRetentionRollbackLateAndHistorical(t *testing.T) {
	ctx := context.Background()
	db, q, now := queryRetentionFixture(t)
	body := json.RawMessage(`{"type":506,"corpList":[]}`)
	queryRetentionCommand(t, db, "rolled", now)
	tx, e := db.Tx(ctx)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = q.AdmitTx(ctx, tx, "synthetic-device", "rolled", body, now, now); e != nil {
		t.Fatal(e)
	}
	tx.Rollback()
	if _, e = q.Record(ctx, "synthetic-device", "rolled", now, true); !errors.Is(e, sql.ErrNoRows) {
		t.Fatal("rollback persisted", e)
	}
	queryRetentionCommand(t, db, "old", now.Add(-time.Hour))
	if _, e = q.Admit(ctx, "synthetic-device", "old", body, now); e == nil {
		t.Fatal("historical admitted")
	}
	queryRetentionCommand(t, db, "late", now)
	queryRetentionTerminal(t, db, "late", "succeeded", now)
	if _, e = q.Admit(ctx, "synthetic-device", "late", body, now.Add(24*time.Hour)); e == nil {
		t.Fatal("late boundary admitted")
	}
	if e = q.transaction(ctx, func(tx *sql.Tx) error { return q.SetConfigTx(ctx, tx, 999, "A", true, "admin", now) }); !errors.Is(e, ErrQueryRetentionVersion) {
		t.Fatal("stale configuration", e)
	}
}
func TestQueryRetentionInitialLegacyOffAndReopenMismatch(t *testing.T) {
	ctx := context.Background()
	db := openTestDB(t)
	now := time.Date(2026, 11, 8, 0, 0, 0, 0, time.UTC)
	_, e := db.Exec(ctx, `CREATE TABLE admin_settings(key TEXT PRIMARY KEY,value TEXT NOT NULL); INSERT INTO admin_settings VALUES('event_callback_config','{"PushEventCallback":false,"PushImage":false}')`)
	if e != nil {
		t.Fatal(e)
	}
	options := QueryRetentionOptions{CohortStart: now, Digest: func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil }}
	q, e := db.OpenSyntheticQueryRetention(ctx, options)
	if e != nil {
		t.Fatal(e)
	}
	c, e := q.Config(ctx)
	if e != nil || c.Enabled || c.Mode != "B" {
		t.Fatal(c, e)
	}
	queryRetentionCommand(t, db, "off", now)
	queryRetentionTerminal(t, db, "off", "succeeded", now)
	r, e := q.Admit(ctx, "synthetic-device", "off", json.RawMessage(`{"type":506,"corpList":[]}`), now)
	if e != nil || r.DeliveryState != "suppressed" {
		t.Fatal(r, e)
	}
	_, e = db.Exec(ctx, `UPDATE admin_settings SET value='{"PushEventCallback":true}'`)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = db.OpenSyntheticQueryRetention(ctx, options); e == nil {
		t.Fatal("reopen mismatch silently accepted")
	}
}

func TestQueryRetentionSchemaAndMetadataBudget(t *testing.T) {
	ctx := context.Background()
	t.Run("metadata budget", func(t *testing.T) {
		db, q, now := queryRetentionFixture(t)
		queryRetentionCommand(t, db, "metadata-budget", now)
		q.options.MaxBytes = 200
		if _, err := q.Admit(ctx, "synthetic-device", "metadata-budget", json.RawMessage(`{"type":506,"corpList":[]}`), now); !errors.Is(err, ErrQueryRetentionFull) {
			t.Fatalf("metadata quota not enforced: %v", err)
		}
		rows, err := db.QueryDump(ctx, `SELECT count(*) FROM query_retention_v1`)
		if err != nil || rows[0][0] != "0" {
			t.Fatalf("quota wrote partial row: %v %v", rows, err)
		}
	})
	for _, mode := range []string{"partial", "unknown", "changed"} {
		t.Run(mode, func(t *testing.T) {
			db, q, now := queryRetentionFixture(t)
			var err error
			switch mode {
			case "partial":
				_, err = db.Exec(ctx, `DROP INDEX query_retention_target_v1`)
			case "unknown":
				_, err = db.Exec(ctx, `CREATE TABLE query_retention_unknown_v9(id INTEGER)`)
			case "changed":
				_, err = db.Exec(ctx, `ALTER TABLE query_retention_v1 ADD COLUMN unexpected TEXT`)
			}
			if err != nil {
				t.Fatal(err)
			}
			if _, err = db.OpenSyntheticQueryRetention(ctx, q.options); err == nil {
				t.Fatal("unsupported schema opened")
			}
			// Existing evidence remains; failed opener must not rebuild the missing index.
			if mode == "partial" {
				rows, err := db.QueryDump(ctx, `SELECT count(*) FROM sqlite_master WHERE name='query_retention_target_v1'`)
				if err != nil || rows[0][0] != "0" {
					t.Fatal(rows, err)
				}
			}
			_ = now
		})
	}
}

func TestQueryRetentionImmutableEnrollmentAndTerminal(t *testing.T) {
	ctx := context.Background()
	db, q, now := queryRetentionFixture(t)
	body := json.RawMessage(`{"type":506,"corpList":[]}`)
	// Simulate an old writer: even a new-looking timestamp cannot enroll it.
	if _, err := db.Exec(ctx, `INSERT INTO commands(command_id,target,command_type,payload,state,created_at) VALUES('legacy','synthetic-device',506,'{}','queued',?)`, now.Add(-time.Hour).UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `UPDATE commands SET created_at=? WHERE command_id='legacy'`, now.Add(time.Hour).UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if _, err := q.Admit(ctx, "synthetic-device", "legacy", body, now.Add(time.Hour)); err == nil {
		t.Fatal("reordering enrolled legacy command")
	}
	queryRetentionCommand(t, db, "new", now)
	if _, err := db.Exec(ctx, `UPDATE commands SET created_at=? WHERE command_id='new'`, now.Add(20*time.Hour).UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if _, err := q.Admit(ctx, "synthetic-device", "new", body, now); err != nil {
		t.Fatal(err)
	}
	queryRetentionTerminal(t, db, "new", "succeeded", now.Add(time.Hour))
	c, _, err := db.GetCommand(ctx, "new")
	if err != nil {
		t.Fatal(err)
	}
	c.TerminalAt = sql.NullTime{Time: now.Add(2 * time.Hour), Valid: true}
	if err = db.UpdateCommandState(ctx, nil, c); err == nil {
		t.Fatal("terminal time rewound")
	}
	for _, sqlText := range []string{`UPDATE commands SET target='forged' WHERE command_id='new'`, `UPDATE commands SET state='failed',terminal_state='failed' WHERE command_id='new'`} {
		if _, err = db.Exec(ctx, sqlText); err == nil {
			t.Fatalf("immutable guard accepted %s", sqlText)
		}
	}
	c, _, err = db.GetCommand(ctx, "new")
	if err != nil || c.State != "succeeded" || c.TerminalAt.Time.UnixMilli() != now.Add(time.Hour).UnixMilli() {
		t.Fatal(c, err)
	}
	if _, err = db.Exec(ctx, `DELETE FROM commands WHERE command_id='new'`); err != nil {
		t.Fatal(err)
	}
	if err = q.Sweep(ctx, now.Add(7*24*time.Hour)); err != nil {
		t.Fatal(err)
	}
	row, err := q.Record(ctx, "synthetic-device", "new", now.Add(7*24*time.Hour), true)
	if err != nil || len(row.Body) != 0 {
		t.Fatal("missing command blocked body expiry", row, err)
	}
	tx, err := db.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err = db.InsertCommand(ctx, tx, Command{CommandID: "rollback-create", Target: "synthetic-device", CommandType: 506, Payload: `{}`, State: "queued", CreatedAt: now}); err != nil {
		t.Fatal(err)
	}
	tx.Rollback()
	rows, err := db.QueryDump(ctx, `SELECT count(*) FROM query_retention_enrollment_v1 WHERE command_id='rollback-create'`)
	if err != nil || rows[0][0] != "0" {
		t.Fatal(rows, err)
	}
}
func TestQueryRetentionConcurrentPermitsAndPoisonReopen(t *testing.T) {
	ctx := context.Background()
	db, q, now := queryRetentionFixture(t)
	queryRetentionCommand(t, db, "concurrent", now)
	queryRetentionTerminal(t, db, "concurrent", "succeeded", now)
	if _, err := q.Admit(ctx, "synthetic-device", "concurrent", json.RawMessage(`{"type":506,"corpList":[]}`), now); err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	start := make(chan struct{})
	results := make(chan bool, 8)
	errs := make(chan error, 8)
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start
			_, ok, err := q.AcquirePermit(ctx, "concurrent", now)
			results <- ok
			errs <- err
		}()
	}
	close(start)
	wg.Wait()
	close(results)
	close(errs)
	count := 0
	for ok := range results {
		if ok {
			count++
		}
	}
	for err := range errs {
		if err != nil {
			t.Fatal(err)
		}
	}
	if count != 1 {
		t.Fatalf("%d permits", count)
	}
	q.MarkCommitUncertain()
	if _, _, err := q.AcquirePermit(ctx, "concurrent", now); err == nil {
		t.Fatal("poisoned owner sent")
	}
	reopened, err := db.OpenSyntheticQueryRetention(ctx, q.options)
	if err != nil {
		t.Fatal(err)
	}
	if err = reopened.RecoverInflight(ctx, now); err != nil {
		t.Fatal(err)
	}
	row, err := reopened.Record(ctx, "synthetic-device", "concurrent", now, false)
	if err != nil || row.DeliveryState != "delivery_unknown" {
		t.Fatal(row, err)
	}
}

func TestQueryRetentionRetryScheduleAndEmptyTerminalReclaim(t *testing.T) {
	ctx := context.Background()
	db, q, first := queryRetentionFixture(t)
	queryRetentionConfig(t, q, "A", true, first)
	queryRetentionCommand(t, db, "no-report", first)
	queryRetentionTerminal(t, db, "no-report", "succeeded", first)
	queryRetentionCommand(t, db, "retry-b", first)
	queryRetentionTerminal(t, db, "retry-b", "succeeded", first)
	queryRetentionConfig(t, q, "B", true, first)
	row, err := q.Admit(ctx, "synthetic-device", "retry-b", json.RawMessage(`{"type":506,"corpList":[]}`), first)
	if err != nil || row.Mode != "B" {
		t.Fatal("body policy froze before admission", row, err)
	}
	now := first
	for attempt := 1; attempt <= 4; attempt++ {
		permit, ok, err := q.AcquirePermit(ctx, "retry-b", now)
		if err != nil || !ok {
			t.Fatal(attempt, ok, err)
		}
		if err = q.CompletePermit(ctx, permit, 503, true, now); err != nil {
			t.Fatal(err)
		}
		if _, ok, err = q.AcquirePermit(ctx, "retry-b", now); err != nil || ok {
			t.Fatal("immediate retry", ok, err)
		}
		if attempt < 4 {
			now = now.Add(time.Second * time.Duration(1<<(attempt-1)))
		}
	}
	row, err = q.Record(ctx, "synthetic-device", "retry-b", now, false)
	if err != nil || row.DeliveryState != "failed" || row.FirstAdmit != first.UnixMilli() {
		t.Fatal(row, err)
	}
	if err = q.Sweep(ctx, first.Add(7*24*time.Hour)); err != nil {
		t.Fatal(err)
	}
	rows, err := db.QueryDump(ctx, `SELECT count(*) FROM query_retention_enrollment_v1 WHERE command_id='no-report'`)
	if err != nil || rows[0][0] != "0" {
		t.Fatal("empty terminal permanent fence", rows, err)
	}
}

func queryRetentionOwnedDevice(t *testing.T, db *DB, id string, now time.Time) context.Context {
	t.Helper()
	ctx := context.Background()
	owner, found, e := db.CurrentPairingOwnerTx(ctx, nil, id)
	if e != nil {
		t.Fatal(e)
	}
	if !found {
		if e = db.RegisterDevicePair(ctx, Device{DeviceID: id, RobotID: "synthetic", Status: "active", Ed25519PublicKey: "synthetic-key-" + id, DeviceX25519Public: "synthetic-x", TokenHash: "synthetic-hash-" + id, TokenVersion: 1, PairedAt: now}, Session{SessionID: "synthetic-pair-" + id, DeviceID: id, CreatedAt: now}); e != nil {
			t.Fatal(e)
		}
		owner, found, e = db.CurrentPairingOwnerTx(ctx, nil, id)
		if e != nil || !found {
			t.Fatal(owner, e)
		}
	}
	return WithPairingOwner(ctx, owner)
}
