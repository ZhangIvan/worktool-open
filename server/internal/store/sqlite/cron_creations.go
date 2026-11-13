package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const CronCreationWindowMS int64 = 24 * 60 * 60 * 1000

var (
	ErrCronCreationKeyInvalid = errors.New("cron creation: invalid intent key")
	ErrCronCreationTime       = errors.New("cron creation: untrusted clock")
	ErrCronCreationExpired    = errors.New("cron creation: intent expired")
	ErrCronCreationOwner      = errors.New("cron creation: credential ownership mismatch")
	ErrCronCreationConflict   = errors.New("cron creation: changed intent parameters")
	ErrCronCreationUnresolved = errors.New("cron creation: no owned receipt")
	cronCreationKeyPattern    = regexp.MustCompile(`^cc1\.([1-9][0-9]{12})\.[0-9a-f]{32}$`)
	cronCreationDigestPattern = regexp.MustCompile(`^[0-9a-f]{64}$`)
)

// ParseCronCreationKey is only format parsing. Time acceptance is checked under
// the authenticated writer lock, never against client time or before that lock.
func ParseCronCreationKey(key string) (int64, error) {
	m := cronCreationKeyPattern.FindStringSubmatch(key)
	if m == nil {
		return 0, ErrCronCreationKeyInvalid
	}
	n, err := strconv.ParseInt(m[1], 10, 64)
	if err != nil {
		return 0, ErrCronCreationKeyInvalid
	}
	return n, nil
}

// Receipts contain no payload, request fields, raw credential, or user identity.
// A full authenticated credential hash is stored privately as ownership, not as
// a stable human identity. Keys are GLOBAL within this endpoint, not per owner.
type CronCreationReceipt struct {
	Key       string
	JobID     string
	CreatedMS int64
	ExpiresMS int64
}
type CronCreationResult struct {
	Receipt      CronCreationReceipt
	Job          *CronJob
	Replayed     bool
	Expired      bool
	ServerTimeMS int64
}

// Separate v6 DDL intentionally leaves the shared base schema and controlled
// 6001/6002/6003 manifests/fences byte-for-byte unchanged. Never clean up these
// minimal receipts, even after expiry/job deletion: they are non-resurrection
// evidence. No foreign key cascades to jobs or credentials are permitted.
const cronCreationSchema = `
CREATE TABLE cron_creation_receipts (
 intent_key TEXT PRIMARY KEY,
 owner_hash TEXT NOT NULL CHECK(length(owner_hash)=64),
 owner_tenant TEXT NOT NULL,
 request_digest TEXT NOT NULL CHECK(length(request_digest)=64),
 job_id TEXT NOT NULL UNIQUE,
 issued_ms INTEGER NOT NULL,
 created_ms INTEGER NOT NULL,
 expires_ms INTEGER NOT NULL CHECK(expires_ms=issued_ms+86400000),
 CHECK(created_ms>=issued_ms AND created_ms<expires_ms)
);
CREATE TABLE cron_creation_clock (
 id INTEGER PRIMARY KEY CHECK(id=1),
 high_ms INTEGER NOT NULL CHECK(typeof(high_ms)='integer' AND high_ms>0)
);
CREATE TRIGGER cron_creation_receipt_no_update BEFORE UPDATE ON cron_creation_receipts BEGIN SELECT RAISE(ABORT,'creation receipt immutable'); END;
CREATE TRIGGER cron_creation_receipt_no_delete BEFORE DELETE ON cron_creation_receipts BEGIN SELECT RAISE(ABORT,'creation receipt retained'); END;
CREATE TRIGGER cron_creation_clock_no_delete BEFORE DELETE ON cron_creation_clock BEGIN SELECT RAISE(ABORT,'creation clock retained'); END;
CREATE TRIGGER cron_creation_clock_no_rewind BEFORE UPDATE ON cron_creation_clock WHEN NEW.id!=OLD.id OR NEW.high_ms<OLD.high_ms BEGIN SELECT RAISE(ABORT,'creation clock cannot rewind'); END;
`

func (db *DB) migrateCronCreations() error {
	return db.withTx(context.Background(), func(tx *sql.Tx) error {
		var version int
		if err := tx.QueryRow(`SELECT COALESCE(MAX(version),0) FROM schema_migrations`).Scan(&version); err != nil {
			return err
		}
		if version >= 6 {
			// v6 及以上（含 v7+ 后续迁移）creation schema 已建：仅校验形态。
			return verifyCronCreationSchema(tx)
		}
		if version != 5 {
			return errors.New("sqlite: cron creation requires schema v5")
		}
		// No IF NOT EXISTS: an unversioned/partial candidate is not repaired.
		if _, err := tx.Exec(cronCreationSchema); err != nil {
			return err
		}
		now := time.Now().UTC().UnixMilli()
		if _, err := tx.Exec(`INSERT INTO cron_creation_clock(id,high_ms) VALUES(1,?)`, now); err != nil {
			return err
		}
		if _, err := tx.Exec(`INSERT INTO schema_migrations(version,applied_at) VALUES(6,?)`, now); err != nil {
			return err
		}
		return verifyCronCreationSchema(tx)
	})
}

