package sqlite

// D2 is explicitly assembled by a synthetic fixture or the persistent runtime.
// Neither opener imports historical commands or invents device ownership.
import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type QueryRetentionOptions struct {
	// Constructor-only505 fallback; frozen before command insertion, never from a later worker.
	GlobalCallbackURL             string
	Enable239                     bool
	Enable514                     bool
	Enable508                     bool
	Digest                        func([]byte) (string, error)
	MaxRows, MaxDeviceRows        int
	MaxBytes, MaxDeviceBytes      int64
	MaxBodyBytes                  int
	CohortStart                   time.Time
	global503Device, global503URL string
	durable503Receipts            bool
}
type QueryRetention struct {
	captureEnabled bool
	db             *DB
	options        QueryRetentionOptions
	mu             sync.Mutex
	poisoned       atomic.Bool
}
type QueryRetentionConfig struct {
	Query514Enabled     bool   `json:"query514Enabled"`
	Query508Enabled     bool   `json:"query508Enabled"`
	Query239Enabled     bool   `json:"query239Enabled"`
	Mode                string `json:"mode"`
	Version             int64  `json:"version"`
	Enabled             bool   `json:"enabled"`
	LastDisabledVersion int64  `json:"-"`
}
type QueryRetentionRecord struct {
	CommandID     string          `json:"commandId"`
	Target        string          `json:"target"`
	Type          int             `json:"type"`
	Mode          string          `json:"mode"`
	PolicyVersion int64           `json:"policyVersion"`
	FirstAdmit    int64           `json:"firstAdmit"`
	BodyExpires   int64           `json:"bodyExpires"`
	TerminalAt    int64           `json:"terminalAt"`
	DedupExpires  int64           `json:"dedupExpires"`
	DataState     string          `json:"dataState"`
	DeliveryState string          `json:"deliveryState"`
	Body          json.RawMessage `json:"body,omitempty"`
	HTTPStatus    int             `json:"httpStatus"`
	NextAttempt   int64           `json:"nextAttempt"`
	digest        string
	ready         bool
	permit        int64
}
type QuerySendPermit struct {
	CaptureEventID        string
	CaptureSingleAttempt  bool
	ItemIndex             *int
	CommandID, Target     string
	RobotID, RecipientURL string
	Body                  json.RawMessage
	Version, Sequence     int64
}

var ErrQueryRetentionFull = errors.New("query retention capacity exhausted; no unresolved identity evicted")
var ErrQueryRetentionConflict = errors.New("query retention immutable body conflict")
var ErrQueryRetentionVersion = errors.New("query retention configuration version conflict")

const queryColumns = `command_id,target,type,mode,policy_version,first_admit,body_expires,terminal_at,dedup_expires,data_state,delivery_state,body,http_status,digest,ready,permit,next_attempt`
const querySchema = `CREATE TABLE IF NOT EXISTS query_retention_config_v1(id INTEGER PRIMARY KEY CHECK(id=1),mode TEXT NOT NULL CHECK(mode IN ('A','B')),version INTEGER NOT NULL,enabled INTEGER NOT NULL CHECK(enabled IN (0,1)),cohort_start INTEGER NOT NULL, generation INTEGER NOT NULL DEFAULT 0,last_disabled_version INTEGER NOT NULL DEFAULT 0);
CREATE TABLE IF NOT EXISTS query_retention_v1(command_id TEXT PRIMARY KEY,target TEXT NOT NULL,type INTEGER NOT NULL CHECK(type IN (503,505,506,507)),mode TEXT NOT NULL CHECK(mode IN ('A','B')),policy_version INTEGER NOT NULL,first_admit INTEGER NOT NULL,body_expires INTEGER NOT NULL,terminal_at INTEGER NOT NULL DEFAULT 0,dedup_expires INTEGER NOT NULL DEFAULT 0,data_state TEXT NOT NULL,delivery_state TEXT NOT NULL,body TEXT NOT NULL,digest TEXT NOT NULL,ready INTEGER NOT NULL,permit INTEGER NOT NULL DEFAULT 0,permit_version INTEGER NOT NULL DEFAULT 0,http_status INTEGER NOT NULL DEFAULT 0,next_attempt INTEGER NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS query_retention_target_v1 ON query_retention_v1(target);
CREATE TABLE IF NOT EXISTS query_retention_enrollment_v1(command_id TEXT PRIMARY KEY,target TEXT NOT NULL,type INTEGER NOT NULL,message_id TEXT NOT NULL,mode TEXT NOT NULL CHECK(mode IN ('A','B')),owner_realm TEXT NOT NULL,owner_incarnation TEXT NOT NULL,owner_robot TEXT NOT NULL,created_at INTEGER NOT NULL,terminal_at INTEGER NOT NULL DEFAULT 0,terminal_state TEXT NOT NULL DEFAULT '',terminal_conflict INTEGER NOT NULL DEFAULT 0);`

