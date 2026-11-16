package sqlite

import (
	"cn.worktool.open/server/internal/wire"
	"context"
	"database/sql"
	"errors"
	"strings"
	"time"
)

// The witness survives queue cleanup. A reused command ID never gains fresh authority.
const ordinarySendAuthorityDDL = `CREATE TABLE ordinary_send_authority_v1 (
 command_id TEXT PRIMARY KEY NOT NULL,
 owner_realm TEXT NOT NULL,
 owner_incarnation TEXT NOT NULL,
 owner_robot TEXT NOT NULL,
 owner_digest TEXT NOT NULL CHECK(length(owner_digest)=64),
 payload_digest TEXT NOT NULL CHECK(length(payload_digest)=64),
 created_at INTEGER NOT NULL CHECK(created_at>0),
 expires_at INTEGER NOT NULL CHECK(expires_at-created_at=86400000)
 )`

func ordinaryAuthoritySchema(ctx context.Context, tx *sql.Tx) (bool, error) {
	rows, err := tx.QueryContext(ctx, `SELECT type,name,COALESCE(sql,''),0 FROM sqlite_master WHERE lower(name) GLOB 'ordinary_send_authority_*' OR lower(tbl_name) GLOB 'ordinary_send_authority_*'
 UNION ALL SELECT type,name,COALESCE(sql,''),1 FROM sqlite_temp_master WHERE lower(name) GLOB 'ordinary_send_authority_*' OR lower(tbl_name) GLOB 'ordinary_send_authority_*'`)
	if err != nil {
		return false, err
	}
	defer rows.Close()
	table, index := 0, 0
	normalize := func(s string) string { return strings.Join(strings.Fields(s), " ") }
	for rows.Next() {
		var kind, name, ddl string
		var temporary int
		if err := rows.Scan(&kind, &name, &ddl, &temporary); err != nil {
			return false, err
		}
		switch {
		case temporary == 0 && kind == "table" && name == "ordinary_send_authority_v1" && normalize(ddl) == normalize(ordinarySendAuthorityDDL):
			table++
		case temporary == 0 && kind == "index" && name == "sqlite_autoindex_ordinary_send_authority_v1_1" && ddl == "":
			index++
		default:
			return false, errors.New("unsupported ordinary send authority schema")
		}
	}
	if err := rows.Err(); err != nil {
		return false, err
	}
	if table == 0 && index == 0 {
		return false, nil
	}
	if table != 1 || index != 1 {
		return false, errors.New("partial ordinary send authority schema")
	}
	return true, nil
}

func (db *DB) ordinarySendOwner(ctx context.Context, tx *sql.Tx, cmd Command) (PairingOwner, string, bool, error) {
	owner, ok, err := db.CurrentPairingOwnerTx(ctx, tx, cmd.Target)
	if err != nil || !ok || owner.RobotID == "" {
		return owner, "", false, err
	}
	var robot, tenant string
	err = tx.QueryRowContext(ctx, `SELECT robot_id,tenant FROM command_robot_owner_candidate WHERE command_id=? AND device_id=?`, cmd.CommandID, cmd.Target).Scan(&robot, &tenant)
	if errors.Is(err, sql.ErrNoRows) {
		return owner, "", false, nil
	}
	if err != nil {
		return owner, "", false, err
	}
	if robot != owner.RobotID {
		return owner, "", false, nil
	}
	digest, err := wire.OrdinarySendOwnerDigest(owner.Realm, owner.DeviceID, owner.Incarnation, owner.RobotID, tenant)
	return owner, digest, err == nil, err
}

