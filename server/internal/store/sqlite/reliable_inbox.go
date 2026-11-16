package sqlite

import (
	"cn.worktool.open/server/internal/wire"
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// ReliableInbox is an explicitly opened candidate whose transactional kernel
// serves both synthetic acceptance and production assembly: the production
// entry is gateway Hub.EnableProductionReliable (cmd/server -enable-reliable),
// while synthetic fixtures go through Hub.EnableSyntheticReliableIngest. This
// package still provides no automatic worker, migration, import, retention or
// deletion path: the production worker is started explicitly by cmd/server
// after boot-time assembly, and synthetic loops are driven by tests.
// The legacy schema gate still runs in Open before this extension is reachable.
// Raw command payload leaves 16 KiB for stable timing/epoch and the receiver ledger wrapper.
const ReliableMaxCommandPayloadBytes = 240 << 10

type ReliableInbox struct {
	retention *QueryRetention
	db        *DB
	limits    ReliableLimits
	poisoned  atomic.Bool
	ownerMu   sync.Mutex
}
type ReliableLimits struct {
	MaxRows, MaxDeviceRows                  int
	MaxBytes, MaxEventBytes, MaxDeviceBytes int64
	MaxAttempts                             int
}

func DefaultReliableLimits() ReliableLimits {
	return ReliableLimits{MaxRows: 10000, MaxDeviceRows: 1000, MaxBytes: 64 << 20, MaxEventBytes: 256 << 10, MaxDeviceBytes: 8 << 20, MaxAttempts: 8}
}

var ErrReliableConflict = errors.New("reliable immutable identity conflict")
var ErrReliableFull = errors.New("reliable inbox capacity exhausted; retained records were not evicted")

// ReliableRecord stores the complete canonical logical event and replayable ACK
// facts, never a session envelope or an assertion of completed business effects.
type ReliableRecord struct {
	LogicalBytes                                                int64 // canonical event object UTF-8 bytes; set by gateway, not transport input
	Scope, DeviceID, EventID, Identity, Payload, Receipt, State string
	Attempts                                                    int
	NextAttempt                                                 int64
}

// OpenReliableInbox is the shared transactional kernel for the reliable plane.
// It performs no identity assignment and no production policy; callers (the
// synthetic fixture entry and the production assembly in the gateway) decide
// how incarnations are resolved. Opening is explicit and fail-closed: partial
// or unknown schema namespaces abort with no automatic migration.
func (db *DB) OpenReliableInbox(ctx context.Context, limits ReliableLimits) (*ReliableInbox, error) {
	if limits.MaxRows < 1 || limits.MaxDeviceRows < 1 || limits.MaxBytes < 1 || limits.MaxDeviceBytes < 1 || limits.MaxEventBytes < 1 || limits.MaxAttempts < 1 {
		return nil, errors.New("invalid reliable limits")
	}
	// Explicit candidate opt-in only. FULL is necessary for an on-disk ACK promise;
	// tests using in-memory SQLite still do not prove physical power-loss durability.
	if _, err := db.sql.ExecContext(ctx, "PRAGMA synchronous=FULL"); err != nil {
		return nil, err
	}
	var sync int
	if err := db.sql.QueryRowContext(ctx, "PRAGMA synchronous").Scan(&sync); err != nil || sync != 2 {
		return nil, fmt.Errorf("reliable requires synchronous FULL: %d %v", sync, err)
	}
	if err := reliablePragmas(ctx, db.sql); err != nil {
		return nil, err
	}
	err := db.withTx(ctx, func(tx *sql.Tx) error {
		var unknown int
		if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_master WHERE type='table' AND name LIKE 'reliable_%' AND name NOT IN ('reliable_inbox_v1','reliable_result_v1','reliable_lock_v1','reliable_dispatch_v1')`).Scan(&unknown); err != nil {
			return err
		}
		if unknown != 0 {
			return errors.New("unsupported reliable namespace version")
		}
		var existing int
		if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('reliable_inbox_v1','reliable_result_v1','reliable_lock_v1','reliable_dispatch_v1')`).Scan(&existing); err != nil {
			return err
		}
		if existing != 0 && existing != 4 {
			return errors.New("partial reliable namespace; no automatic migration")
		}
		_, err := tx.ExecContext(ctx, `CREATE TABLE IF NOT EXISTS reliable_inbox_v1 (
 scope TEXT NOT NULL, device_id TEXT NOT NULL, event_id TEXT NOT NULL,
 identity TEXT NOT NULL, payload TEXT NOT NULL, receipt TEXT NOT NULL,
 state TEXT NOT NULL CHECK(state IN ('PENDING','DONE','HELD')),
 attempts INTEGER NOT NULL DEFAULT 0, next_attempt INTEGER NOT NULL DEFAULT 0,
 created_at INTEGER NOT NULL, last_error TEXT NOT NULL DEFAULT '',
 PRIMARY KEY(scope,device_id,event_id));
 CREATE TABLE IF NOT EXISTS reliable_dispatch_v1(command_id TEXT PRIMARY KEY, namespace TEXT NOT NULL, target TEXT NOT NULL, payload TEXT NOT NULL, epoch INTEGER NOT NULL, created_at INTEGER NOT NULL);
 CREATE TABLE IF NOT EXISTS reliable_result_v1 (command_id TEXT PRIMARY KEY, identity TEXT NOT NULL, at INTEGER NOT NULL, success INTEGER NOT NULL, dry_run INTEGER NOT NULL);
 CREATE TABLE IF NOT EXISTS reliable_lock_v1 (id INTEGER PRIMARY KEY CHECK(id=1), generation INTEGER NOT NULL);
 INSERT INTO reliable_lock_v1(id,generation) VALUES(1,0) ON CONFLICT(id) DO NOTHING;`)
		if err != nil {
			return err
		}

		normalize := func(sql string) string {
			return strings.Join(strings.Fields(strings.ToLower(strings.ReplaceAll(sql, "IF NOT EXISTS ", ""))), "")
		}
		{
			var ddl string
			if e := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_master WHERE type='table' AND name=?`, "reliable_inbox_v1").Scan(&ddl); e != nil {
				return e
			}
			if normalize(ddl) != normalize(`CREATE TABLE IF NOT EXISTS reliable_inbox_v1 (
 scope TEXT NOT NULL, device_id TEXT NOT NULL, event_id TEXT NOT NULL,
 identity TEXT NOT NULL, payload TEXT NOT NULL, receipt TEXT NOT NULL,
 state TEXT NOT NULL CHECK(state IN ('PENDING','DONE','HELD')),
 attempts INTEGER NOT NULL DEFAULT 0, next_attempt INTEGER NOT NULL DEFAULT 0,
 created_at INTEGER NOT NULL, last_error TEXT NOT NULL DEFAULT '',
 PRIMARY KEY(scope,device_id,event_id))`) {
				return errors.New("unsupported reliable schema shape: reliable_inbox_v1")
			}
		}
		{
			var ddl string
			if e := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_master WHERE type='table' AND name=?`, "reliable_result_v1").Scan(&ddl); e != nil {
				return e
			}
			if normalize(ddl) != normalize(`CREATE TABLE IF NOT EXISTS reliable_result_v1 (command_id TEXT PRIMARY KEY, identity TEXT NOT NULL, at INTEGER NOT NULL, success INTEGER NOT NULL, dry_run INTEGER NOT NULL)`) {
				return errors.New("unsupported reliable schema shape: reliable_result_v1")
			}
		}
		{
			var ddl string
			if e := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_master WHERE type='table' AND name=?`, "reliable_lock_v1").Scan(&ddl); e != nil {
				return e
			}
			if normalize(ddl) != normalize(`CREATE TABLE IF NOT EXISTS reliable_lock_v1 (id INTEGER PRIMARY KEY CHECK(id=1), generation INTEGER NOT NULL)`) {
				return errors.New("unsupported reliable schema shape: reliable_lock_v1")
			}
		}

		{
			var ddl string
			if err := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_master WHERE type='table' AND name='reliable_dispatch_v1'`).Scan(&ddl); err != nil {
				return err
			}
			if normalize(ddl) != normalize(`CREATE TABLE reliable_dispatch_v1(command_id TEXT PRIMARY KEY, namespace TEXT NOT NULL, target TEXT NOT NULL, payload TEXT NOT NULL, epoch INTEGER NOT NULL, created_at INTEGER NOT NULL)`) {
				return errors.New("unsupported reliable dispatch shape")
			}
		}
		// Prepare every required column before enabling; unknown/corrupt shapes fail closed.
		rows, err := tx.QueryContext(ctx, `SELECT scope,device_id,event_id,identity,payload,receipt,state,attempts,next_attempt,created_at,last_error FROM reliable_inbox_v1 LIMIT 0`)
		if err != nil {
			return err
		}
		return rows.Close()
	})
	if err != nil {
		return nil, err
	}
	return &ReliableInbox{db: db, limits: limits}, nil
}