func (db *DB) OpenSyntheticQueryRetention(ctx context.Context, o QueryRetentionOptions) (*QueryRetention, error) {
	return db.openQueryRetention(ctx, o)
}
func (db *DB) openQueryRetention(ctx context.Context, o QueryRetentionOptions) (*QueryRetention, error) {
	if o.Digest == nil || o.CohortStart.IsZero() {
		return nil, errors.New("digest provider and explicit new-cohort boundary required")
	}
	if o.MaxRows == 0 {
		o.MaxRows = 1000
	}
	if o.MaxDeviceRows == 0 {
		o.MaxDeviceRows = 100
	}
	if o.MaxBytes == 0 {
		o.MaxBytes = 16 << 20
	}
	if o.MaxDeviceBytes == 0 {
		o.MaxDeviceBytes = 2 << 20
	}
	if o.MaxBodyBytes == 0 {
		o.MaxBodyBytes = 128 << 10
	}
	if o.MaxRows < 1 || o.MaxDeviceRows < 1 || o.MaxBytes < 1 || o.MaxDeviceBytes < 1 || o.MaxBodyBytes < 1 {
		return nil, errors.New("invalid query retention capacity")
	}
	q := &QueryRetention{db: db, options: o}
	err := q.transaction(ctx, func(tx *sql.Tx) error {
		legacyEnabled, legacyPresent, e := queryLegacyGateTx(ctx, tx)
		if e != nil {
			return e
		}
		if e := validateRetentionDispositionSchema(ctx, tx); e != nil {
			return e
		}
		if e := prepareQuery239Schema(ctx, tx, o.Enable239, o.CohortStart); e != nil {
			return e
		}
		if e := prepareExtendedResultsSchema(ctx, tx, o.Enable514, o.Enable508); e != nil {
			return e
		}
		if e := validateQueryRetentionSchema(ctx, tx); e != nil {
			return e
		}
		if _, e := tx.ExecContext(ctx, querySchema); e != nil {
			return e
		}
		if _, e := tx.ExecContext(ctx, queryFrozenRouteDDLWithIfNotExists()); e != nil {
			return e
		}
		for _, ddl := range queryEnrollmentGuards {
			if _, e := tx.ExecContext(ctx, ddl); e != nil {
				return e
			}
		}
		if _, e := tx.ExecContext(ctx, `INSERT INTO query_retention_config_v1(id,mode,version,enabled,cohort_start) VALUES(1,'B',1,?,?) ON CONFLICT(id) DO NOTHING`, legacyEnabled, o.CohortStart.UnixMilli()); e != nil {
			return e
		}
		c, e := q.configTx(ctx, tx)
		if e != nil {
			return e
		}
		if legacyPresent && c.Enabled != legacyEnabled {
			return errors.New("legacy callback gate differs from retention gate; explicit reconciliation required")
		}
		var start int64
		if e := tx.QueryRowContext(ctx, `SELECT cohort_start FROM query_retention_config_v1 WHERE id=1`).Scan(&start); e != nil {
			return e
		}
		if start != o.CohortStart.UnixMilli() {
			return errors.New("cohort boundary mismatch; no retrospective import")
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	db.queryRetention = q
	return q, nil
}

// ValidateAssembly prevents an ordinary-only gateway from binding a retention
// service belonging to a different database. It does not enable production.
func (q *QueryRetention) ValidateAssembly(db *DB) error {
	if q == nil || db == nil || q.db != db {
		return errors.New("query retention database mismatch")
	}
	if q.poisoned.Load() {
		return errors.New("query retention requires recovery after uncertain transaction")
	}
	return nil
}

func (q *QueryRetention) transaction(ctx context.Context, f func(*sql.Tx) error) (err error) {
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.poisoned.Load() {
		return errors.New("query owner held after uncertain commit; reopen required")
	}
	tx, e := q.db.Tx(ctx)
	if e != nil {
		return e
	}
	defer func() {
		if rollback := tx.Rollback(); rollback != nil && !errors.Is(rollback, sql.ErrTxDone) {
			q.poison(errors.Join(err, rollback))
			err = errors.Join(err, rollback)
		}
	}()
	if e = f(tx); e != nil {
		return e
	}
	e = tx.Commit()
	if e != nil {
		q.poison(e)
	}
	return e
}

// Poisoned 报告保留面 owner 是否因不确定提交而被持有（此后所有 owner 自有事务
// fail-closed，须 reopen）。/readyz 据此报 not_ready——2026-11-23 事故：毒化后
// 实时结果被拒 9 小时且无任何管理面可见信号。
func (q *QueryRetention) Poisoned() bool { return q.poisoned.Load() }

// poison 置位并首次留审计（best-effort、异步：不阻塞失败路径、不触碰已失败事务）。
func (q *QueryRetention) poison(reason error) {
	if !q.poisoned.CompareAndSwap(false, true) {
		return
	}
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = q.db.InsertAudit(ctx, nil, "query_retention_poisoned", "",
			"uncertain commit; retention owner held until reopen: "+reason.Error(), time.Now().UTC())
	}()
}
func (q *QueryRetention) lock(ctx context.Context, tx *sql.Tx) error {
	if tx == nil {
		return errors.New("query retention requires shared transaction")
	}
	if q.poisoned.Load() {
		return errors.New("query retention owner held")
	}
	r, e := tx.ExecContext(ctx, `UPDATE query_retention_config_v1 SET generation=generation+1 WHERE id=1`)
	return reliableOne(r, e)
}
func (q *QueryRetention) configTx(ctx context.Context, tx *sql.Tx) (c QueryRetentionConfig, e error) {
	c.Query239Enabled = q.options.Enable239
	c.Query514Enabled = q.options.Enable514
	c.Query508Enabled = q.options.Enable508
	e = q.db.query(ctx, tx)(`SELECT mode,version,enabled,last_disabled_version FROM query_retention_config_v1 WHERE id=1`).Scan(&c.Mode, &c.Version, &c.Enabled, &c.LastDisabledVersion)
	return
}
func (q *QueryRetention) Config(ctx context.Context) (QueryRetentionConfig, error) {
	return q.configTx(ctx, nil)
}
func (q *QueryRetention) SetConfigTx(ctx context.Context, tx *sql.Tx, expected int64, mode string, enabled bool, actor string, now time.Time) error {
	if mode != "A" && mode != "B" {
		return errors.New("mode must be A or B")
	}
	if actor == "" {
		return errors.New("admin actor required")
	}
	if e := q.lock(ctx, tx); e != nil {
		return e
	}
	c, e := q.configTx(ctx, tx)
	if e != nil {
		return e
	}
	if c.Version != expected {
		return ErrQueryRetentionVersion
	}
	if c.Mode == mode && c.Enabled == enabled {
		return nil
	}
	r, e := tx.ExecContext(ctx, `UPDATE query_retention_config_v1 SET mode=?,enabled=?,version=version+1,last_disabled_version=CASE WHEN ?=0 THEN version+1 ELSE last_disabled_version END WHERE id=1 AND version=?`, mode, enabled, enabled, expected)
	if e = reliableOne(r, e); e != nil {
		return e
	}
	if !enabled {
		if e = q.disableCaptureTx(ctx, tx); e != nil {
			return e
		}
		if _, e = tx.ExecContext(ctx, `UPDATE query_retention_v1 SET delivery_state='suppressed' WHERE delivery_state IN ('waiting','pending','retry')`); e != nil {
			return e
		}
	}
	detail, _ := json.Marshal(map[string]any{"mode": mode, "enabled": enabled, "version": expected + 1})
	return q.db.InsertAudit(ctx, tx, "query_retention_config", actor, string(detail), now)
}
func (q *QueryRetention) SetEnabledTx(ctx context.Context, tx *sql.Tx, enabled bool, actor string, now time.Time) error {
	if e := q.lock(ctx, tx); e != nil {
		return e
	}
	c, e := q.configTx(ctx, tx)
	if e != nil {
		return e
	}
	return q.SetConfigTx(ctx, tx, c.Version, c.Mode, enabled, actor, now)
}
func scanQuery(s interface{ Scan(...any) error }) (r QueryRetentionRecord, e error) {
	var body string
	e = s.Scan(&r.CommandID, &r.Target, &r.Type, &r.Mode, &r.PolicyVersion, &r.FirstAdmit, &r.BodyExpires, &r.TerminalAt, &r.DedupExpires, &r.DataState, &r.DeliveryState, &body, &r.HTTPStatus, &r.digest, &r.ready, &r.permit, &r.NextAttempt)
	if body != "" {
		r.Body = json.RawMessage(body)
	}
	return
}
func (q *QueryRetention) rowTx(ctx context.Context, tx *sql.Tx, id string) (QueryRetentionRecord, error) {
	return scanQuery(q.db.query(ctx, tx)(`SELECT `+queryColumns+` FROM query_retention_v1 WHERE command_id=?`, id))
}
func (q *QueryRetention) AdmitTx(ctx context.Context, tx *sql.Tx, target, id string, item json.RawMessage, first, now time.Time) (QueryRetentionRecord, error) {
	return q.admitTx(ctx, tx, target, id, item, first, now, true)
}
func (q *QueryRetention) ReserveTx(ctx context.Context, tx *sql.Tx, target, id string, item json.RawMessage, first, now time.Time) (QueryRetentionRecord, error) {
	return q.admitTx(ctx, tx, target, id, item, first, now, false)
}
func (q *QueryRetention) admitTx(ctx context.Context, tx *sql.Tx, target, id string, item json.RawMessage, first, now time.Time, ready bool) (QueryRetentionRecord, error) {
	var zero QueryRetentionRecord
	if e := ValidateRetentionBody(item); e != nil {
		return zero, e
	}
	if e := q.lock(ctx, tx); e != nil {
		return zero, e
	}
	if id == "" || target == "" || len(id) > 1024 || len(target) > 1024 || len(item) > q.options.MaxBodyBytes || first.IsZero() || first.After(now) {
		return zero, errors.New("invalid query admission")
	}
	cmd, e := q.enrolledCommandTx(ctx, tx, id)
	if e != nil {
		return zero, e
	}
	if e = ValidateQuerySource(target, id, item, cmd, true); e != nil {
		return zero, e
	}
	// Internal store callers may omit a session context; exposed ingress owners
	// must require one. If provided, it can never override the frozen ownership.
	if _, present := PairingOwnerFromContext(ctx); present {
		if e = q.ValidateEventOwnerTx(ctx, tx, target, id); e != nil {
			return zero, e
		}
	}

	if cmd.CommandType != 508 && cmd.CommandType != 514 && cmd.CommandType != 239 && cmd.CommandType != 503 && cmd.CommandType != 505 && cmd.CommandType != 506 && cmd.CommandType != 507 {
		return zero, errors.New("query type outside single-body cohort")
	}
	if cmd.CommandType == 239 && !q.options.Enable239 {
		return zero, ErrQuery239Disabled
	}
	if cmd.CommandType == 239 {
		url, _, e := q.Query239RecipientTx(ctx, tx, id)
		if e != nil {
			return zero, e
		}
		if url == "" {
			return zero, errors.New("239 frozen recipient unavailable")
		}
	}
	if cmd.CommandType == 514 || cmd.CommandType == 508 {
		url, _, e := q.ExtendedResultsRecipientTx(ctx, tx, id)
		if e != nil {
			return zero, e
		}
		if url == "" {
			return zero, errors.New("514 frozen receiver unavailable")
		}
	}
	var normalized map[string]any
	if e = json.Unmarshal(item, &normalized); e != nil {
		return zero, e
	}
	canonical, e := json.Marshal(normalized)
	if e != nil {
		return zero, e
	}
	digest, e := q.options.Digest(append([]byte("query-json-shape-v1:"), canonical...))
	if e != nil {
		return zero, e
	}
	if digest == "" || len(digest) > 1024 {
		return zero, errors.New("invalid query digest")
	}
	old, e := q.rowTx(ctx, tx, id)
	if e == nil {
		if old.Target != target || old.Type != cmd.CommandType {
			return zero, errors.New("query ownership mismatch")
		}
		if old.DedupExpires > 0 && now.UnixMilli() >= old.DedupExpires {
			return zero, errors.New("query dedup lifetime expired; admission rejected")
		}
		if old.digest == "" {
			if e = q.ReleaseTx(ctx, tx, id, now); e != nil {
				return zero, e
			}
			return q.rowTx(ctx, tx, id)
		}
		if old.digest != digest {
			if _, e = tx.ExecContext(ctx, `UPDATE query_retention_v1 SET data_state='conflict',delivery_state=CASE WHEN delivery_state IN ('waiting','pending','retry') THEN 'suppressed' ELSE delivery_state END WHERE command_id=?`, id); e != nil {
				return zero, e
			}
			// Cleanup and the conflict disposition commit together. Return the
			// persisted row, never the pre-cleanup body/delivery snapshot.
			if e = q.ReleaseTx(ctx, tx, id, now); e != nil {
				return zero, e
			}
			return q.rowTx(ctx, tx, id)
		}
		if ready && !old.ready {
			if _, e = tx.ExecContext(ctx, `UPDATE query_retention_v1 SET ready=1 WHERE command_id=?`, id); e != nil {
				return zero, e
			}
		}
		if e = q.ReleaseTx(ctx, tx, id, now); e != nil {
			return zero, e
		}
		return q.rowTx(ctx, tx, id)
	}
	if !errors.Is(e, sql.ErrNoRows) {
		return zero, e
	}
	c, e := q.configTx(ctx, tx)
	if e != nil {
		return zero, e
	}
	late := 24 * time.Hour
	ttl := 48 * time.Hour
	if c.Mode == "A" {
		late = time.Hour
		ttl = 24 * time.Hour
	}
	terminal := int64(0)
	dedup := int64(0)
	state := "provisional"
	delivery := "waiting"
	body := string(canonical)
	if cmd.TerminalAt.Valid && cmd.TerminalState.Valid && (cmd.TerminalState.String == "succeeded" || cmd.TerminalState.String == "failed" || cmd.TerminalState.String == "cancelled") {
		terminal = cmd.TerminalAt.Time.UnixMilli()
		days := 30
		if c.Mode == "A" {
			days = 7
		}
		dedup = time.UnixMilli(max(first.UnixMilli(), terminal)).Add(time.Duration(days) * 24 * time.Hour).UnixMilli()
		if cmd.TerminalState.String == "succeeded" {
			if !first.Before(cmd.TerminalAt.Time.Add(late)) {
				return zero, errors.New("query late-arrival window closed")
			}
			state = "confirmed"
			if c.Mode == "B" {
				ttl = 7 * 24 * time.Hour
			}
		} else {
			state = "rejected-terminal"
			delivery = "suppressed"
		}
	}
	if !c.Enabled {
		delivery = "suppressed"
		if c.Mode == "A" {
			body = ""
			state = "suppressed"
		}
	}
	if (cmd.CommandType == 239 || cmd.CommandType == 514 || cmd.CommandType == 508) && state == "rejected-terminal" {
		body = ""
	}
	expiry := first.Add(ttl).UnixMilli()
	if now.UnixMilli() >= expiry {
		body = ""
		state = "expired"
		delivery = "expired"
	}
	var rows, deviceRows int
	var total, deviceBytes int64
	if e = tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(sum(length(CAST(body AS BLOB))+length(CAST(digest AS BLOB))+length(CAST(command_id AS BLOB))+length(CAST(target AS BLOB))+256),0),COALESCE(sum(CASE WHEN target=? THEN 1 ELSE 0 END),0),COALESCE(sum(CASE WHEN target=? THEN length(CAST(body AS BLOB))+length(CAST(digest AS BLOB))+length(CAST(command_id AS BLOB))+length(CAST(target AS BLOB))+256 ELSE 0 END),0) FROM query_retention_v1`, target, target).Scan(&rows, &total, &deviceRows, &deviceBytes); e != nil {
		return zero, e
	}
	if er, eb, edr, edb, err := q.multiBudgetTx(ctx, tx, target); err != nil {
		return zero, err
	} else {
		rows += er
		total += eb
		deviceRows += edr
		deviceBytes += edb
	}
	if cr, cb, cdr, cdb, e := q.captureBudgetTx(ctx, tx, target); e != nil {
		return zero, e
	} else {
		rows += cr
		total += cb
		deviceRows += cdr
		deviceBytes += cdb
	}
	// Logical retained-byte budget includes identifiers and a conservative fixed
	// allowance for scalar/status metadata. SQLite pages/WAL are separate.
	size := int64(len(body) + len(digest) + len(id) + len(target) + 256)
	if rows >= q.options.MaxRows || deviceRows >= q.options.MaxDeviceRows || total+size > q.options.MaxBytes || deviceBytes+size > q.options.MaxDeviceBytes {
		return zero, ErrQueryRetentionFull
	}
	_, e = tx.ExecContext(ctx, `INSERT INTO query_retention_v1(command_id,target,type,mode,policy_version,first_admit,body_expires,terminal_at,dedup_expires,data_state,delivery_state,body,digest,ready) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)`, id, target, cmd.CommandType, c.Mode, c.Version, first.UnixMilli(), expiry, terminal, dedup, state, delivery, body, digest, ready)
	if e != nil {
		return zero, e
	}
	if e = q.ReleaseTx(ctx, tx, id, now); e != nil {
		return zero, e
	}
	return q.rowTx(ctx, tx, id)
}
func (q *QueryRetention) ConfigTx(ctx context.Context, tx *sql.Tx) (QueryRetentionConfig, error) {
	return q.configTx(ctx, tx)
}

// DigestBytes delegates to the configured provider; runtime key creation occurs only at first activation.
func (q *QueryRetention) DigestBytes(b []byte) (string, error) { return q.options.Digest(b) }
func (q *QueryRetention) ReleaseTx(ctx context.Context, tx *sql.Tx, id string, now time.Time) error {
	if e := q.lock(ctx, tx); e != nil {
		return e
	}
	r, e := q.rowTx(ctx, tx, id)
	if errors.Is(e, sql.ErrNoRows) {
		return nil
	}
	if e != nil {
		return e
	}
	c, e := q.configTx(ctx, tx)
	if e != nil {
		return e
	}
	cmd, bindingErr := q.enrolledCommandTx(ctx, tx, id)
	bindingOK := bindingErr == nil && cmd.Target == r.Target && cmd.CommandType == r.Type && !cmd.DryRun
	if errors.Is(bindingErr, ErrQueryTerminalConflict) {
		r.DataState = "terminal_conflict"
	}
	if r.Type == 514 {
		url, _, routeErr := q.ExtendedResultsRecipientTx(ctx, tx, id)
		if routeErr != nil && !errors.Is(routeErr, ErrQueryOwnerChanged) {
			return routeErr
		}
		if url == "" && (r.DeliveryState == "waiting" || r.DeliveryState == "pending" || r.DeliveryState == "retry") {
			r.DeliveryState = "suppressed"
		}
	}
	// Lost/deleted ownership must block delivery, not prevent expiry of retained
	// online copies. Do not use a mutable replacement command to confirm a body.
	if !bindingOK && (r.DeliveryState == "waiting" || r.DeliveryState == "pending" || r.DeliveryState == "retry") {
		r.DeliveryState = "suppressed"
	}
	// Expiry evidence remains usable even if the original command was deleted.
	// Missing ownership prevents delivery, but cannot keep expired copies alive.
	if r.TerminalAt == 0 {
		var anchored int64
		var terminalState string
		anchorErr := tx.QueryRowContext(ctx, `SELECT terminal_at,terminal_state FROM query_retention_enrollment_v1 WHERE command_id=?`, id).Scan(&anchored, &terminalState)
		if anchorErr != nil && !errors.Is(anchorErr, sql.ErrNoRows) {
			return anchorErr
		}
		if anchored > 0 && terminalState != "" {
			r.TerminalAt = anchored
			days := 30
			if r.Mode == "A" {
				days = 7
			}
			r.DedupExpires = time.UnixMilli(max(r.FirstAdmit, anchored)).Add(time.Duration(days) * 24 * time.Hour).UnixMilli()
		}
	}
	// Check expiry before confirmation: late terminal evidence cannot resurrect.
	if now.UnixMilli() >= r.BodyExpires {
		r.Body = nil
		if r.DataState != "conflict" {
			r.DataState = "expired"
		}
		if r.DeliveryState != "inflight" && r.DeliveryState != "delivered" {
			r.DeliveryState = "expired"
		}
	}
	if !c.Enabled && (r.DeliveryState == "waiting" || r.DeliveryState == "pending" || r.DeliveryState == "retry") {
		r.DeliveryState = "suppressed"
	}
	if bindingOK && cmd.TerminalAt.Valid && cmd.TerminalState.Valid && (cmd.TerminalState.String == "succeeded" || cmd.TerminalState.String == "failed" || cmd.TerminalState.String == "cancelled") {
		if r.TerminalAt == 0 {
			r.TerminalAt = cmd.TerminalAt.Time.UnixMilli()
			days := 30
			if r.Mode == "A" {
				days = 7
			}
			r.DedupExpires = time.UnixMilli(max(r.FirstAdmit, r.TerminalAt)).Add(time.Duration(days) * 24 * time.Hour).UnixMilli()
		}
		if cmd.TerminalState.String == "succeeded" && r.DataState == "provisional" && len(r.Body) > 0 {
			r.DataState = "confirmed"
			if r.Mode == "B" {
				r.BodyExpires = time.UnixMilli(r.FirstAdmit).Add(7 * 24 * time.Hour).UnixMilli()
			}
		} else if cmd.TerminalState.String != "succeeded" && r.DataState == "provisional" {
			r.DataState = "rejected-terminal"
			if r.DeliveryState != "inflight" && r.DeliveryState != "delivered" {
				r.DeliveryState = "suppressed"
			}
		}
	}
	if (r.Type == 514 || r.Type == 508) && r.DataState == "conflict" {
		r.Body = nil
	}
	if (r.Type == 239 || r.Type == 514 || r.Type == 508) && (r.DataState == "rejected-terminal" || r.DataState == "terminal_conflict") {
		r.Body = nil
	}
	if r.TerminalAt > 0 && r.DedupExpires > 0 && now.UnixMilli() >= r.DedupExpires {
		return q.purgeTerminalQueryTx(ctx, tx, id, now)
	}
	if r.ready && r.DataState == "confirmed" && r.DeliveryState == "waiting" && len(r.Body) > 0 {
		r.DeliveryState = "pending"
	}
	_, e = tx.ExecContext(ctx, `UPDATE query_retention_v1 SET body=?,body_expires=?,data_state=?,delivery_state=?,terminal_at=?,dedup_expires=?,digest=? WHERE command_id=?`, string(r.Body), r.BodyExpires, r.DataState, r.DeliveryState, r.TerminalAt, r.DedupExpires, r.digest, id)
	if e != nil {
		return e
	}
	if r.Type == 508 {
		if e = q.syncMultiItemsTx(ctx, tx, id, r, now); e != nil {
			return e
		}
	}
	if now.UnixMilli() >= r.BodyExpires {
		return retireExpiredRetentionInboxTx(ctx, tx, id, now)
	}
	return nil
}
func (q *QueryRetention) GetTx(ctx context.Context, tx *sql.Tx, id string, now time.Time) (QueryRetentionRecord, error) {
	if e := q.ReleaseTx(ctx, tx, id, now); e != nil {
		return QueryRetentionRecord{}, e
	}
	return q.rowTx(ctx, tx, id)
}

// SweepTx is independent of business processing and never infers command success.
// Terminal query evidence, including its report inbox and enrollment, is removed
// at dedup expiry. Old reports never create commands/enrollment. UNKNOWN identity
// remains bounded and is not evicted to make room.
func (q *QueryRetention) SweepTx(ctx context.Context, tx *sql.Tx, now time.Time) error {
	if e := q.lock(ctx, tx); e != nil {
		return e
	}
	if e := q.sweepCaptureTx(ctx, tx, now); e != nil {
		return e
	}
	rows, e := tx.QueryContext(ctx, `SELECT command_id FROM query_retention_v1`)
	if e != nil {
		return e
	}
	var ids []string
	for rows.Next() {
		var id string
		if e = rows.Scan(&id); e != nil {
			rows.Close()
			return e
		}
		ids = append(ids, id)
	}
	e = rows.Err()
	rows.Close()
	if e != nil {
		return e
	}
	// 逐行隔离（2026-11-23）：单行 ReleaseTx 失败不得中止整轮清理——此前任一行
	// 报错都会让 Sweep 恒败，而实时结果路径把 Sweep 当前置，等于一行坏数据
	// 拒绝全部实时结果。失败行留审计（每轮仅首行，防刷屏），其余行照常清理。
	rowFailed := false
	for _, id := range ids {
		if e = q.ReleaseTx(ctx, tx, id, now); e != nil {
			if !rowFailed {
				rowFailed = true
				_ = q.db.InsertAudit(ctx, tx, "retention_sweep_row_failed", id,
					"ReleaseTx failed; row skipped this round: "+e.Error(), now)
			}
			e = nil
		}
	}
	// Terminal commands that never admitted a result do not leave permanent
	// enrollment metadata. This creation-time bound only shortens provenance;
	// any admitted result uses its own admission-time frozen policy and deadline.
	_, e = tx.ExecContext(ctx, `DELETE FROM query_retention_enrollment_v1 WHERE terminal_at>0 AND terminal_at + CASE mode WHEN 'A' THEN 604800000 ELSE 2592000000 END <= ? AND NOT EXISTS(SELECT 1 FROM query_retention_v1 q WHERE q.command_id=query_retention_enrollment_v1.command_id)`, now.UnixMilli())
	return e
}
func (q *QueryRetention) Sweep(ctx context.Context, now time.Time) error {
	return q.transaction(ctx, func(tx *sql.Tx) error { return q.SweepTx(ctx, tx, now) })
}
func (q *QueryRetention) Record(ctx context.Context, target, id string, now time.Time, includeBody bool) (r QueryRetentionRecord, e error) {
	missing := false
	e = q.transaction(ctx, func(tx *sql.Tx) error {
		var err error
		r, err = q.GetTx(ctx, tx, id, now)
		if errors.Is(err, sql.ErrNoRows) {
			missing = true
			return nil
		}
		if err != nil {
			return err
		}
		if r.Target != target {
			missing = true
			return nil
		}
		if !includeBody {
			r.Body = nil
		}
		return nil
	})
	if e == nil && missing {
		r = QueryRetentionRecord{}
		e = sql.ErrNoRows
	}
	return
}
func (q *QueryRetention) List(ctx context.Context, target string, now time.Time) (out []QueryRetentionRecord, e error) {
	e = q.transaction(ctx, func(tx *sql.Tx) error {
		if err := q.SweepTx(ctx, tx, now); err != nil {
			return err
		}
		rows, err := tx.QueryContext(ctx, `SELECT `+queryColumns+` FROM query_retention_v1 WHERE target=? ORDER BY first_admit,command_id`, target)
		if err != nil {
			return err
		}
		defer rows.Close()
		for rows.Next() {
			r, err := scanQuery(rows)
			if err != nil {
				return err
			}
			r.Body = nil
			out = append(out, r)
		}
		return rows.Err()
	})
	return
}
func (q *QueryRetention) AcquirePermit(ctx context.Context, id string, now time.Time) (p QuerySendPermit, ok bool, e error) {
	return q.AcquireRecipientPermit(ctx, id, now, nil)
}

// resolve is SQL-only and runs within the ownership/config/permit transaction.
// The sender uses only the returned recipient, never a later device mapping.
func (q *QueryRetention) AcquireRecipientPermit(ctx context.Context, id string, now time.Time, resolve func(*sql.Tx, string) (string, error)) (p QuerySendPermit, ok bool, e error) {
	e = q.transaction(ctx, func(tx *sql.Tx) error {
		r, err := q.GetTx(ctx, tx, id, now)
		if errors.Is(err, sql.ErrNoRows) {
			return nil
		}
		if err != nil {
			return err
		}
		c, err := q.configTx(ctx, tx)
		if err != nil {
			return err
		}
		if !c.Enabled || r.DataState != "confirmed" || (r.DeliveryState != "pending" && r.DeliveryState != "retry") || len(r.Body) == 0 || now.UnixMilli() < r.NextAttempt {
			return nil
		}
		owner, err := q.enrollmentOwnerTx(ctx, tx, id)
		if err != nil {
			return err
		}
		if owner.RobotID == "" {
			recipient, err := q.Runtime503RecipientTx(ctx, tx, id)
			if err != nil {
				return err
			}
			if r.Type != 503 || recipient == "" || resolve == nil {
				return q.deferQueryRecipientTx(ctx, tx, id, now)
			}
		}

		recipient := ""
		if r.Type == 514 {
			recipient, _, err = q.ExtendedResultsRecipientTx(ctx, tx, id)
			if err != nil {
				return err
			}
			if recipient == "" {
				return q.deferQueryRecipientTx(ctx, tx, id, now)
			}
		} else if r.Type == 239 {
			var handled bool
			recipient, handled, err = q.Query239RecipientTx(ctx, tx, id)
			if err != nil {
				return err
			}
			if !handled || recipient == "" {
				return q.deferQueryRecipientTx(ctx, tx, id, now)
			}
		} else if r.Type == 503 || r.Type == 505 {
			recipient, err = q.frozenOrdinaryQueryRecipientTx(ctx, tx, id, r.Type, owner)
			if err != nil {
				return err
			}
			if recipient == "" {
				return q.deferQueryRecipientTx(ctx, tx, id, now)
			}
		} else if resolve != nil {
			recipient, err = resolve(tx, owner.RobotID)
			if err != nil {
				return err
			}
			if recipient == "" {
				return q.deferQueryRecipientTx(ctx, tx, id, now)
			}
		}

		if r.Type == 508 {
			return nil
		} // Per-item permits only; never send the parent marker.
		res, err := tx.ExecContext(ctx, `UPDATE query_retention_v1 SET delivery_state='inflight',permit=permit+1,permit_version=? WHERE command_id=? AND delivery_state IN ('pending','retry')`, c.Version, id)
		if err = reliableOne(res, err); err != nil {
			return err
		}
		wireBody := r.Body
		if r.Type == 239 {
			wireBody, err = Query239WireBody(id, r.Body)
			if err != nil {
				return err
			}
		}
		if r.Type == 514 {
			var v map[string]json.RawMessage
			if err = json.Unmarshal(r.Body, &v); err != nil {
				return err
			}
			v["messageId"], _ = json.Marshal(id)
			wireBody, err = json.Marshal(v)
			if err != nil {
				return err
			}
		}
		p = QuerySendPermit{CommandID: id, Target: r.Target, RobotID: owner.RobotID, RecipientURL: recipient, Body: wireBody, Version: c.Version, Sequence: r.permit + 1}
		ok = true
		return nil
	})
	if e != nil {
		p = QuerySendPermit{}
		ok = false
	}
	return
}
func (q *QueryRetention) CompletePermit(ctx context.Context, p QuerySendPermit, httpStatus int, retry bool, now time.Time) error {
	retry = retry && p.Sequence <= 3
	delay := time.Second * time.Duration(1<<min(max(p.Sequence-1, 0), 2))
	return q.CompletePermitScheduled(ctx, p, httpStatus, retry, now, now.Add(delay))
}

// CompletePermitScheduled consumes the real sender's bounded retry schedule.
func (q *QueryRetention) CompletePermitScheduled(ctx context.Context, p QuerySendPermit, httpStatus int, retry bool, now, next time.Time) error {
	if p.CaptureEventID != "" {
		return q.completeCapture(ctx, p, httpStatus, retry, now, next)
	}
	if p.ItemIndex != nil {
		return q.completeMultiPermit(ctx, p, httpStatus, retry, now, next)
	}
	if retry && next.Before(now) {
		return errors.New("invalid retry schedule")
	}
	if httpStatus < 0 || httpStatus > 599 {
		return errors.New("invalid HTTP result")
	}
	return q.transaction(ctx, func(tx *sql.Tx) error {
		if e := q.lock(ctx, tx); e != nil {
			return e
		}
		r, e := q.rowTx(ctx, tx, p.CommandID)
		if e != nil {
			return e
		}
		var version int64
		if e = tx.QueryRowContext(ctx, `SELECT permit_version FROM query_retention_v1 WHERE command_id=?`, p.CommandID).Scan(&version); e != nil {
			return e
		}
		if r.Target != p.Target || r.DeliveryState != "inflight" || r.permit != p.Sequence || version != p.Version {
			return errors.New("stale query send permit")
		}
		c, e := q.configTx(ctx, tx)
		if e != nil {
			return e
		}
		state := "failed"
		if httpStatus >= 200 && httpStatus < 300 {
			state = "delivered"
		} else if retry && c.Enabled && c.LastDisabledVersion <= p.Version && now.UnixMilli() < r.BodyExpires {
			state = "retry"
		} else if !c.Enabled || c.LastDisabledVersion > p.Version {
			state = "suppressed"
		}
		_, e = tx.ExecContext(ctx, `UPDATE query_retention_v1 SET delivery_state=?,http_status=?,next_attempt=? WHERE command_id=?`, state, httpStatus, next.UnixMilli(), p.CommandID)
		if e != nil {
			return e
		}
		return q.ReleaseTx(ctx, tx, p.CommandID, now)
	})
}

// Recovery cannot know whether an in-flight network write reached its receiver.
// It records uncertainty and does not silently resend after a process crash.
func (q *QueryRetention) RecoverInflight(ctx context.Context, now time.Time) error {
	return q.transaction(ctx, func(tx *sql.Tx) error {
		if e := q.lock(ctx, tx); e != nil {
			return e
		}
		if _, e := tx.ExecContext(ctx, `UPDATE query_retention_v1 SET delivery_state='delivery_unknown' WHERE delivery_state='inflight'`); e != nil {
			return e
		}
		if q.options.Enable508 || q.options.Enable514 {
			if _, e := tx.ExecContext(ctx, `UPDATE d2_extended_results_items_v1 SET delivery_state='delivery_unknown' WHERE delivery_state='inflight'`); e != nil {
				return e
			}
		}
		if q.captureEnabled {
			if _, e := tx.ExecContext(ctx, `UPDATE d2_message_capture_observations_v1 SET delivery_state='delivery_unknown' WHERE delivery_state='inflight'`); e != nil {
				return e
			}
		}
		return q.SweepTx(ctx, tx, now)
	})
}

// An unavailable recipient is not a send attempt. Defer only the next eligibility
// check so an old blocked page cannot monopolize the bounded candidate queue.
// No body/ownership/grant/permit/state is changed, and an unknown inflight result
// never enters this path. Due sorts this persistent deadline before admission age.
func (q *QueryRetention) deferQueryRecipientTx(ctx context.Context, tx *sql.Tx, id string, now time.Time) error {
	_, err := tx.ExecContext(ctx, `UPDATE query_retention_v1 SET next_attempt=? WHERE command_id=? AND delivery_state IN ('pending','retry')`, now.Add(time.Second).UnixMilli(), id)
	return err
}

// Due returns bounded bodyless candidates. Acquisition rechecks config/expiry in
// a write transaction; listing is not permission to send.
func (q *QueryRetention) Due(ctx context.Context, now time.Time, limit int) (out []string, e error) {
	if limit < 1 || limit > 100 {
		limit = 32
	}
	e = q.transaction(ctx, func(tx *sql.Tx) error {
		if err := q.SweepTx(ctx, tx, now); err != nil {
			return err
		}
		rows, err := tx.QueryContext(ctx, `SELECT command_id FROM query_retention_v1 WHERE type<>508 AND delivery_state IN ('pending','retry') AND next_attempt<=? ORDER BY next_attempt,first_admit,command_id LIMIT ?`, now.UnixMilli(), limit)
		if err != nil {
			return err
		}
		defer rows.Close()
		for rows.Next() {
			var id string
			if err = rows.Scan(&id); err != nil {
				return err
			}
			out = append(out, id)
		}
		return rows.Err()
	})
	return
}
func (q *QueryRetention) PendingCommands(ctx context.Context, now time.Time, limit int) ([]string, error) {
	return q.Due(ctx, now, limit)
}
func (q *QueryRetention) Admit(ctx context.Context, target, id string, item json.RawMessage, now time.Time) (r QueryRetentionRecord, e error) {
	// Commit expiry independently of the new input's validity. Otherwise a
	// rejected replay/provider error rolls back erasure of already expired data.
	// Caller-owned AdmitTx/ReserveTx paths rely on their owner's maintenance
	// boundary (the reliable inbox does this before admission and processing).
	if e = q.Sweep(ctx, now); e != nil {
		return
	}

	e = q.transaction(ctx, func(tx *sql.Tx) error {
		var err error
		r, err = q.AdmitTx(ctx, tx, target, id, item, now, now)
		return err
	})
	return
}

// Caller-owned transactions must hold this owner after an uncertain Commit.
func (q *QueryRetention) MarkCommitUncertain() { q.poisoned.Store(true) }

// Legacy snapshots never carry policy mode. A mismatched gate on reopen is
// rejected rather than silently resetting policy or resurrecting delivery.
func queryLegacyGateTx(ctx context.Context, tx *sql.Tx) (bool, bool, error) {
	var n int
	if e := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_master WHERE type='table' AND name='admin_settings'`).Scan(&n); e != nil {
		return false, false, e
	}
	if n == 0 {
		return true, false, nil
	}
	var raw string
	e := tx.QueryRowContext(ctx, `SELECT value FROM admin_settings WHERE key='event_callback_config'`).Scan(&raw)
	if errors.Is(e, sql.ErrNoRows) {
		return true, false, nil
	}
	if e != nil {
		return false, false, e
	}
	var config struct {
		PushEventCallback *bool
		PushImage         *bool
	}
	if e = json.Unmarshal([]byte(raw), &config); e != nil || config.PushEventCallback == nil {
		return false, true, errors.New("malformed legacy callback gate")
	}
	return *config.PushEventCallback, true, nil
}

