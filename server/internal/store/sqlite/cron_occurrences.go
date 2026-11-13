package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"time"
)

// CronOccurrence stores no payload. The digest binds the job read again on retry.
// Terminal records are durable admission evidence, independent of generic 24h idempotency.
type CronOccurrence struct {
	JobID         string
	ScheduledMS   int64
	Digest        string
	Revision      int64
	State         string
	Fence         int64
	Attempts      int
	CommandID     string
	Reason        string
	LeaseMS       int64
	NextAttemptMS int64
	CreatedMS     int64
	UpdatedMS     int64
}

const cronOccurrenceSchema = `
CREATE TABLE IF NOT EXISTS cron_job_versions(job_id TEXT PRIMARY KEY, revision INTEGER NOT NULL CHECK(typeof(revision)='integer' AND revision>0), legacy_origin INTEGER NOT NULL CHECK(legacy_origin IN (0,1)));
INSERT OR IGNORE INTO cron_job_versions SELECT job_id, 1, 1 FROM cron_jobs;
CREATE TRIGGER IF NOT EXISTS cron_revision_insert AFTER INSERT ON cron_jobs BEGIN
 INSERT INTO cron_job_versions VALUES(NEW.job_id,1,0) ON CONFLICT(job_id) DO UPDATE SET revision=revision+1; END;
CREATE TRIGGER IF NOT EXISTS cron_revision_update AFTER UPDATE ON cron_jobs BEGIN
 UPDATE cron_job_versions SET revision=revision+1 WHERE job_id=NEW.job_id; END;
CREATE TRIGGER IF NOT EXISTS cron_revision_delete AFTER DELETE ON cron_jobs BEGIN
 UPDATE cron_job_versions SET revision=revision+1 WHERE job_id=OLD.job_id; END;
CREATE TABLE IF NOT EXISTS cron_occurrences(
 job_id TEXT NOT NULL, scheduled_ms INTEGER NOT NULL, digest TEXT NOT NULL,
 revision INTEGER NOT NULL, state TEXT NOT NULL CHECK(state IN ('claimed','retry_wait','manual_review','committed','rejected','skipped_inflight','cancelled')),
 fence INTEGER NOT NULL CHECK(typeof(fence)='integer' AND fence>0), attempts INTEGER NOT NULL, command_id TEXT NOT NULL DEFAULT '', reason TEXT NOT NULL DEFAULT '',
 lease_ms INTEGER NOT NULL, next_attempt_ms INTEGER NOT NULL, created_ms INTEGER NOT NULL, updated_ms INTEGER NOT NULL,
 PRIMARY KEY(job_id,scheduled_ms));
CREATE UNIQUE INDEX IF NOT EXISTS cron_one_pending_job ON cron_occurrences(job_id)
 WHERE state IN ('claimed','retry_wait','manual_review');
CREATE INDEX IF NOT EXISTS cron_retry_due ON cron_occurrences(state,next_attempt_ms,lease_ms);
`

func (db *DB) migrateCronOccurrences() error {
	return db.withTx(context.Background(), func(tx *sql.Tx) error {
		if _, err := tx.Exec(cronOccurrenceSchema); err != nil {
			return err
		}
		if err := verifyCronSchemaShape(tx); err != nil {
			return err
		}
		_, err := tx.Exec(`INSERT OR IGNORE INTO schema_migrations(version,applied_at) VALUES(5,?)`, time.Now().UnixMilli())
		return err
	})
}

func (db *DB) GetCronJobTx(ctx context.Context, tx *sql.Tx, id string) (CronJob, bool, error) {
	rows, err := tx.QueryContext(ctx, `SELECT job_id,name,tenant,actor,target,command_type,payload,cron_expr,risk_class,approval_id,enabled,last_fire_ms,next_fire_ms,last_command_id,created_ms,COALESCE(timezone,'UTC') FROM cron_jobs WHERE job_id=?`, id)
	if err != nil {
		return CronJob{}, false, err
	}
	defer rows.Close()
	jobs, err := collectCronJobs(rows)
	if err != nil || len(jobs) == 0 {
		return CronJob{}, false, err
	}
	return jobs[0], true, nil
}
func (db *DB) CronRevisionTx(ctx context.Context, tx *sql.Tx, id string) (int64, error) {
	var rev int64
	err := tx.QueryRowContext(ctx, `SELECT revision FROM cron_job_versions WHERE job_id=?`, id).Scan(&rev)
	return rev, err
}
func (db *DB) GetCronOccurrenceTx(ctx context.Context, tx *sql.Tx, id string, slot int64) (CronOccurrence, bool, error) {
	var o CronOccurrence
	err := db.query(ctx, tx)(`SELECT job_id,scheduled_ms,digest,revision,state,fence,attempts,command_id,reason,lease_ms,next_attempt_ms,created_ms,updated_ms FROM cron_occurrences WHERE job_id=? AND scheduled_ms=?`, id, slot).Scan(&o.JobID, &o.ScheduledMS, &o.Digest, &o.Revision, &o.State, &o.Fence, &o.Attempts, &o.CommandID, &o.Reason, &o.LeaseMS, &o.NextAttemptMS, &o.CreatedMS, &o.UpdatedMS)
	if errors.Is(err, sql.ErrNoRows) {
		return o, false, nil
	}
	return o, err == nil, err
}