type reliableQuerier interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

func reliablePragmas(ctx context.Context, q reliableQuerier) error {
	var mode string
	if err := q.QueryRowContext(ctx, "PRAGMA journal_mode").Scan(&mode); err != nil {
		return err
	}
	switch strings.ToLower(mode) {
	case "wal", "delete", "truncate", "persist":
	case "memory":
		var path string
		var seq int
		var name string
		if err := q.QueryRowContext(ctx, "PRAGMA database_list").Scan(&seq, &name, &path); err != nil {
			return err
		}
		if path != "" {
			return errors.New("file-backed reliable inbox cannot use MEMORY journal")
		}
	default:
		return errors.New("unsupported reliable journal mode")
	}

	var sync int
	if e := q.QueryRowContext(ctx, "PRAGMA synchronous").Scan(&sync); e != nil {
		return e
	}
	if sync != 2 {
		return errors.New("reliable connection synchronous is not FULL")
	}
	return nil
}
func reliableLock(ctx context.Context, tx *sql.Tx) error {
	if e := reliablePragmas(ctx, tx); e != nil {
		return e
	}
	r, e := tx.ExecContext(ctx, `UPDATE reliable_lock_v1 SET generation=generation+1 WHERE id=1`)
	return reliableOne(r, e)
}
func reliableOne(r sql.Result, e error) error {
	if e != nil {
		return e
	}
	n, e := r.RowsAffected()
	if e != nil {
		return e
	}
	if n != 1 {
		return fmt.Errorf("reliable expected one affected row, got %d", n)
	}
	return nil
}
func scanReliable(row *sql.Row) (r ReliableRecord, err error) {
	err = row.Scan(&r.Scope, &r.DeviceID, &r.EventID, &r.Identity, &r.Payload, &r.Receipt, &r.State, &r.Attempts, &r.NextAttempt)
	if err == nil && (r.Attempts < 0 || r.NextAttempt < 0 || (r.State != "PENDING" && r.State != "DONE" && r.State != "HELD") || r.Identity == "" || r.Payload == "" || r.Receipt == "") {
		err = errors.New("corrupt reliable row retained; owner cannot infer state")
	}

	return
}

