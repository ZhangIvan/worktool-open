package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"
	"time"
)

const query239ConfigDDL = `CREATE TABLE d2_query239_config_v1(id INTEGER PRIMARY KEY CHECK(id=1),cohort_start INTEGER NOT NULL)`
const query239RouteDDL = `CREATE TABLE d2_query239_route_v1(command_id TEXT PRIMARY KEY,callback_id INTEGER NOT NULL,callback_version INTEGER NOT NULL,recipient TEXT NOT NULL,FOREIGN KEY(command_id) REFERENCES query_retention_enrollment_v1(command_id) ON DELETE CASCADE)`

var ErrQuery239Disabled = errors.New("239 attached query retention is not enabled")

func prepareQuery239Schema(ctx context.Context, tx *sql.Tx, enabled bool, _ time.Time) error {
	if e := validateQueryRetentionSchema(ctx, tx); e != nil {
		return e
	}
	var n int
	if e := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name GLOB 'd2_query239_*' OR (tbl_name GLOB 'd2_query239_*' AND sql IS NOT NULL)`).Scan(&n); e != nil {
		return e
	}
	if n != 0 {
		if n != 2 {
			return errors.New("partial query239 namespace")
		}
		for _, want := range []string{query239ConfigDDL, query239RouteDDL} {
			name := strings.Split(strings.Fields(want)[2], "(")[0]
			var got string
			if e := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE name=? AND type='table'`, name).Scan(&got); e != nil {
				return e
			}
			if got != want {
				return errors.New("unsupported query239 schema")
			}
		}
		var ddl string
		if e := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE name='query_retention_v1'`).Scan(&ddl); e != nil {
			return e
		}
		if !strings.HasPrefix(queryTypeCheck(ddl), "(239,") {
			return errors.New("query239 schema marker mismatch")
		}
		var start int64
		if e := tx.QueryRowContext(ctx, `SELECT cohort_start FROM d2_query239_config_v1 WHERE id=1`).Scan(&start); e != nil {
			return e
		}
		if start <= 0 {
			return errors.New("invalid query239 cohort")
		}
		if !enabled {
			if _, e := tx.ExecContext(ctx, `UPDATE query_retention_v1 SET delivery_state='suppressed' WHERE type=239 AND delivery_state IN ('waiting','pending','retry')`); e != nil {
				return e
			}
			if _, e := tx.ExecContext(ctx, `DELETE FROM d2_query239_route_v1`); e != nil {
				return e
			}
		}

		return nil
	}
	var ddl string
	e := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE name='query_retention_v1'`).Scan(&ddl)
	if e != nil && !errors.Is(e, sql.ErrNoRows) {
		return e
	}
	if queryTypeCheck(ddl) != "" && strings.HasPrefix(queryTypeCheck(ddl), "(239,") {
		return errors.New("query239 metadata missing")
	}
	if !enabled {
		return nil
	}
	// Explicit startup-only opt-in, before workers. Every old value is copied unchanged.
	if _, e = tx.ExecContext(ctx, querySchema); e != nil {
		return e
	}
	for _, guard := range queryEnrollmentGuards {
		if _, e = tx.ExecContext(ctx, guard); e != nil {
			return e
		}
	}
	if e = validateQueryRetentionSchema(ctx, tx); e != nil {
		return e
	}
	// Refuse externally attached foreign keys before a table rebuild can cascade.
	tables, e := tx.QueryContext(ctx, `SELECT name FROM sqlite_schema WHERE type='table'`)
	if e != nil {
		return e
	}
	var names []string
	for tables.Next() {
		var n string
		if e = tables.Scan(&n); e != nil {
			tables.Close()
			return e
		}
		names = append(names, n)
	}
	if e = tables.Err(); e != nil {
		tables.Close()
		return e
	}
	tables.Close()
	for _, name := range names {
		rows, e := tx.QueryContext(ctx, `SELECT * FROM pragma_foreign_key_list(?)`, name)
		if e != nil {
			return e
		}
		for rows.Next() {
			var id, seq int
			var parent, from, to, onupdate, ondelete, match string
			if e = rows.Scan(&id, &seq, &parent, &from, &to, &onupdate, &ondelete, &match); e != nil {
				rows.Close()
				return e
			}
			if parent == "query_retention_v1" {
				rows.Close()
				return errors.New("external retention FK prevents239 migration")
			}
		}
		if e = rows.Err(); e != nil {
			rows.Close()
			return e
		}
		rows.Close()
	}
	if _, e = tx.ExecContext(ctx, `CREATE TEMP TABLE query239_copy AS SELECT * FROM query_retention_v1`); e != nil {
		return e
	}
	if _, e = tx.ExecContext(ctx, `DROP TABLE query_retention_v1`); e != nil {
		return e
	}
	check := queryTypeCheck(ddl)
	if check == "" {
		check = "(503,505,506,507)"
	}
	check = strings.Replace(check, "(", "(239,", 1)
	if _, e = tx.ExecContext(ctx, strings.Replace(querySchema, "(503,505,506,507)", check, 1)); e != nil {
		return e
	}
	if _, e = tx.ExecContext(ctx, `INSERT INTO query_retention_v1 SELECT * FROM query239_copy`); e != nil {
		return e
	}
	if _, e = tx.ExecContext(ctx, `DROP TABLE query239_copy`); e != nil {
		return e
	}
	for _, schema := range []string{query239ConfigDDL, query239RouteDDL} {
		if _, e = tx.ExecContext(ctx, schema); e != nil {
			return e
		}
	}
	_, e = tx.ExecContext(ctx, `INSERT INTO d2_query239_config_v1(id,cohort_start) VALUES(1,?)`, time.Now().UTC().UnixMilli())
	return e
}
func (q *QueryRetention) freezeQuery239RouteTx(ctx context.Context, tx *sql.Tx, c Command, owner PairingOwner) error {
	if !q.options.Enable239 {
		return ErrQuery239Disabled
	}
	var start int64
	if e := tx.QueryRowContext(ctx, `SELECT cohort_start FROM d2_query239_config_v1 WHERE id=1`).Scan(&start); e != nil {
		return e
	}
	if c.CreatedAt.UnixMilli() < start || owner.RobotID == "" {
		return errors.New("239 requires new command and bound owner")
	}
	var id, version int64
	var url string
	if e := tx.QueryRowContext(ctx, `SELECT id,updated_ms,callback_url FROM openapi_callbacks WHERE robot_id=? AND type=0`, owner.RobotID).Scan(&id, &version, &url); e != nil {
		return e
	}
	if id <= 0 || url == "" || len(url) > 2048 {
		return errors.New("239 registered QR receiver required")
	}
	_, e := tx.ExecContext(ctx, `INSERT INTO d2_query239_route_v1(command_id,callback_id,callback_version,recipient) VALUES(?,?,?,?)`, c.CommandID, id, version, url)
	return e
}
func (q *QueryRetention) Query239RecipientTx(ctx context.Context, tx *sql.Tx, id string) (string, bool, error) {
	var typ int
	if e := tx.QueryRowContext(ctx, `SELECT type FROM query_retention_enrollment_v1 WHERE command_id=?`, id).Scan(&typ); e != nil {
		return "", false, e
	}
	if typ != 239 {
		return "", false, nil
	}
	if !q.options.Enable239 {
		return "", true, nil
	}
	if e := q.checkCurrentOwnerTx(ctx, tx, id); e != nil {
		return "", true, e
	}
	var url string
	e := tx.QueryRowContext(ctx, `SELECT r.recipient FROM d2_query239_route_v1 r JOIN query_retention_enrollment_v1 e ON e.command_id=r.command_id JOIN openapi_callbacks c ON c.robot_id=e.owner_robot AND c.type=0 AND c.id=r.callback_id AND c.updated_ms=r.callback_version AND c.callback_url=r.recipient WHERE r.command_id=?`, id).Scan(&url)
	if errors.Is(e, sql.ErrNoRows) {
		return "", true, nil
	}
	return url, true, e
}
func Query239WireBody(id string, body json.RawMessage) (json.RawMessage, error) {
	var v struct {
		Type  int    `json:"type"`
		Extra string `json:"extraText"`
		Group string `json:"groupName"`
		QR    string `json:"qrcode"`
	}
	if json.Unmarshal(body, &v) != nil || v.Type != 504 || v.Extra != "239" || v.Group == "" || v.QR == "" {
		return nil, errors.New("invalid retained239 body")
	}
	return json.Marshal(map[string]any{"type": 0, "messageId": id, "groupName": v.Group, "qrCode": v.QR})
}

func (db *DB) Query239Enabled() bool {
	return db.queryRetention != nil && db.queryRetention.options.Enable239
}
