package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"time"
)

var supportedQueryTypeChecks = []string{"(503,505,506,507)", "(239,503,505,506,507)", "(503,505,506,507,508,514)", "(239,503,505,506,507,508,514)"}

func queryTypeCheck(ddl string) string {
	for _, v := range supportedQueryTypeChecks {
		if strings.Contains(ddl, "CHECK(type IN "+v+")") {
			return v
		}
	}
	return ""
}

const extendedResultsConfigDDL = `CREATE TABLE d2_extended_results_config_v1(type INTEGER PRIMARY KEY CHECK(type IN (508,514)),cohort_start INTEGER NOT NULL)`
const extendedResultsRouteDDL = `CREATE TABLE d2_extended_results_route_v1(command_id TEXT PRIMARY KEY,callback_type INTEGER NOT NULL,callback_id INTEGER NOT NULL,callback_version INTEGER NOT NULL,recipient TEXT NOT NULL,FOREIGN KEY(command_id) REFERENCES query_retention_enrollment_v1(command_id) ON DELETE CASCADE)`

const multiItemsDDL = `CREATE TABLE d2_extended_results_items_v1(command_id TEXT NOT NULL,item_index INTEGER NOT NULL CHECK(item_index>=0 AND item_index<10000),body TEXT NOT NULL,digest TEXT NOT NULL,outcome TEXT NOT NULL,first_admit INTEGER NOT NULL,body_expires INTEGER NOT NULL,data_state TEXT NOT NULL,delivery_state TEXT NOT NULL,permit INTEGER NOT NULL DEFAULT 0,permit_version INTEGER NOT NULL DEFAULT 0,http_status INTEGER NOT NULL DEFAULT 0,next_attempt INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(command_id,item_index),FOREIGN KEY(command_id) REFERENCES query_retention_enrollment_v1(command_id) ON DELETE CASCADE)`
const multiManifestDDL = `CREATE TABLE d2_extended_results_manifest_v1(command_id TEXT PRIMARY KEY,expected_items INTEGER NOT NULL CHECK(expected_items>=0 AND expected_items<=10000),FOREIGN KEY(command_id) REFERENCES query_retention_enrollment_v1(command_id) ON DELETE CASCADE)`