const reliableColumns = `scope,device_id,event_id,identity,payload,receipt,state,attempts,next_attempt`

// Admit is atomic with scope/ownership checks supplied by the real gateway. A
// failed or uncertain commit yields no ACK. A later retry reads exact identity.
func (in *ReliableInbox) Admit(ctx context.Context, r ReliableRecord, now time.Time, validate func(*sql.Tx) error) (string, error) {
	// Expiry maintenance commits separately so rejecting a fresh event cannot
	// roll back erasure of the previously admitted copy. New admission remains
	// atomic and checks the frozen deadline again inside its transaction.
	if in.retention != nil {
		if err := in.SweepSyntheticQueryRetention(ctx, now); err != nil {
			return "", err
		}
	}
	if r.Scope == "" || r.DeviceID == "" || r.EventID == "" || r.Identity == "" || r.Payload == "" || r.Receipt == "" {
		return "", errors.New("incomplete reliable record")
	}
	size := int64(len(r.Identity) + len(r.Payload) + len(r.Receipt))
	if r.LogicalBytes <= 0 || r.LogicalBytes > in.limits.MaxEventBytes || size > in.limits.MaxEventBytes+(8<<10) {
		return "", ErrReliableFull
	}
	if in.poisoned.Load() || (in.retention != nil && in.retention.poisoned.Load()) {
		return "", errors.New("reliable owner held after uncertain commit; reopen required")
	}
	receipt := ""
	err := in.withTx(ctx, func(tx *sql.Tx) error {
		if err := reliableLock(ctx, tx); err != nil {
			return err
		}
		if validate == nil {
			return errors.New("reliable admission requires validation")
		}
		if err := validate(tx); err != nil {
			return err
		}
		old, err := scanReliable(tx.QueryRowContext(ctx, `SELECT `+reliableColumns+` FROM reliable_inbox_v1 WHERE scope=? AND device_id=? AND event_id=?`, r.Scope, r.DeviceID, r.EventID))
		if err == nil {
			if old.State != "PENDING" && old.State != "DONE" && old.State != "HELD" {
				return errors.New("unknown retained reliable state")
			}
			tombstone, e := in.retentionTombstoneTx(ctx, tx, old, r)
			if e != nil {
				return e
			}
			if old.Identity != r.Identity || (!tombstone && old.Payload != r.Payload) || old.Receipt != r.Receipt {
				return ErrReliableConflict
			}
			receipt = old.Receipt
			return nil
		}
		if !errors.Is(err, sql.ErrNoRows) {
			return err
		}
		var count, deviceCount int
		var bytes, deviceBytes int64
		if err := tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(sum(length(CAST(identity AS BLOB))+length(CAST(payload AS BLOB))+length(CAST(receipt AS BLOB))),0),COALESCE(sum(CASE WHEN device_id=? THEN 1 ELSE 0 END),0),COALESCE(sum(CASE WHEN device_id=? THEN length(CAST(identity AS BLOB))+length(CAST(payload AS BLOB))+length(CAST(receipt AS BLOB)) ELSE 0 END),0) FROM reliable_inbox_v1`, r.DeviceID, r.DeviceID).Scan(&count, &bytes, &deviceCount, &deviceBytes); err != nil {
			return err
		}
		if count >= in.limits.MaxRows || deviceCount >= in.limits.MaxDeviceRows || bytes+size > in.limits.MaxBytes || deviceBytes+size > in.limits.MaxDeviceBytes {
			return ErrReliableFull
		}
		res, err := tx.ExecContext(ctx, `INSERT INTO reliable_inbox_v1(scope,device_id,event_id,identity,payload,receipt,state,created_at) VALUES(?,?,?,?,?,?,'PENDING',?)`, r.Scope, r.DeviceID, r.EventID, r.Identity, r.Payload, r.Receipt, now.UnixMilli())
		if err = reliableOne(res, err); err != nil {
			return err
		}
		if err := in.reserveRetentionTx(ctx, tx, r, now); err != nil {
			return err
		}
		receipt = r.Receipt
		return nil
	})
	if err != nil {
		return "", err
	}
	return receipt, nil
}

// ProcessOne is an explicit bounded worker step, never started automatically.
// All business SQL and DONE commit together. No network/effects are permitted in
// apply. Retry metadata is separate only after a known pre-commit rollback.
func (in *ReliableInbox) ProcessOne(ctx context.Context, now time.Time, apply func(*sql.Tx, ReliableRecord) error) (processed bool, resultErr error) {
	// A batch's earlier sweep is insufficient when the server clock crosses a
	// deadline between steps. Never pass a known-expired raw frame to business
	// processing or roll its expiry disposition back with a processing retry.
	if in.retention != nil {
		if err := in.SweepSyntheticQueryRetention(ctx, now); err != nil {
			return false, err
		}
	}
	in.ownerMu.Lock()
	defer in.ownerMu.Unlock()
	if in.poisoned.Load() || (in.retention != nil && in.retention.poisoned.Load()) {
		return false, errors.New("reliable owner held after uncertain commit; reopen required")
	}
	tx, err := in.db.Tx(ctx)
	if err != nil {
		return false, err
	}
	defer func() {
		if e := tx.Rollback(); e != nil && !errors.Is(e, sql.ErrTxDone) {
			in.markCommitUncertain()
			resultErr = errors.Join(resultErr, e)
		}
	}()
	if err = reliableLock(ctx, tx); err != nil {
		return false, err
	}
	r, err := scanReliable(tx.QueryRowContext(ctx, `SELECT `+reliableColumns+` FROM reliable_inbox_v1 WHERE state='PENDING' AND next_attempt<=? ORDER BY next_attempt,created_at,scope,device_id,event_id LIMIT 1`, now.UnixMilli()))
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if apply == nil {
		return false, errors.New("missing reliable processor")
	}
	if err = apply(tx, r); err != nil {
		if rollback := tx.Rollback(); rollback != nil {
			in.markCommitUncertain()
			return false, errors.Join(err, rollback)
		}
		state := "PENDING"
		if r.Attempts+1 >= in.limits.MaxAttempts {
			state = "HELD"
		}
		delay := time.Second * time.Duration(1<<min(r.Attempts, 10))
		retryErr := in.withTxLocked(ctx, func(retry *sql.Tx) error {
			if e := reliableLock(ctx, retry); e != nil {
				return e
			}
			res, e := retry.ExecContext(ctx, `UPDATE reliable_inbox_v1 SET state=?,attempts=attempts+1,next_attempt=?,last_error='processing failed; retained for recovery' WHERE scope=? AND device_id=? AND event_id=? AND state='PENDING' AND attempts=?`, state, now.Add(delay).UnixMilli(), r.Scope, r.DeviceID, r.EventID, r.Attempts)
			return reliableOne(res, e)
		})
		return true, errors.Join(err, retryErr)
	}
	res, err := tx.ExecContext(ctx, `UPDATE reliable_inbox_v1 SET state='DONE',attempts=attempts+1,last_error='' WHERE scope=? AND device_id=? AND event_id=? AND state='PENDING' AND attempts=?`, r.Scope, r.DeviceID, r.EventID, r.Attempts)
	if err = reliableOne(res, err); err != nil {
		return true, err
	}
	if err = in.finishRetentionTx(ctx, tx, r); err != nil {
		return true, err
	}
	// Do not classify a Commit error as rollback or modify retry state. Rereading
	// this persisted row on a healthy later owner resolves DONE versus PENDING.
	err = tx.Commit()
	if err != nil {
		in.markCommitUncertain()
	}
	return true, err
}

func (in *ReliableInbox) withTx(ctx context.Context, fn func(*sql.Tx) error) error {
	in.ownerMu.Lock()
	defer in.ownerMu.Unlock()
	return in.withTxLocked(ctx, fn)
}
func (in *ReliableInbox) withTxLocked(ctx context.Context, fn func(*sql.Tx) error) (resultErr error) {
	if in.poisoned.Load() || (in.retention != nil && in.retention.poisoned.Load()) {
		return errors.New("reliable owner held after uncertain commit; reopen required")
	}
	tx, err := in.db.Tx(ctx)
	if err != nil {
		return err
	}
	defer func() {
		if e := tx.Rollback(); e != nil && !errors.Is(e, sql.ErrTxDone) {
			in.markCommitUncertain()
			resultErr = errors.Join(resultErr, e)
		}
	}()
	if err = fn(tx); err != nil {
		return err
	}
	err = tx.Commit()
	if err != nil {
		in.markCommitUncertain()
	}
	return err
}

// PrepareCommand persists a stable dispatch epoch before any socket write. A
// failed MarkDispatched must not mint a different logical command on retry.
// No historical nonzero-epoch command is silently imported into this namespace.
func (in *ReliableInbox) PrepareCommand(ctx context.Context, id, device, namespace string, tokenVersion int64) (Command, error) {
	var cmd Command
	err := in.withTx(ctx, func(tx *sql.Tx) error {
		if err := reliableLock(ctx, tx); err != nil {
			return err
		}
		var activeVersion int64
		var status string
		if err := tx.QueryRowContext(ctx, `SELECT token_version,status FROM devices WHERE device_id=?`, device).Scan(&activeVersion, &status); err != nil {
			return err
		}
		if activeVersion != tokenVersion || status != "active" {
			return errors.New("reliable dispatch credential/device is no longer active")
		}
		var ok bool
		var err error
		cmd, ok, err = in.db.GetCommandForUpdate(ctx, tx, id)
		if err != nil {
			return err
		}
		if !ok || cmd.Target != device {
			return errors.New("reliable dispatch command scope mismatch")
		}
		if len(cmd.Payload) > ReliableMaxCommandPayloadBytes {
			return ErrReliableFull
		}
		raw := strings.TrimSpace(cmd.Payload)
		if raw == "" || raw[0] != '{' {
			return errors.New("reliable command payload must be object")
		}
		// Model the receiver's complete ledger nesting before any dispatch reservation.
		// Validate raw syntax before decoding can discard duplicate keys or null shape.
		if _, err := wire.ReliableCanonical([]byte(`{"payload":[` + raw + `]}`)); err != nil {
			return err
		}

		var target, payload, priorNamespace string
		var epoch, created int64
		err = tx.QueryRowContext(ctx, `SELECT namespace,target,payload,epoch,created_at FROM reliable_dispatch_v1 WHERE command_id=?`, id).Scan(&priorNamespace, &target, &payload, &epoch, &created)
		if err == nil {
			if namespace == "" || priorNamespace != namespace || target != cmd.Target || payload != cmd.Payload || created != cmd.CreatedAt.UnixMilli() || epoch != cmd.Epoch {
				return ErrReliableConflict
			}
			return nil
		}
		if !errors.Is(err, sql.ErrNoRows) {
			return err
		}
		if cmd.State != "queued" || cmd.Epoch != 0 || cmd.CreatedAt.UnixMilli() <= 0 {
			return errors.New("historical dispatch identity held; no automatic import")
		}
		var count, deviceCount int
		var total, deviceBytes int64
		if err = tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(sum(length(CAST(payload AS BLOB))),0),COALESCE(sum(CASE WHEN target=? THEN 1 ELSE 0 END),0),COALESCE(sum(CASE WHEN target=? THEN length(CAST(payload AS BLOB)) ELSE 0 END),0) FROM reliable_dispatch_v1`, device, device).Scan(&count, &total, &deviceCount, &deviceBytes); err != nil {
			return err
		}
		size := int64(len(cmd.Payload))
		if namespace == "" || size > in.limits.MaxEventBytes || count >= in.limits.MaxRows || deviceCount >= in.limits.MaxDeviceRows || total+size > in.limits.MaxBytes || deviceBytes+size > in.limits.MaxDeviceBytes {
			return ErrReliableFull
		}
		if err = tx.QueryRowContext(ctx, `UPDATE devices SET epoch=epoch+1 WHERE device_id=? AND status!='revoked' RETURNING epoch`, device).Scan(&epoch); err != nil {
			return err
		}
		if epoch <= 0 || epoch > 9007199254740991 {
			return errors.New("reliable epoch outside safe integer profile")
		}
		res, err := tx.ExecContext(ctx, `INSERT INTO reliable_dispatch_v1(command_id,namespace,target,payload,epoch,created_at) VALUES(?,?,?,?,?,?)`, id, namespace, cmd.Target, cmd.Payload, epoch, cmd.CreatedAt.UnixMilli())
		if err = reliableOne(res, err); err != nil {
			return err
		}
		cmd.Epoch = epoch
		return in.db.UpdateCommandState(ctx, tx, cmd)
	})
	return cmd, err
}

// SQL ownership spans the inbox and query ledger. An ambiguous commit must stop
// both owners until reopened, including callback permits and replay ACKs.
func (in *ReliableInbox) markCommitUncertain() {
	in.poisoned.Store(true)
	if in.retention != nil {
		in.retention.MarkCommitUncertain()
	}
}