// CronPendingState exposes a blocked/retrying occurrence to administrative reads.
// Errors must be propagated rather than rendered as an empty status.
func (db *DB) CronPendingState(ctx context.Context, id string) (string, string, error) {
	var state, reason string
	err := db.sql.QueryRowContext(ctx, `SELECT state,reason FROM cron_occurrences WHERE job_id=? AND state IN ('claimed','retry_wait','manual_review')`, id).Scan(&state, &reason)
	if errors.Is(err, sql.ErrNoRows) {
		return "", "", nil
	}
	return state, reason, err
}

// CronOccurrenceView is an administrative projection, never a retry/clear action.
type CronOccurrenceView struct {
	JobID         string `json:"jobId"`
	ScheduledMS   int64  `json:"scheduledAtMs"`
	State         string `json:"admissionState"`
	Reason        string `json:"blockedReasonCode"`
	StartedMS     int64  `json:"firstStartedAtMs"`
	UpdatedMS     int64  `json:"updatedAtMs"`
	NextAttemptMS int64  `json:"nextAttemptAtMs"`
	Attempts      int    `json:"attemptCount"`
}

func (db *DB) OpenCronOccurrences(ctx context.Context) ([]CronOccurrenceView, error) {
	rows, e := db.sql.QueryContext(ctx, `SELECT job_id,scheduled_ms,state,reason,created_ms,updated_ms,next_attempt_ms,attempts FROM cron_occurrences WHERE state IN ('claimed','retry_wait','manual_review') ORDER BY created_ms,job_id`)
	if e != nil {
		return nil, e
	}
	defer rows.Close()
	out := []CronOccurrenceView{}
	for rows.Next() {
		var v CronOccurrenceView
		if e = rows.Scan(&v.JobID, &v.ScheduledMS, &v.State, &v.Reason, &v.StartedMS, &v.UpdatedMS, &v.NextAttemptMS, &v.Attempts); e != nil {
			return nil, e
		}
		out = append(out, v)
	}
	return out, rows.Err()
}

func (db *DB) stopPendingCronTx(ctx context.Context, tx *sql.Tx, id, reason string) error {
	res, e := tx.ExecContext(ctx, `UPDATE cron_occurrences SET state='manual_review',reason=?,fence=fence+1,updated_ms=? WHERE job_id=? AND state IN ('claimed','retry_wait')`, reason, time.Now().UnixMilli(), id)
	if e != nil {
		return e
	}
	n, e := res.RowsAffected()
	if e != nil || n == 0 {
		return e
	}
	return db.InsertAudit(ctx, tx, "cron_manual_review", id, reason, time.Now().UTC())
}

func (db *DB) CronLegacyOriginTx(ctx context.Context, tx *sql.Tx, id string) (bool, error) {
	var origin int
	err := tx.QueryRowContext(ctx, `SELECT legacy_origin FROM cron_job_versions WHERE job_id=?`, id).Scan(&origin)
	return origin == 1, err
}

// Draft v5 databases from development are deliberately not upgraded in place.
// Production migration is v4 (or older) -> this final v5 shape, with old writers stopped.
func (db *DB) verifyCronSchemaShape() error {
	return verifyCronSchemaShape(db.sql)
}

func verifyCronSchemaShape(q interface{ QueryRow(string, ...any) *sql.Row }) error {
	var origin int
	if err := q.QueryRow(`SELECT count(*) FROM pragma_table_info('cron_job_versions') WHERE name='legacy_origin'`).Scan(&origin); err != nil {
		return err
	}
	if origin != 1 {
		return fmt.Errorf("sqlite: unsupported draft cron schema v5: missing legacy_origin")
	}
	objects := []struct {
		name, prefix string
		trigger      bool
	}{
		{"cron_job_versions", "TABLE", false}, {"cron_occurrences", "TABLE", false},
		{"cron_revision_insert", "TRIGGER", true}, {"cron_revision_update", "TRIGGER", true}, {"cron_revision_delete", "TRIGGER", true},
		{"cron_one_pending_job", "UNIQUE INDEX", false}, {"cron_retry_due", "INDEX", false},
	}
	// Accept the exact format SQLite stores for our own DDL. Do not fold case
	// or internal whitespace: quoted SQL literals must remain distinguishable.
	normalize := func(ddl, prefix string) string {
		v := strings.TrimSpace(ddl)
		v = strings.TrimPrefix(v, "CREATE "+prefix+" IF NOT EXISTS ")
		if v == strings.TrimSpace(ddl) {
			v = strings.TrimPrefix(v, "CREATE "+prefix+" ")
		}
		return strings.TrimSuffix(v, ";")
	}
	for _, object := range objects {
		marker := "CREATE " + object.prefix + " IF NOT EXISTS " + object.name
		start := strings.Index(cronOccurrenceSchema, marker)
		if start < 0 {
			return fmt.Errorf("sqlite: missing canonical cron DDL %s", object.name)
		}
		canonical := cronOccurrenceSchema[start:]
		terminator := ";"
		if object.trigger {
			terminator = "END;"
		}
		stop := strings.Index(canonical, terminator)
		if stop < 0 {
			return fmt.Errorf("sqlite: incomplete canonical cron DDL %s", object.name)
		}
		canonical = canonical[:stop+len(terminator)]
		var actual string
		if err := q.QueryRow(`SELECT sql FROM sqlite_master WHERE name=?`, object.name).Scan(&actual); err != nil {
			return fmt.Errorf("sqlite: missing cron schema object %s: %w", object.name, err)
		}
		if normalize(actual, object.prefix) != normalize(canonical, object.prefix) {
			return fmt.Errorf("sqlite: unsupported cron schema definition: %s", object.name)
		}
	}
	return nil
}
