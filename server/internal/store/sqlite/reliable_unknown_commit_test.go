package sqlite

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"
)

// Test-only driver shim: SQLite really commits, then its caller receives a lost
// commit response. This is stronger than a deferred-FK rollback, but still not
// a physical process kill, power failure, or storage-controller durability test.
type reliableUnknownDriver struct {
	driver.Driver
	fail *atomic.Bool
}

func (d reliableUnknownDriver) Open(name string) (driver.Conn, error) {
	raw, e := d.Driver.Open(name)
	if e != nil {
		return nil, e
	}
	return &reliableUnknownConn{raw.(sqliteContextConnection), d.fail}, nil
}

type reliableUnknownConn struct {
	sqliteContextConnection
	fail *atomic.Bool
}

func (c *reliableUnknownConn) BeginTx(ctx context.Context, opts driver.TxOptions) (driver.Tx, error) {
	tx, e := c.sqliteContextConnection.BeginTx(ctx, opts)
	if e != nil {
		return nil, e
	}
	return &reliableUnknownTx{tx, c.fail}, nil
}
func (c *reliableUnknownConn) Begin() (driver.Tx, error) {
	return c.BeginTx(context.Background(), driver.TxOptions{})
}

type reliableUnknownTx struct {
	driver.Tx
	fail *atomic.Bool
}

func (t *reliableUnknownTx) Commit() error {
	e := t.Tx.Commit()
	if e == nil && t.fail.Swap(false) {
		return errors.New("synthetic committed but response lost")
	}
	return e
}

func TestReliableUnknownSuccessfulCommitReopen(t *testing.T) {
	for _, stage := range []string{"admission", "processing"} {
		t.Run(stage, func(t *testing.T) {
			ctx := context.Background()
			path := filepath.Join(t.TempDir(), "synthetic.db")
			db, err := Open(path)
			if err != nil {
				t.Fatal(err)
			}
			in, err := db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
			if err != nil {
				t.Fatal(err)
			}
			r := syntheticRecord("unknown-success")
			if stage == "processing" {
				if _, err = in.Admit(ctx, r, time.Now(), noValidation); err != nil {
					t.Fatal(err)
				}
			}
			base := db.sql.Driver()
			if err = db.Close(); err != nil {
				t.Fatal(err)
			}
			fail := &atomic.Bool{}
			db.sql = sql.OpenDB(commitCleanupConnector{base: reliableUnknownDriver{base, fail}, dsn: path + "?_pragma=journal_mode(WAL)&_pragma=synchronous(FULL)&_pragma=foreign_keys(1)&_pragma=busy_timeout(5000)"})
			db.sql.SetMaxOpenConns(1)
			in, err = db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
			if err != nil {
				t.Fatal(err)
			}
			fail.Store(true)
			if stage == "admission" {
				ack, e := in.Admit(ctx, r, time.Now(), noValidation)
				if e == nil || ack != "" {
					t.Fatal("unknown response generated ACK", ack, e)
				}
			} else {
				_, err = in.ProcessOne(ctx, time.Now(), func(tx *sql.Tx, r ReliableRecord) error {
					return db.InsertAudit(ctx, tx, "synthetic-unknown", r.EventID, "committed effect", time.Now())
				})
				if err == nil {
					t.Fatal("commit error absent")
				}
			}
			if _, err = in.ProcessOne(ctx, time.Now(), noApply); err == nil {
				t.Fatal("poisoned owner continued")
			}
			if err = db.Close(); err != nil {
				t.Fatal(err)
			}
			db, err = Open(path)
			if err != nil {
				t.Fatal(err)
			}
			defer db.Close()
			in, err = db.OpenSyntheticReliableInbox(ctx, DefaultReliableLimits())
			if err != nil {
				t.Fatal(err)
			}
			if ack, e := in.Admit(ctx, r, time.Now(), noValidation); e != nil || ack != r.Receipt {
				t.Fatal("committed identity not recovered", ack, e)
			}
			if stage == "processing" {
				if ok, e := in.ProcessOne(ctx, time.Now(), noApply); ok || e != nil {
					t.Fatal("committed effect repeated", ok, e)
				}
				rows, e := db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE kind='synthetic-unknown'`)
				if e != nil || rows[0][0] != "1" {
					t.Fatal(rows, e)
				}
			}
		})
	}
}
