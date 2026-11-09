package sqlite

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"path/filepath"
	"sync/atomic"
	"testing"
)

type cleanupTestTx struct {
	commitErr, rollbackErr error
	commits, rollbacks     int
}

// Only transaction/pool methods are used by this fake. Real SQL forwarding is
// checked separately by the deferred-constraint/prepared-query regression.
type cleanupPoolConn struct {
	sqliteContextConnection
	first  driver.Tx
	begins atomic.Int32
	closed atomic.Bool
}

func (c *cleanupPoolConn) Begin() (driver.Tx, error) {
	return c.BeginTx(context.Background(), driver.TxOptions{})
}
func (c *cleanupPoolConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	if c.begins.Add(1) == 1 {
		return c.first, nil
	}
	return &cleanupTestTx{}, nil
}
func (c *cleanupPoolConn) Close() error                       { c.closed.Store(true); return nil }
func (c *cleanupPoolConn) ResetSession(context.Context) error { return nil }
func (c *cleanupPoolConn) IsValid() bool                      { return !c.closed.Load() }

type cleanupPoolDriver struct {
	opens     atomic.Int32
	first     driver.Tx
	firstConn *cleanupPoolConn
}

func (d *cleanupPoolDriver) Open(string) (driver.Conn, error) {
	c := &cleanupPoolConn{first: &cleanupTestTx{}}
	if d.opens.Add(1) == 1 {
		c.first = d.first
		d.firstConn = c
	}
	return c, nil
}

func TestCommitCleanupPoolReusesOnlyCleanPhysicalConnections(t *testing.T) {
	for _, scenario := range []string{"clean-rollback", "unclean-commit", "unclean-rollback"} {
		t.Run(scenario, func(t *testing.T) {
			failure := errors.New("synthetic failure")
			initial := &cleanupTestTx{commitErr: failure}
			if scenario != "clean-rollback" {
				initial.rollbackErr = failure
			}
			d := &cleanupPoolDriver{first: initial}
			pool := sql.OpenDB(commitCleanupConnector{base: d, dsn: "synthetic-pool"})
			defer pool.Close()
			pool.SetMaxOpenConns(1)
			tx, err := pool.BeginTx(context.Background(), nil)
			if err != nil {
				t.Fatal(err)
			}
			if scenario == "unclean-rollback" {
				err = tx.Rollback()
			} else {
				err = tx.Commit()
			}
			if !errors.Is(err, failure) {
				t.Fatal("original failure lost", err)
			}
			if scenario != "clean-rollback" && !errors.Is(err, driver.ErrBadConn) {
				t.Fatal("uncertain cleanup not discarded", err)
			}
			next, err := pool.BeginTx(context.Background(), nil)
			if err != nil {
				t.Fatal("next borrower failed", err)
			}
			if err = next.Rollback(); err != nil {
				t.Fatal(err)
			}
			want := int32(1)
			if scenario != "clean-rollback" {
				want = 2
			}
			if d.opens.Load() != want || d.firstConn.closed.Load() != (want == 2) {
				t.Fatal("unexpected physical connection reuse", d.opens.Load(), d.firstConn.closed.Load())
			}
			if initial.rollbacks != 1 {
				t.Fatal("cleanup rollback not exactly once", initial.rollbacks)
			}
		})
	}
}

func (t *cleanupTestTx) Commit() error   { t.commits++; return t.commitErr }
func (t *cleanupTestTx) Rollback() error { t.rollbacks++; return t.rollbackErr }

func TestCommitCleanupDriverNeverRetriesOrHidesFailure(t *testing.T) {
	commitErr := errors.New("synthetic commit outcome unavailable")
	rollbackErr := errors.New("synthetic rollback failure")
	for _, scenario := range []string{"success", "commit-rollback-clean", "commit-rollback-failed", "explicit-rollback-failed"} {
		t.Run(scenario, func(t *testing.T) {
			base := &cleanupTestTx{}
			owner := &commitCleanupConnection{}
			tx := &commitCleanupTx{Tx: base, owner: owner}
			var err error
			switch scenario {
			case "success":
				err = tx.Commit()
				if err != nil || base.commits != 1 || base.rollbacks != 0 || owner.bad.Load() {
					t.Fatal("successful commit altered", err)
				}
				return
			case "commit-rollback-clean":
				base.commitErr = commitErr
				err = tx.Commit()
				if !errors.Is(err, commitErr) || errors.Is(err, driver.ErrBadConn) || base.commits != 1 || base.rollbacks != 1 || owner.bad.Load() {
					t.Fatal("clean rollback hid original failure", err)
				}
				return
			case "commit-rollback-failed":
				base.commitErr = commitErr
				base.rollbackErr = rollbackErr
				err = tx.Commit()
				if !errors.Is(err, commitErr) || base.commits != 1 {
					t.Fatal("commit error lost or retried", err)
				}
			case "explicit-rollback-failed":
				base.rollbackErr = rollbackErr
				err = tx.Rollback()
				if base.commits != 0 {
					t.Fatal("rollback invoked commit")
				}
			}
			if !errors.Is(err, rollbackErr) || !errors.Is(err, driver.ErrBadConn) || base.rollbacks != 1 || !owner.bad.Load() || owner.IsValid() || !errors.Is(owner.ResetSession(context.Background()), driver.ErrBadConn) {
				t.Fatal("unclean connection returned to pool", err)
			}
		})
	}
}

func TestCommitCleanupSQLiteDeferredConstraintLeavesReusablePool(t *testing.T) {
	db, err := Open(filepath.Join(t.TempDir(), "commit-cleanup.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx := context.Background()
	for _, statement := range []string{`CREATE TABLE synthetic_parent(id INTEGER PRIMARY KEY)`, `CREATE TABLE synthetic_child(parent_id INTEGER REFERENCES synthetic_parent(id) DEFERRABLE INITIALLY DEFERRED)`} {
		if _, err := db.Exec(ctx, statement); err != nil {
			t.Fatal(err)
		}
	}
	tx, err := db.Tx(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO synthetic_child VALUES(42)`); err != nil {
		t.Fatal("constraint fired before commit", err)
	}
	if err := tx.Commit(); err == nil {
		t.Fatal("expected deferred COMMIT failure")
	}
	rows, err := db.QueryDump(ctx, `SELECT COUNT(*) FROM synthetic_child`)
	if err != nil || len(rows) != 1 || rows[0][0] != "0" {
		t.Fatal("failed transaction visible to next pool borrower", rows, err)
	}
	if err := db.withTx(ctx, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, `INSERT INTO synthetic_parent VALUES(42)`); err != nil {
			return err
		}
		_, err := tx.ExecContext(ctx, `INSERT INTO synthetic_child VALUES(42)`)
		return err
	}); err != nil {
		t.Fatal("pool did not recover", err)
	}
	statement, err := db.sql.PrepareContext(ctx, `SELECT COUNT(*) FROM synthetic_child WHERE parent_id=@id`)
	if err != nil {
		t.Fatal(err)
	}
	defer statement.Close()
	var count int
	if err := statement.QueryRowContext(ctx, sql.Named("id", 42)).Scan(&count); err != nil || count != 1 {
		t.Fatal("prepared/named query behavior changed", count, err)
	}
	canceled, cancel := context.WithCancel(ctx)
	cancel()
	if _, err := db.Exec(canceled, `INSERT INTO synthetic_parent VALUES(43)`); !errors.Is(err, context.Canceled) {
		t.Fatal("cancellation lost", err)
	}
}
