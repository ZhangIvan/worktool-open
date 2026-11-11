package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"net/url"
	"strings"
)

// Namespace membership is an old-binary downgrade fence. No legacy route rows
// are inferred. Enrollment deletion cascades the bounded, body-free decision.
const queryFrozenRouteDDL = `CREATE TABLE query_retention_route_v1(command_id TEXT PRIMARY KEY,mode TEXT NOT NULL CHECK(mode IN ('none','type11','global505','runtime503')),callback_id INTEGER NOT NULL,callback_version INTEGER NOT NULL,recipient TEXT NOT NULL CHECK(length(CAST(recipient AS BLOB))<=2048),CHECK((mode='none' AND callback_id=0 AND callback_version=0 AND recipient='') OR (mode='type11' AND callback_id>0 AND callback_version>0 AND recipient<>'') OR (mode IN('global505','runtime503') AND callback_id=0 AND callback_version=0 AND recipient<>'')),FOREIGN KEY(command_id) REFERENCES query_retention_enrollment_v1(command_id) ON DELETE CASCADE)`

func validFrozenQueryURL(s string) bool {
	u, e := url.Parse(s)
	return e == nil && len(s) <= 2048 && strings.TrimSpace(s) == s && (u.Scheme == "http" || u.Scheme == "https") && u.Host != ""
}
func (q *QueryRetention) freezeOrdinaryQueryRouteTx(ctx context.Context, tx *sql.Tx, c Command, owner PairingOwner) error {
	mode, recipient := "none", ""
	var id, version int64
	if owner.RobotID != "" {
		var exists int
		if e := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='openapi_callbacks' AND type='table'`).Scan(&exists); e != nil {
			return e
		}
		if exists == 0 && q.options.durable503Receipts {
			return errors.New("query callback registry missing")
		}
		if exists != 0 {
			e := tx.QueryRowContext(ctx, `SELECT id,updated_ms,callback_url FROM openapi_callbacks WHERE robot_id=? AND type=11`, owner.RobotID).Scan(&id, &version, &recipient)
			if e != nil && !errors.Is(e, sql.ErrNoRows) {
				return e
			}
			if e == nil && recipient != "" {
				if id <= 0 || version <= 0 || !validFrozenQueryURL(recipient) {
					return errors.New("invalid query callback registration")
				}
				mode = "type11"
			}
		}
		if mode == "none" && c.CommandType == 505 && q.options.GlobalCallbackURL != "" {
			mode = "global505"
			recipient = q.options.GlobalCallbackURL
		}
	}
	if mode == "none" && c.CommandType == 503 {
		var e error
		recipient, e = q.Runtime503RecipientTx(ctx, tx, c.CommandID)
		if e != nil {
			return e
		}
		if recipient != "" {
			mode = "runtime503"
		}
	}
	if mode != "none" && !validFrozenQueryURL(recipient) {
		return errors.New("invalid frozen query receiver")
	}
	if mode != "type11" {
		id = 0
		version = 0
	}
	if mode == "none" {
		recipient = ""
	}
	_, e := tx.ExecContext(ctx, `INSERT INTO query_retention_route_v1(command_id,mode,callback_id,callback_version,recipient)VALUES(?,?,?,?,?)`, c.CommandID, mode, id, version, recipient)
	return e
}

// Only called after ordinary retention has checked current owner, policy, TTL
// and actual terminal state. It never redirects a frozen route to a new one.
func (q *QueryRetention) frozenOrdinaryQueryRecipientTx(ctx context.Context, tx *sql.Tx, id string, typ int, owner PairingOwner) (string, error) {
	var mode, recipient string
	var callback, version int64
	e := tx.QueryRowContext(ctx, `SELECT mode,callback_id,callback_version,recipient FROM query_retention_route_v1 WHERE command_id=?`, id).Scan(&mode, &callback, &version, &recipient)
	if errors.Is(e, sql.ErrNoRows) {
		// Preserve only the pre-existing explicit unbound503 authorization. Old bound
		// requests have no frozen typed recipient and are never dynamically adopted.
		if typ == 503 && owner.RobotID == "" {
			return q.Runtime503RecipientTx(ctx, tx, id)
		}
		return "", nil
	}
	if e != nil {
		return "", e
	}
	switch mode {
	case "none":
		return "", nil
	case "runtime503":
		if typ != 503 {
			return "", errors.New("query route type mismatch")
		}
		live, e := q.Runtime503RecipientTx(ctx, tx, id)
		if e != nil {
			return "", e
		}
		if live != recipient {
			return "", nil
		}
	case "global505":
		if typ != 505 || owner.RobotID == "" {
			return "", errors.New("query route type mismatch")
		}
		if recipient != q.options.GlobalCallbackURL {
			return "", nil
		}
	case "type11":
		if owner.RobotID == "" {
			return "", nil
		}
		var live string
		var liveID, liveVersion int64
		e := tx.QueryRowContext(ctx, `SELECT id,updated_ms,callback_url FROM openapi_callbacks WHERE robot_id=? AND type=11`, owner.RobotID).Scan(&liveID, &liveVersion, &live)
		if errors.Is(e, sql.ErrNoRows) {
			return "", nil
		}
		if e != nil {
			return "", e
		}
		if live != recipient || liveID != callback || liveVersion != version {
			return "", nil
		}
	default:
		return "", errors.New("unknown frozen query route")
	}
	if !validFrozenQueryURL(recipient) {
		return "", errors.New("invalid frozen query receiver")
	}
	return recipient, nil
}

func queryFrozenRouteDDLWithIfNotExists() string {
	return strings.Replace(queryFrozenRouteDDL, "CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ", 1)
}
