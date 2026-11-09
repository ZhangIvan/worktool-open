package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"strings"
)

// EnableImmutableRobotOwnershipCandidate is explicit ownership assembly,
// never called by Open or migrations. Runtime activation adds compatibility checks. Call before
// workers start. Schema setup must succeed before atomic, one-way publication;
// there is deliberately no runtime downgrade switch or historical backfill.
func (db *DB) EnableImmutableRobotOwnershipCandidate(ctx context.Context) error {
	if err := db.InitCommandRobotOwnerCandidate(ctx); err != nil {
		return err
	}
	if err := db.InitEventOutboxOwnerCandidate(ctx); err != nil {
		return err
	}
	if err := db.initRobotRegistryCandidate(ctx); err != nil {
		return err
	}
	db.immutableRobotOwnership.Store(true)
	return nil
}
func (db *DB) ImmutableRobotOwnershipEnabled() bool { return db.immutableRobotOwnership.Load() }

var ErrCommandRobotOwnerCandidate = errors.New("command ownership: missing or conflicting authenticated owner")
var ErrCommandOwnerSchemaCandidate = errors.New("command ownership: incompatible existing schema")

const commandRobotOwnerCandidateSchema = `CREATE TABLE command_robot_owner_candidate (
 command_id TEXT PRIMARY KEY NOT NULL, robot_id TEXT NOT NULL, tenant TEXT NOT NULL, device_id TEXT NOT NULL,
 FOREIGN KEY(command_id) REFERENCES commands(command_id)
 )`

// Explicit isolated-schema setup only, never a migration or historical backfill.
func (db *DB) InitCommandRobotOwnerCandidate(ctx context.Context) error {
	return db.withTx(ctx, func(tx *sql.Tx) error {
		if _, err := tx.ExecContext(ctx, strings.Replace(commandRobotOwnerCandidateSchema, "CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ", 1)); err != nil {
			return err
		}
		rows, err := tx.QueryContext(ctx, `SELECT type,name,sql FROM sqlite_schema WHERE tbl_name='command_robot_owner_candidate'`)
		if err != nil {
			return err
		}
		defer rows.Close()
		table, index := 0, 0
		canonical := func(v string) string { return strings.ToLower(strings.Join(strings.Fields(v), " ")) }
		for rows.Next() {
			var kind, name string
			var ddl sql.NullString
			if err := rows.Scan(&kind, &name, &ddl); err != nil {
				return err
			}
			switch {
			case kind == "table" && name == "command_robot_owner_candidate" && ddl.Valid && canonical(ddl.String) == canonical(commandRobotOwnerCandidateSchema):
				table++
			case kind == "index" && name == "sqlite_autoindex_command_robot_owner_candidate_1" && !ddl.Valid:
				index++
			default:
				return ErrCommandOwnerSchemaCandidate
			}
		}
		if err := rows.Err(); err != nil {
			return err
		}
		if table != 1 || index != 1 {
			return ErrCommandOwnerSchemaCandidate
		}
		return nil
	})
}

// Opaque server-side evidence, never read from a command payload. Call only after
// actual request authentication; storage rechecks token scope and binding.
type CommandAdmissionScope struct{ tokenHash, robotID, tenant string }

func AuthenticatedCommandAdmissionScope(token APIToken) *CommandAdmissionScope {
	return &CommandAdmissionScope{tokenHash: token.TokenHash, robotID: token.RobotID, tenant: token.Tenant}
}
func (scope *CommandAdmissionScope) MatchesTenant(tenant string) bool {
	return validCommandScope(scope) && scope.tenant == tenant
}

