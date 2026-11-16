package sqlite

import (
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"strings"
	"time"
)

const Runtime503LabDevice = "lab-5e2abbae427894be"
const d2RuntimeSchema = `CREATE TABLE d2_runtime_v1(id INTEGER PRIMARY KEY CHECK(id=1),cohort_start INTEGER NOT NULL,digest_key BLOB NOT NULL CHECK(length(digest_key)=32))`
const d2RuntimeLegacyCaptureSchema = `CREATE TABLE d2_runtime_v1(id INTEGER PRIMARY KEY CHECK(id=1 AND cohort_start>0),cohort_start INTEGER NOT NULL,digest_key BLOB NOT NULL CHECK(length(digest_key)=32))`
const d2RuntimeCaptureSchema = `CREATE TABLE d2_runtime_v1(id INTEGER PRIMARY KEY CHECK(id=1 AND cohort_start>0),cohort_start INTEGER NOT NULL,digest_key BLOB NOT NULL CHECK(length(digest_key)=32),capture_budget_version INTEGER NOT NULL DEFAULT 1 CHECK(capture_budget_version=1))`
const d2GrantSchema = `CREATE TABLE d2_runtime_503_grants_v1(command_id TEXT PRIMARY KEY,recipient TEXT NOT NULL,FOREIGN KEY(command_id) REFERENCES query_retention_enrollment_v1(command_id) ON DELETE CASCADE)`

// Runtime metadata belongs to the protected database and its consistent backup.
// Neither the secret nor a digest of private query bodies is logged or exported.
// Existing candidate data without its original metadata cannot be adopted.
func (db *DB) OpenRuntimeQueryRetention(ctx context.Context, enabled bool, globalDevice, globalURL string, enable239 ...bool) (*QueryRetention, error) {
	if len(enable239) > 3 {
		return nil, errors.New("unknown query feature arguments")
	}
	var count int
	if err := db.sql.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='d2_runtime_v1'`).Scan(&count); err != nil {
		return nil, err
	}
	if !enabled {
		if count != 0 {
			return nil, errors.New("database requires -enable-query-retention; disable delivery through policy, not by removing the runtime")
		}
		return nil, nil
	}
	if globalDevice != "" && (globalDevice != Runtime503LabDevice || globalURL == "") {
		return nil, errors.New("invalid explicit 503 global callback scope")
	}
	var key []byte
	var cohort int64
	err := db.withTx(ctx, func(tx *sql.Tx) error {
		if count == 0 {
			var n int
			if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name GLOB 'query_retention_*' OR name GLOB 'd2_runtime_*' OR name GLOB 'd2_message_capture_*'`).Scan(&n); err != nil {
				return err
			}
			if n != 0 {
				return errors.New("D2 state without original runtime key/cohort; no adoption or reset")
			}
			if _, err := tx.ExecContext(ctx, d2RuntimeSchema); err != nil {
				return err
			}
			key = make([]byte, 32)
			if _, err := rand.Read(key); err != nil {
				return err
			}
			cohort = time.Now().UTC().UnixMilli()
			if _, err := tx.ExecContext(ctx, `INSERT INTO d2_runtime_v1(id,cohort_start,digest_key) VALUES(1,?,?)`, cohort, key); err != nil {
				return err
			}
		}
		var ddl string
		if err := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE type='table' AND name='d2_runtime_v1'`).Scan(&ddl); err != nil {
			return err
		}
		if _, err := captureSchemaVersionTx(ctx, tx, ddl); err != nil {
			return err
		}
		if err := tx.QueryRowContext(ctx, `SELECT cohort_start,digest_key FROM d2_runtime_v1 WHERE id=1`).Scan(&cohort, &key); err != nil {
			return err
		}
		if cohort <= 0 || len(key) != 32 {
			return errors.New("invalid D2 runtime metadata; no key regeneration")
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	q, err := db.openQueryRetention(ctx, QueryRetentionOptions{GlobalCallbackURL: globalURL, Enable239: len(enable239) >= 1 && enable239[0], Enable514: len(enable239) >= 2 && enable239[1], Enable508: len(enable239) >= 3 && enable239[2], CohortStart: time.UnixMilli(cohort), durable503Receipts: true, global503Device: globalDevice, global503URL: globalURL, Digest: func(body []byte) (string, error) {
		mac := hmac.New(sha256.New, key)
		_, _ = mac.Write(body)
		return hex.EncodeToString(mac.Sum(nil)), nil
	}})
	if err != nil {
		return nil, err
	}
	err = db.withTx(ctx, func(tx *sql.Tx) error {
		if err := initQuery503ReceiptsTx(ctx, tx); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, strings.Replace(d2GrantSchema, "CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ", 1)); err != nil {
			return err
		}
		var ddl string
		if err := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE type='table' AND name='d2_runtime_503_grants_v1'`).Scan(&ddl); err != nil {
			return err
		}
		if ddl != d2GrantSchema {
			return errors.New("unsupported D2 callback grant schema")
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return q, nil
}

// Called only inside the current-owner/config/permit transaction. The explicit
// grant was frozen by the original INSERT command transaction, never backfilled.
func (q *QueryRetention) Runtime503RecipientTx(ctx context.Context, tx *sql.Tx, id string) (string, error) {
	if q.options.global503Device == "" || q.options.global503URL == "" {
		return "", nil
	}
	var device, recipient string
	var typ int
	err := tx.QueryRowContext(ctx, `SELECT e.target,e.type,g.recipient FROM query_retention_enrollment_v1 e JOIN d2_runtime_503_grants_v1 g ON g.command_id=e.command_id WHERE e.command_id=?`, id).Scan(&device, &typ, &recipient)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	if typ != 503 || device != Runtime503LabDevice || device != q.options.global503Device || recipient != q.options.global503URL {
		return "", nil
	}
	return recipient, nil
}
