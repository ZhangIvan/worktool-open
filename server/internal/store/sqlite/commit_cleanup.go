package sqlite

import (
	"context"
	"database/sql/driver"
	"errors"
	"fmt"
	"sync/atomic"
)

// database/sql retires its Tx after Commit returns an error. SQLite can leave
// the underlying transaction open (e.g. a deferred FK failure), so cleanup must
// happen at the driver boundary, before the connection re-enters the pool.
type commitCleanupConnector struct {
	base driver.Driver
	dsn  string
}

func (c commitCleanupConnector) Driver() driver.Driver { return c.base }

// Preserve the pinned modernc driver's context/cancellation and pool interfaces.
// Unsupported driver changes fail closed instead of silently dropping them.
type sqliteContextConnection interface {
	driver.Conn
	driver.ConnBeginTx
	driver.ConnPrepareContext
	driver.ExecerContext
	driver.QueryerContext
	driver.Pinger
	driver.SessionResetter
	driver.Validator
}

func (c commitCleanupConnector) Connect(ctx context.Context) (driver.Conn, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	raw, err := c.base.Open(c.dsn)
	if err != nil {
		return nil, err
	}
	if err := ctx.Err(); err != nil {
		_ = raw.Close()
		return nil, err
	}
	conn, ok := raw.(sqliteContextConnection)
	if !ok {
		_ = raw.Close()
		return nil, fmt.Errorf("sqlite: unsupported context/pool driver interfaces")
	}
	return &commitCleanupConnection{sqliteContextConnection: conn}, nil
}

type commitCleanupConnection struct {
	sqliteContextConnection
	bad atomic.Bool
}

func (c *commitCleanupConnection) Begin() (driver.Tx, error) {
	tx, err := c.sqliteContextConnection.Begin()
	if err != nil {
		return nil, err
	}
	return &commitCleanupTx{Tx: tx, owner: c}, nil
}

func (c *commitCleanupConnection) BeginTx(ctx context.Context, opts driver.TxOptions) (driver.Tx, error) {
	tx, err := c.sqliteContextConnection.BeginTx(ctx, opts)
	if err != nil {
		return nil, err
	}
	return &commitCleanupTx{Tx: tx, owner: c}, nil
}

func (c *commitCleanupConnection) IsValid() bool {
	return !c.bad.Load() && c.sqliteContextConnection.IsValid()
}
func (c *commitCleanupConnection) ResetSession(ctx context.Context) error {
	if c.bad.Load() {
		return driver.ErrBadConn
	}
	return c.sqliteContextConnection.ResetSession(ctx)
}

type commitCleanupTx struct {
	driver.Tx
	owner *commitCleanupConnection
}

func (t *commitCleanupTx) Commit() error {
	err := t.Tx.Commit()
	if err == nil {
		return nil
	}
	// Never retry a failed/uncertain commit here. Roll back on this exact physical
	// connection while database/sql still holds it; discard if cleanup is uncertain.
	if cleanup := t.Tx.Rollback(); cleanup != nil {
		t.owner.bad.Store(true)
		return errors.Join(err, cleanup, driver.ErrBadConn)
	}
	return err
}

func (t *commitCleanupTx) Rollback() error {
	if err := t.Tx.Rollback(); err != nil {
		t.owner.bad.Store(true)
		return errors.Join(err, driver.ErrBadConn)
	}
	return nil
}