// Reject partial or unknown candidate namespaces before any CREATE. This is not
// a migration path; exact shape mismatch requires a separately reviewed change.
func validateQueryRetentionSchema(ctx context.Context, tx *sql.Tx) error {
	expected := map[string]string{}
	for _, ddl := range strings.Split(querySchema, ";") {
		ddl = strings.TrimSpace(ddl)
		if ddl == "" {
			continue
		}
		fields := strings.Fields(ddl)
		// CREATE TABLE/INDEX IF NOT EXISTS <name>(...)
		name := strings.SplitN(fields[5], "(", 2)[0]
		expected[name] = ddl
	}
	expected["query_retention_route_v1"] = queryFrozenRouteDDL
	for name, ddl := range queryEnrollmentGuards {
		expected[name] = ddl
	}
	rows, err := tx.QueryContext(ctx, `SELECT name,sql FROM sqlite_master WHERE lower(name) GLOB 'query_retention_*' OR (lower(tbl_name) GLOB 'query_retention_*' AND sql IS NOT NULL)`)
	if err != nil {
		return err
	}
	defer rows.Close()
	normalize := func(s string) string {
		// Exact supported DDL, preserving quoted constraint semantics.
		// SQLite omits IF NOT EXISTS in sqlite_master. Unknown formatting is
		// rejected rather than guessed or automatically migrated.
		return strings.TrimSpace(strings.Replace(s, " IF NOT EXISTS ", " ", 1))
	}
	count := 0
	routePresent := false
	for rows.Next() {
		var name, ddl string
		if err := rows.Scan(&name, &ddl); err != nil {
			return err
		}
		if name == "query_retention_route_v1" {
			routePresent = true
		}
		want, ok := expected[name]
		if name == "query_retention_v1" {
			for _, check := range supportedQueryTypeChecks {
				if normalize(ddl) == normalize(strings.Replace(want, "(503,505,506,507)", check, 1)) {
					want = ddl
					break
				}
			}
		}
		if !ok || normalize(ddl) != normalize(want) {
			return errors.New("unsupported query retention schema shape")
		}
		count++
	}
	if err := rows.Err(); err != nil {
		return err
	}
	if count != 0 && count != len(expected) && !(count == len(expected)-1 && !routePresent) {
		return errors.New("partial query retention namespace; no automatic migration")
	}
	return nil
}