func prepareExtendedResultsSchema(ctx context.Context, tx *sql.Tx, on514, on508 bool) error {
	var n int
	if e := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name GLOB 'd2_extended_results_*' OR (tbl_name GLOB 'd2_extended_results_*' AND sql IS NOT NULL)`).Scan(&n); e != nil {
		return e
	}
	var ddl string
	e := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE name='query_retention_v1'`).Scan(&ddl)
	if e != nil && !errors.Is(e, sql.ErrNoRows) {
		return e
	}
	if n == 0 {
		if strings.Contains(queryTypeCheck(ddl), "508,514") {
			return errors.New("extended results metadata missing")
		}
		if !on514 && !on508 {
			return nil
		}
		if _, e = tx.ExecContext(ctx, querySchema); e != nil {
			return e
		}
		for _, g := range queryEnrollmentGuards {
			if _, e = tx.ExecContext(ctx, g); e != nil {
				return e
			}
		}
		if e = validateQueryRetentionSchema(ctx, tx); e != nil {
			return e
		}
		if e = tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE name='query_retention_v1'`).Scan(&ddl); e != nil {
			return e
		}
		check := queryTypeCheck(ddl)
		if check == "" {
			return errors.New("unknown retention type constraint")
		}
		check = strings.TrimSuffix(check, ")") + ",508,514)"
		if e = rebuildExtendedRetentionTx(ctx, tx, check); e != nil {
			return e
		}
		for _, schema := range []string{extendedResultsConfigDDL, extendedResultsRouteDDL, multiItemsDDL, multiManifestDDL} {
			if _, e = tx.ExecContext(ctx, schema); e != nil {
				return e
			}
		}
	} else {
		if n != 4 {
			return errors.New("partial extended results namespace")
		}
		for _, want := range []string{extendedResultsConfigDDL, extendedResultsRouteDDL, multiItemsDDL, multiManifestDDL} {
			name := strings.Split(strings.Fields(want)[2], "(")[0]
			var got string
			if e = tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE name=?`, name).Scan(&got); e != nil {
				return e
			}
			if got != want {
				return errors.New("unknown extended results schema")
			}
		}
		if !strings.Contains(queryTypeCheck(ddl), "508,514") {
			return errors.New("extended retention schema marker mismatch")
		}
	}
	for typ, on := range map[int]bool{514: on514, 508: on508} {
		if on {
			if _, e = tx.ExecContext(ctx, `INSERT INTO d2_extended_results_config_v1(type,cohort_start)VALUES(?,?) ON CONFLICT(type) DO NOTHING`, typ, time.Now().UTC().UnixMilli()); e != nil {
				return e
			}
		} else {
			if _, e = tx.ExecContext(ctx, `UPDATE query_retention_v1 SET delivery_state='suppressed' WHERE type=? AND delivery_state IN ('waiting','pending','retry')`, typ); e != nil {
				return e
			}
			if _, e = tx.ExecContext(ctx, `DELETE FROM d2_extended_results_route_v1 WHERE command_id IN(SELECT command_id FROM query_retention_enrollment_v1 WHERE type=?)`, typ); e != nil {
				return e
			}
		}
	}
	return nil
}
func rebuildExtendedRetentionTx(ctx context.Context, tx *sql.Tx, check string) error {
	rows, e := tx.QueryContext(ctx, `SELECT name FROM sqlite_schema WHERE type='table'`)
	if e != nil {
		return e
	}
	var names []string
	for rows.Next() {
		var n string
		if e = rows.Scan(&n); e != nil {
			rows.Close()
			return e
		}
		names = append(names, n)
	}
	if e = rows.Err(); e != nil {
		rows.Close()
		return e
	}
	rows.Close()
	for _, name := range names {
		r, e := tx.QueryContext(ctx, `SELECT * FROM pragma_foreign_key_list(?)`, name)
		if e != nil {
			return e
		}
		for r.Next() {
			var id, seq int
			var parent, from, onupdate, ondelete, match string
			var to sql.NullString
			if e = r.Scan(&id, &seq, &parent, &from, &to, &onupdate, &ondelete, &match); e != nil {
				r.Close()
				return e
			}
			if parent == "query_retention_v1" {
				r.Close()
				return errors.New("external retention foreign key prevents migration")
			}
		}
		if e = r.Err(); e != nil {
			r.Close()
			return e
		}
		r.Close()
	}
	for _, stmt := range []string{`CREATE TEMP TABLE extended_retention_copy AS SELECT * FROM query_retention_v1`, `DROP TABLE query_retention_v1`, strings.Replace(querySchema, "(503,505,506,507)", check, 1), `INSERT INTO query_retention_v1 SELECT * FROM extended_retention_copy`, `DROP TABLE extended_retention_copy`} {
		if _, e = tx.ExecContext(ctx, stmt); e != nil {
			return e
		}
	}
	return nil
}
func (db *DB) ExtendedQueryEnabled(typ int) bool {
	return db.queryRetention != nil && ((typ == 514 && db.queryRetention.options.Enable514) || (typ == 508 && db.queryRetention.options.Enable508))
}
func (q *QueryRetention) freezeExtendedResultsRouteTx(ctx context.Context, tx *sql.Tx, c Command, owner PairingOwner) error {
	if !q.db.ExtendedQueryEnabled(c.CommandType) {
		return errors.New("extended query disabled")
	}
	var start int64
	if e := tx.QueryRowContext(ctx, `SELECT cohort_start FROM d2_extended_results_config_v1 WHERE type=?`, c.CommandType).Scan(&start); e != nil {
		return e
	}
	if start <= 0 || c.CreatedAt.UnixMilli() < start || owner.RobotID == "" {
		return errors.New("extended query requires new command and bound owner")
	}
	callbackType := 11
	if c.CommandType == 514 {
		callbackType = 1
	}
	var id, version int64
	var url string
	if e := tx.QueryRowContext(ctx, `SELECT id,updated_ms,callback_url FROM openapi_callbacks WHERE robot_id=? AND type=?`, owner.RobotID, callbackType).Scan(&id, &version, &url); e != nil {
		return e
	}
	if url == "" || len(url) > 2048 {
		return errors.New("registered extended query receiver required")
	}
	_, e := tx.ExecContext(ctx, `INSERT INTO d2_extended_results_route_v1(command_id,callback_type,callback_id,callback_version,recipient)VALUES(?,?,?,?,?)`, c.CommandID, callbackType, id, version, url)
	return e
}
func (q *QueryRetention) ExtendedResultsRecipientTx(ctx context.Context, tx *sql.Tx, id string) (string, bool, error) {
	var typ int
	if e := tx.QueryRowContext(ctx, `SELECT type FROM query_retention_enrollment_v1 WHERE command_id=?`, id).Scan(&typ); e != nil {
		return "", false, e
	}
	if typ != 514 && typ != 508 {
		return "", false, nil
	}
	if !q.db.ExtendedQueryEnabled(typ) {
		return "", true, nil
	}
	if e := q.checkCurrentOwnerTx(ctx, tx, id); e != nil {
		return "", true, e
	}
	var url string
	e := tx.QueryRowContext(ctx, `SELECT r.recipient FROM d2_extended_results_route_v1 r JOIN query_retention_enrollment_v1 e ON e.command_id=r.command_id JOIN openapi_callbacks c ON c.robot_id=e.owner_robot AND c.type=r.callback_type AND c.id=r.callback_id AND c.updated_ms=r.callback_version AND c.callback_url=r.recipient WHERE r.command_id=?`, id).Scan(&url)
	if errors.Is(e, sql.ErrNoRows) {
		return "", true, nil
	}
	return url, true, e
}