func validCommandScope(scope *CommandAdmissionScope) bool {
	return scope != nil && scope.tokenHash != "" && scope.robotID != "" && scope.robotID != ReservedAdminScopeRobotID && scope.robotID != ReservedApproverScopeRobotID
}
func (db *DB) ValidateCommandAdmissionScope(ctx context.Context, tx *sql.Tx, scope *CommandAdmissionScope) error {
	if !validCommandScope(scope) {
		return ErrCommandRobotOwnerCandidate
	}
	var count int
	query := `SELECT COUNT(*) FROM api_tokens WHERE token_hash=? AND robot_id=? AND tenant=? AND status='active'`
	var err error
	if tx == nil {
		err = db.sql.QueryRowContext(ctx, query, scope.tokenHash, scope.robotID, scope.tenant).Scan(&count)
	} else {
		err = tx.QueryRowContext(ctx, query, scope.tokenHash, scope.robotID, scope.tenant).Scan(&count)
	}
	if err != nil {
		return err
	}
	if count != 1 {
		return ErrCommandRobotOwnerCandidate
	}
	return nil
}

// Caller must roll back its transaction on error. The writer lock fences binding
// changes, and command plus owner insertion are in that same transaction.
func (db *DB) InsertCommandWithRobotOwnerCandidate(ctx context.Context, tx *sql.Tx, c Command, scope *CommandAdmissionScope) error {
	if tx == nil || !validCommandScope(scope) || strings.HasPrefix(c.Target, "v1:") {
		return ErrCommandRobotOwnerCandidate
	}
	res, err := tx.ExecContext(ctx, `UPDATE devices SET updated_at=updated_at WHERE device_id=?`, c.Target)
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n != 1 {
		return ErrCommandRobotOwnerCandidate
	}
	if db.ImmutableRobotOwnershipEnabled() {
		if err = db.registeredRobotTx(ctx, tx, scope.robotID); err != nil {
			return err
		}
	}
	if err = db.ValidateCommandAdmissionScope(ctx, tx, scope); err != nil {
		return err
	}
	var robot sql.NullString
	if err = tx.QueryRowContext(ctx, `SELECT robot_id FROM devices WHERE device_id=?`, c.Target).Scan(&robot); err != nil {
		return err
	}
	if !robot.Valid || robot.String != scope.robotID {
		return ErrCommandRobotOwnerCandidate
	}
	if err = db.InsertCommand(ctx, tx, c); err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO command_robot_owner_candidate(command_id,robot_id,tenant,device_id) VALUES(?,?,?,?)`, c.CommandID, scope.robotID, scope.tenant, c.Target)
	return err
}

// Replay uses the captured owner, never today's mapping. A legacy command with
// no snapshot is not eligible, even if today's binding matches the request.
func (db *DB) ValidateCommandReplayOwner(ctx context.Context, tx *sql.Tx, commandID string, scope *CommandAdmissionScope) error {
	if err := db.ValidateCommandAdmissionScope(ctx, tx, scope); err != nil {
		return err
	}
	var robot, tenant string
	query := `SELECT o.robot_id,o.tenant FROM command_robot_owner_candidate o JOIN commands c ON c.command_id=o.command_id AND c.target=o.device_id WHERE o.command_id=?`
	var err error
	if tx == nil {
		err = db.sql.QueryRowContext(ctx, query, commandID).Scan(&robot, &tenant)
	} else {
		err = tx.QueryRowContext(ctx, query, commandID).Scan(&robot, &tenant)
	}
	if errors.Is(err, sql.ErrNoRows) {
		return ErrCommandRobotOwnerCandidate
	}
	if err != nil {
		return err
	}
	if robot != scope.robotID || tenant != scope.tenant {
		return ErrCommandRobotOwnerCandidate
	}
	return nil
}

func (db *DB) CommandRobotOwnerCandidate(ctx context.Context, commandID string) (robotID string, known bool, err error) {
	err = db.sql.QueryRowContext(ctx, `SELECT o.robot_id FROM command_robot_owner_candidate o JOIN commands c ON c.command_id=o.command_id AND c.target=o.device_id WHERE o.command_id=?`, commandID).Scan(&robotID)
	if errors.Is(err, sql.ErrNoRows) {
		return "", false, nil
	}
	if err != nil {
		return "", false, err
	}
	return robotID, true, nil
}