// No permanent query fence is left. Public Submit allocates server UUIDs; a
// replay only looks up an existing enrolled command and cannot recreate one.
func (q *QueryRetention) purgeTerminalQueryTx(ctx context.Context, tx *sql.Tx, id string, now time.Time) error {
	if err := retireExpiredRetentionInboxTx(ctx, tx, id, now); err != nil {
		return err
	}
	var exists int
	if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_master WHERE name='d2_inbox_disposition_v1'`).Scan(&exists); err != nil {
		return err
	}
	if exists != 0 {
		if _, err := tx.ExecContext(ctx, `DELETE FROM reliable_inbox_v1 WHERE state='DONE' AND EXISTS(SELECT 1 FROM d2_inbox_disposition_v1 d WHERE d.command_id=? AND d.scope=reliable_inbox_v1.scope AND d.device_id=reliable_inbox_v1.device_id AND d.event_id=reliable_inbox_v1.event_id)`, id); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `DELETE FROM d2_inbox_disposition_v1 WHERE command_id=?`, id); err != nil {
			return err
		}
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM query_retention_v1 WHERE command_id=?`, id); err != nil {
		return err
	}
	_, err := tx.ExecContext(ctx, `DELETE FROM query_retention_enrollment_v1 WHERE command_id=?`, id)
	return err
}
