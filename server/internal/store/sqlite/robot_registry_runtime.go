package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"strings"
)

const robotRuntimeSchema = `CREATE TABLE immutable_robot_runtime (version INTEGER PRIMARY KEY CHECK(version=1))`

// ConfigureRobotRegistryRuntime is called by the complete server before recovery
// or workers. It never adopts legacy identities or reconstructs historical owners.
// The marker prevents a later new-binary restart silently reverting routing rules.
func (db *DB) ConfigureRobotRegistryRuntime(ctx context.Context, enabled bool) error {
	var marked int
	if err := db.sql.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='immutable_robot_runtime'`).Scan(&marked); err != nil {
		return err
	}
	if !enabled {
		if marked != 0 {
			return errors.New("database requires -enable-robot-registry; downgrade requires restoring the pre-activation backup")
		}
		return nil
	}
	// Existing candidate schema validation is strict and runs before any workers.
	if err := db.EnableImmutableRobotOwnershipCandidate(ctx); err != nil {
		return err
	}
	return db.withTx(ctx, func(tx *sql.Tx) error {
		var n int
		// Unfinished legacy work cannot acquire a guessed owner or lose its callback.
		if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM commands c LEFT JOIN command_robot_owner_candidate p ON p.command_id=c.command_id AND p.device_id=c.target WHERE p.command_id IS NULL AND (c.state NOT IN ('succeeded','failed','cancelled') OR COALESCE(c.terminal_state,'')<>c.state OR COALESCE(c.terminal_at,0)<=0)`).Scan(&n); err != nil {
			return err
		}
		if n != 0 {
			return errors.New("unresolved legacy commands lack immutable ownership; reconcile before activation")
		}
		// 2026-12-03 真机复验发现：device_log（设备诊断日志，无回调接收器时永远 pending）等非机器人路由的
		// 出站行也被算作"未归属的遗留回调"，导致设备上传过一次日志后开启注册表的服务端再也无法重启。
		// 只有机器人路由的五种 kind 才需要归属证明；其余 kind 与机器人所有权无关，不阻断激活。
		if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM outbox o WHERE o.kind IN ('exec_result','query_result','event_callback','image_callback','message_push') AND o.status NOT IN ('delivered','dead','skipped') AND NOT (
		(o.kind IN ('exec_result','query_result') AND EXISTS (SELECT 1 FROM command_robot_owner_candidate p JOIN commands c ON c.command_id=p.command_id AND c.target=p.device_id WHERE p.command_id=o.command_id)) OR
		(o.kind IN ('event_callback','image_callback','message_push') AND EXISTS (SELECT 1 FROM event_outbox_owner_candidate ep JOIN inbound_event_robot_owner_candidate p ON p.device_id=ep.device_id AND p.event_id=ep.event_id WHERE ep.outbox_id=o.id AND COALESCE(p.robot_id,'')<>'')))`).Scan(&n); err != nil {
			return err
		}
		if n != 0 {
			return errors.New("unresolved legacy callbacks lack immutable ownership; reconcile before activation")
		}
		// Do not silently adopt pre-existing device/token identities. Their policy
		// requires explicit registration, which deliberately rejects occupied IDs.
		if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM devices d WHERE COALESCE(d.robot_id,'')<>'' AND NOT EXISTS (SELECT 1 FROM robot_registry_candidate r WHERE r.robot_id=d.robot_id)`).Scan(&n); err != nil {
			return err
		}
		if n != 0 {
			return errors.New("legacy device bindings are not explicitly registered; migration requires a separate reviewed plan")
		}
		if _, err := tx.ExecContext(ctx, strings.Replace(robotRuntimeSchema, "CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ", 1)); err != nil {
			return err
		}
		var ddl string
		if err := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE type='table' AND name='immutable_robot_runtime'`).Scan(&ddl); err != nil {
			return err
		}
		norm := func(s string) string { return strings.ToLower(strings.Join(strings.Fields(s), " ")) }
		if norm(ddl) != norm(robotRuntimeSchema) {
			return errors.New("incompatible robot runtime marker schema")
		}
		if err := tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE tbl_name='immutable_robot_runtime' AND type!='table'`).Scan(&n); err != nil {
			return err
		}
		if n != 0 {
			return errors.New("unexpected robot runtime marker schema objects")
		}
		if _, err := tx.ExecContext(ctx, `INSERT OR IGNORE INTO immutable_robot_runtime(version) VALUES(1)`); err != nil {
			return err
		}
		return nil
	})
}