func verifyCronCreationSchema(q interface{ QueryRow(string, ...any) *sql.Row }) error {
	// Exact SQLite-stored DDL, including immutability/retention triggers.
	for _, ddl := range strings.Split(strings.TrimSpace(cronCreationSchema), "\nCREATE ") {
		if !strings.HasPrefix(ddl, "CREATE ") {
			ddl = "CREATE " + ddl
		}
		parts := strings.Fields(ddl)
		if len(parts) < 3 {
			return errors.New("sqlite: invalid creation schema definition")
		}
		name := parts[2]
		var actual string
		if err := q.QueryRow(`SELECT sql FROM sqlite_master WHERE name=?`, name).Scan(&actual); err != nil {
			return fmt.Errorf("sqlite: missing creation schema %s: %w", name, err)
		}
		if strings.TrimSuffix(strings.TrimSpace(actual), ";") != strings.TrimSuffix(strings.TrimSpace(ddl), ";") {
			return fmt.Errorf("sqlite: unsupported creation schema %s", name)
		}
	}
	var count int
	if err := q.QueryRow(`SELECT count(*) FROM cron_creation_clock WHERE id=1 AND typeof(high_ms)='integer' AND high_ms>0`).Scan(&count); err != nil {
		return err
	}
	if count != 1 {
		return errors.New("sqlite: missing creation clock watermark")
	}
	return nil
}

// CreateAuthorizedCronCreation is the real store boundary for keyed Admin cron
// creation. create must insert the actual job and both audits using the supplied
// transaction; it is never invoked for a replay or rejection. No Submit/command
// idempotency primitive participates in this transaction.
func (db *DB) CreateAuthorizedCronCreation(ctx context.Context, adminHash, key, digest string, clock func() time.Time, create func(*sql.Tx, time.Time) (CronJob, error)) (CronCreationResult, error) {
	if create == nil || !cronCreationDigestPattern.MatchString(digest) {
		return CronCreationResult{}, errors.New("cron creation: invalid transaction input")
	}
	return db.authorizedCronCreation(ctx, adminHash, key, digest, clock, create, false)
}

func (db *DB) LookupAuthorizedCronCreation(ctx context.Context, adminHash, key string, clock func() time.Time) (CronCreationResult, error) {
	return db.authorizedCronCreation(ctx, adminHash, key, "", clock, nil, false)
}

func (db *DB) AuthorizedCronCreationTime(ctx context.Context, adminHash string, clock func() time.Time) (int64, error) {
	result, err := db.authorizedCronCreation(ctx, adminHash, "", "", clock, nil, true)
	return result.ServerTimeMS, err
}