// Insert only after the owning transaction has authenticated and inserted a new command.
func (db *DB) InsertOrdinarySendAuthority(ctx context.Context, tx *sql.Tx, cmd Command, ttl time.Duration) error {
	if tx == nil || !db.ImmutableRobotOwnershipEnabled() || cmd.CommandType != 203 || cmd.DryRun ||
		ttl.Milliseconds() != wire.OrdinarySendAuthorityTTLMillis {
		return errors.New("ordinary send authority admission unavailable")
	}
	pairing, owner, ok, err := db.ordinarySendOwner(ctx, tx, cmd)
	if err != nil {
		return err
	}
	if !ok {
		return ErrCommandRobotOwnerCandidate
	}
	digest, err := wire.OrdinarySendPayloadDigest([]byte(cmd.Payload))
	if err != nil {
		return err
	}
	exists, err := ordinaryAuthoritySchema(ctx, tx)
	if err != nil {
		return err
	}
	if !exists {
		if _, err := tx.ExecContext(ctx, ordinarySendAuthorityDDL); err != nil {
			return err
		}
	}
	// Never remove a duplicate witness to make space for a new command.
	var retained int
	if err := tx.QueryRowContext(ctx, "SELECT COUNT(*) FROM ordinary_send_authority_v1").Scan(&retained); err != nil {
		return err
	}
	if retained >= 65536 {
		return errors.New("ordinary send authority capacity reached")
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO ordinary_send_authority_v1
	(command_id,owner_realm,owner_incarnation,owner_robot,owner_digest,payload_digest,created_at,expires_at)
	VALUES(?,?,?,?,?,?,?,?)`, cmd.CommandID, pairing.Realm, pairing.Incarnation, pairing.RobotID,
		owner, digest, cmd.CreatedAt.UnixMilli(), cmd.CreatedAt.Add(ttl).UnixMilli())

	return err
}

// Current command state and authenticated session ownership are checked in one read snapshot.
func (db *DB) OrdinarySendAuthority(ctx context.Context, id string, session PairingOwner, tokenVersion int64, now time.Time) (out wire.OrdinarySendAuthority, found bool, err error) {
	if !db.ImmutableRobotOwnershipEnabled() || session.Incarnation == "" || session.RobotID == "" {
		return
	}
	err = db.withTx(ctx, func(tx *sql.Tx) error {
		exists, err := ordinaryAuthoritySchema(ctx, tx)
		if err != nil || !exists {
			return err
		}
		cmd, ok, err := db.GetCommandForUpdate(ctx, tx, id)
		if err != nil || !ok || cmd.State != "queued" || cmd.DryRun || cmd.CommandType != 203 || cmd.Target != session.DeviceID {
			return err
		}
		current, owner, eligible, err := db.ordinarySendOwner(ctx, tx, cmd)
		if err != nil || !eligible || current != session {
			return err
		}
		var storedToken int64
		var status string
		if err = tx.QueryRowContext(ctx, `SELECT token_version,status FROM devices WHERE device_id=?`, session.DeviceID).Scan(&storedToken, &status); err != nil {
			return err
		}
		if storedToken != tokenVersion || status == "paused" || status == "revoked" {
			return nil
		}
		err = tx.QueryRowContext(ctx, `SELECT owner_digest,payload_digest,created_at,expires_at FROM ordinary_send_authority_v1 WHERE command_id=?`, id).Scan(&out.OwnerDigest, &out.PayloadDigest, &out.CreatedAt, &out.ExpiresAt)
		if errors.Is(err, sql.ErrNoRows) {
			return nil
		}
		if err != nil {
			return err
		}
		if out.OwnerDigest != owner || out.CreatedAt != cmd.CreatedAt.UnixMilli() || now.UnixMilli() < out.CreatedAt || now.UnixMilli() >= out.ExpiresAt {
			return nil
		}
		digest, err := wire.OrdinarySendPayloadDigest([]byte(cmd.Payload))
		if err != nil || digest != out.PayloadDigest {
			return err
		}
		out.Version, out.DeviceID, out.TokenVersion = 1, session.DeviceID, tokenVersion
		found = true
		return nil
	})
	if err != nil {
		found = false
	}
	return
}

// QueuedForOrdinarySession applies authority eligibility before LIMIT so old
// unprovisioned commands never block ordinary traffic or acquire an owner.
func (db *DB) QueuedForOrdinarySession(ctx context.Context, target string, limit int, oldest, now time.Time, session PairingOwner, capable bool) (out []Command, err error) {
	err = db.withTx(ctx, func(tx *sql.Tx) error {
		filter := ` AND command_type<>203 `
		var args []any
		if capable && session.RobotID != "" && session.Incarnation != "" && db.ImmutableRobotOwnershipEnabled() {
			exists, err := ordinaryAuthoritySchema(ctx, tx)
			if err != nil {
				return err
			}
			if exists {
				filter = ` AND (command_type<>203 OR EXISTS (
					SELECT 1 FROM ordinary_send_authority_v1 w
					WHERE w.command_id=commands.command_id AND w.owner_realm=?
					AND w.owner_incarnation=? AND w.owner_robot=?
					AND w.created_at=commands.created_at AND w.expires_at>?
				)) `
				args = []any{session.Realm, session.Incarnation, session.RobotID, now.UnixMilli()}
			}
		}
		var err error
		out, err = db.queuedForTargetSince(ctx, tx, target, limit, oldest, filter, args)
		return err
	})
	return
}