func (db *DB) authorizedCronCreation(ctx context.Context, adminHash, key, digest string, clock func() time.Time, create func(*sql.Tx, time.Time) (CronJob, error), capabilities bool) (CronCreationResult, error) {
	var result CronCreationResult
	if clock == nil || !cronCreationDigestPattern.MatchString(adminHash) {
		return result, ErrAdminMutationUnauthorized
	}
	tx, err := db.sql.BeginTx(ctx, nil)
	if err != nil {
		return result, err
	}
	defer tx.Rollback()
	// First write acquires the cross-process SQLite writer lock before current
	// authorization, time, receipt, ownership, or request comparison is observed.
	res, err := tx.ExecContext(ctx, `UPDATE api_tokens SET last_used_ms=last_used_ms WHERE token_hash=?`, adminHash)
	if err != nil {
		return result, err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return result, err
	}
	if n != 1 {
		return result, ErrAdminMutationUnauthorized
	}
	token, err := db.currentAuthorizationToken(ctx, tx, adminHash)
	if err != nil {
		return result, err
	}
	now := clock().UTC()
	if token.RobotID != ReservedAdminScopeRobotID || token.Status != "active" || token.EffectiveScope() != TokenScopeAdmin || token.Expired(now) {
		return result, ErrAdminMutationUnauthorized
	}
	tenant := token.Tenant
	result.ServerTimeMS = now.UnixMilli()
	var high int64
	if err = tx.QueryRowContext(ctx, `SELECT high_ms FROM cron_creation_clock WHERE id=1`).Scan(&high); err != nil {
		return CronCreationResult{}, err
	}
	if high <= 0 {
		return CronCreationResult{}, errors.New("cron creation: corrupt clock watermark")
	}
	if result.ServerTimeMS < high {
		return CronCreationResult{}, ErrCronCreationTime
	}
	if _, err = tx.ExecContext(ctx, `UPDATE cron_creation_clock SET high_ms=? WHERE id=1`, result.ServerTimeMS); err != nil {
		return CronCreationResult{}, err
	}
	// Decisions commit the time observation even when no creation is permitted.
	// A failed commit yields no receipt/result and remains an unknown outcome.
	finish := func(decision error) (CronCreationResult, error) {
		if err := tx.Commit(); err != nil {
			return CronCreationResult{}, err
		}
		if decision != nil {
			return CronCreationResult{}, decision
		}
		return result, nil
	}
	if capabilities {
		return finish(nil)
	}
	issued, keyErr := ParseCronCreationKey(key)
	if keyErr != nil {
		return finish(keyErr)
	}
	var owner, ownerTenant, storedDigest string
	var storedIssued int64
	err = tx.QueryRowContext(ctx, `SELECT owner_hash,owner_tenant,request_digest,job_id,issued_ms,created_ms,expires_ms FROM cron_creation_receipts WHERE intent_key=?`, key).Scan(&owner, &ownerTenant, &storedDigest, &result.Receipt.JobID, &storedIssued, &result.Receipt.CreatedMS, &result.Receipt.ExpiresMS)
	found := err == nil
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return CronCreationResult{}, err
	}
	if found && (owner != adminHash || ownerTenant != tenant) {
		if create == nil {
			return finish(ErrCronCreationUnresolved)
		}
		return finish(ErrCronCreationOwner)
	}
	if found && (storedIssued != issued || result.Receipt.ExpiresMS != issued+CronCreationWindowMS || result.Receipt.CreatedMS < issued || result.Receipt.CreatedMS >= result.Receipt.ExpiresMS || !cronCreationDigestPattern.MatchString(storedDigest)) {
		return CronCreationResult{}, errors.New("cron creation: corrupt receipt")
	}
	if issued > result.ServerTimeMS {
		return finish(ErrCronCreationTime)
	}
	expired := result.ServerTimeMS >= issued+CronCreationWindowMS
	if create != nil && expired {
		return finish(ErrCronCreationExpired)
	}
	if !found && create == nil {
		return finish(ErrCronCreationUnresolved)
	}
	if found {
		if create != nil && storedDigest != digest {
			return finish(ErrCronCreationConflict)
		}
		result.Receipt.Key = key
		result.Replayed = true
		result.Expired = expired
		job, ok, err := db.GetCronJobTx(ctx, tx, result.Receipt.JobID)
		if err != nil {
			return CronCreationResult{}, err
		}
		if ok {
			result.Job = &job
		}
		return finish(nil)
	}
	// Preserve only the authenticated time observation on a rejected/failed
	// creation. The savepoint includes job, audits AND receipt insertion.
	if _, err = tx.ExecContext(ctx, `SAVEPOINT cron_creation_write`); err != nil {
		return CronCreationResult{}, err
	}
	job, err := create(tx, now)
	if err == nil {
		if job.JobID == "" || job.CreatedAt.UnixMilli() != result.ServerTimeMS {
			err = errors.New("cron creation: inconsistent created job")
		}
	}
	if err == nil {
		_, err = tx.ExecContext(ctx, `INSERT INTO cron_creation_receipts(intent_key,owner_hash,owner_tenant,request_digest,job_id,issued_ms,created_ms,expires_ms) VALUES(?,?,?,?,?,?,?,?)`, key, adminHash, tenant, digest, job.JobID, issued, result.ServerTimeMS, issued+CronCreationWindowMS)
	}
	if err != nil {
		if _, rollbackErr := tx.ExecContext(ctx, `ROLLBACK TO cron_creation_write`); rollbackErr != nil {
			return CronCreationResult{}, rollbackErr
		}
		if _, releaseErr := tx.ExecContext(ctx, `RELEASE cron_creation_write`); releaseErr != nil {
			return CronCreationResult{}, releaseErr
		}
		return finish(err)
	}
	if _, err = tx.ExecContext(ctx, `RELEASE cron_creation_write`); err != nil {
		return CronCreationResult{}, err
	}
	result.Receipt = CronCreationReceipt{Key: key, JobID: job.JobID, CreatedMS: result.ServerTimeMS, ExpiresMS: issued + CronCreationWindowMS}
	result.Job = &job
	return finish(nil)
}
