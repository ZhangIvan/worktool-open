package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"time"
)

// Enrollment is written only by the real INSERT command path, in the same SQL
// transaction. Updating/reordering an old row cannot enroll it. It is command
// provenance, not permission to retain query dedup evidence indefinitely.
func (q *QueryRetention) enrollNewCommandTx(ctx context.Context, tx *sql.Tx, c Command) error {
	if c.CommandType != 508 && c.CommandType != 514 && c.CommandType != 239 && c.CommandType != 503 && c.CommandType != 505 && c.CommandType != 506 && c.CommandType != 507 {
		return nil
	}
	if c.CommandType == 239 && !q.options.Enable239 {
		return nil
	}
	if (c.CommandType == 508 || c.CommandType == 514) && !q.db.ExtendedQueryEnabled(c.CommandType) {
		return nil
	}
	if c.DryRun || c.CreatedAt.Before(q.options.CohortStart) {
		return nil
	}
	if err := q.lock(ctx, tx); err != nil {
		return err
	}
	owner, found, err := q.db.CurrentPairingOwnerTx(ctx, tx, c.Target)
	if err != nil {
		return err
	}
	if !found {
		return ErrQueryOwnerMissing
	}
	if len(owner.RobotID) > 1024 {
		return errors.New("query owner recipient exceeds limit")
	}
	var submitted struct {
		MessageID string `json:"messageId"`
	}
	if json.Unmarshal([]byte(c.Payload), &submitted) != nil || len(c.CommandID) > 1024 || len(c.Target) > 1024 || len(submitted.MessageID) > 1024 {
		return errors.New("invalid new query command binding")
	}
	var n, dn int
	var bytes, deviceBytes int64
	if err := tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(sum(length(CAST(command_id AS BLOB))+length(CAST(target AS BLOB))+length(CAST(message_id AS BLOB))+length(CAST(owner_realm AS BLOB))+length(CAST(owner_incarnation AS BLOB))+length(CAST(owner_robot AS BLOB))+128+CASE WHEN type IN(239,503,505,508,514) THEN 4096 ELSE 0 END),0),COALESCE(sum(CASE WHEN target=? THEN 1 ELSE 0 END),0),COALESCE(sum(CASE WHEN target=? THEN length(CAST(command_id AS BLOB))+length(CAST(target AS BLOB))+length(CAST(message_id AS BLOB))+length(CAST(owner_realm AS BLOB))+length(CAST(owner_incarnation AS BLOB))+length(CAST(owner_robot AS BLOB))+128+CASE WHEN type IN(239,503,505,508,514) THEN 4096 ELSE 0 END ELSE 0 END),0) FROM query_retention_enrollment_v1`, c.Target, c.Target).Scan(&n, &bytes, &dn, &deviceBytes); err != nil {
		return err
	}
	size := int64(len(c.CommandID) + len(c.Target) + len(submitted.MessageID) + len(owner.Realm) + len(owner.Incarnation) + len(owner.RobotID) + 128)
	if c.CommandType == 239 || c.CommandType == 503 || c.CommandType == 505 || c.CommandType == 508 || c.CommandType == 514 {
		size += 4096
	}
	if n >= q.options.MaxRows || dn >= q.options.MaxDeviceRows || bytes+size > q.options.MaxBytes || deviceBytes+size > q.options.MaxDeviceBytes {
		return ErrQueryRetentionFull
	}
	// No UPSERT: command deletion followed by same-ID creation must not reset any
	// binding or first terminal anchor. The failed insert rolls back the command.
	cfg, err := q.configTx(ctx, tx)
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO query_retention_enrollment_v1(command_id,target,type,message_id,mode,owner_realm,owner_incarnation,owner_robot,created_at) VALUES(?,?,?,?,?,?,?,?,?)`, c.CommandID, c.Target, c.CommandType, submitted.MessageID, cfg.Mode, owner.Realm, owner.Incarnation, owner.RobotID, c.CreatedAt.UnixMilli())
	if err != nil {
		return err
	}
	if c.CommandType == 508 || c.CommandType == 514 {
		if err = q.freezeExtendedResultsRouteTx(ctx, tx, c, owner); err != nil {
			return err
		}
	}
	if c.CommandType == 239 {
		if err = q.freezeQuery239RouteTx(ctx, tx, c, owner); err != nil {
			return err
		}
	}
	if c.CommandType == 503 && c.Target == q.options.global503Device && q.options.global503URL != "" {
		_, err = tx.ExecContext(ctx, `INSERT INTO d2_runtime_503_grants_v1(command_id,recipient) VALUES(?,?)`, c.CommandID, q.options.global503URL)
	}
	if err == nil && (c.CommandType == 503 || c.CommandType == 505) {
		err = q.freezeOrdinaryQueryRouteTx(ctx, tx, c, owner)
	}
	if err == nil && c.CommandType == 503 && q.options.durable503Receipts {
		_, err = tx.ExecContext(ctx, `INSERT INTO query503_protocol_v1(command_id) VALUES(?)`, c.CommandID)
	}
	return err
}
func (q *QueryRetention) anchorTerminalTx(ctx context.Context, tx *sql.Tx, c Command) error {
	if err := q.lock(ctx, tx); err != nil {
		return err
	}
	var target, state string
	var typ int
	var at int64
	err := tx.QueryRowContext(ctx, `SELECT target,type,terminal_at,terminal_state FROM query_retention_enrollment_v1 WHERE command_id=?`, c.CommandID).Scan(&target, &typ, &at, &state)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	if target != c.Target || typ != c.CommandType || c.DryRun {
		return errors.New("immutable query enrollment binding changed")
	}
	if state != "" {
		if c.State != state || !c.TerminalState.Valid || c.TerminalState.String != state || !c.TerminalAt.Valid || c.TerminalAt.Time.UnixMilli() != at {
			return errors.New("immutable query terminal anchor changed")
		}
		return nil
	}
	if c.State != "succeeded" && c.State != "failed" && c.State != "cancelled" {
		return nil
	}
	if !c.TerminalAt.Valid || !c.TerminalState.Valid || c.TerminalState.String != c.State || c.TerminalAt.Time.UnixMilli() <= 0 {
		return errors.New("query terminal requires durable server timestamp")
	}
	_, err = tx.ExecContext(ctx, `UPDATE query_retention_enrollment_v1 SET terminal_at=?,terminal_state=? WHERE command_id=? AND terminal_state=''`, c.TerminalAt.Time.UnixMilli(), c.State, c.CommandID)
	return err
}
func (q *QueryRetention) enrolledCommandTx(ctx context.Context, tx *sql.Tx, id string) (Command, error) {
	c, found, err := q.db.GetCommandForUpdate(ctx, tx, id)
	if err != nil {
		return c, err
	}
	if !found {
		return c, errors.New("query command absent")
	}
	var target, mid, state string
	var typ int
	var created, terminal int64
	var conflict bool
	err = tx.QueryRowContext(ctx, `SELECT target,type,message_id,created_at,terminal_at,terminal_state,terminal_conflict FROM query_retention_enrollment_v1 WHERE command_id=?`, id).Scan(&target, &typ, &mid, &created, &terminal, &state, &conflict)
	if errors.Is(err, sql.ErrNoRows) {
		return c, errors.New("query command has no immutable cohort enrollment")
	}
	if err != nil {
		return c, err
	}
	if c.Target != target || c.CommandType != typ || c.DryRun {
		return c, errors.New("query command enrollment ownership mismatch")
	}
	if err := q.checkCurrentOwnerTx(ctx, tx, id); err != nil {
		return c, err
	}
	if conflict {
		return c, ErrQueryTerminalConflict
	}
	if state != "" && c.State != state {
		return c, errors.New("query command terminal state disagrees with immutable anchor")
	}
	// Mutable queue priority timestamps and payload updates are never authority for
	// correlation or terminal confirmation after initial enrollment.
	payload, _ := json.Marshal(map[string]string{"messageId": mid})
	c.Payload = string(payload)
	c.CreatedAt = time.UnixMilli(created)
	c.TerminalAt = sql.NullTime{}
	c.TerminalState = sql.NullString{}
	if state != "" {
		c.TerminalAt = sql.NullTime{Time: time.UnixMilli(terminal), Valid: true}
		c.TerminalState = sql.NullString{String: state, Valid: true}
	}
	return c, nil
}

// ValidateEnrollmentTx checks the same immutable enrollment used by admission.
func (q *QueryRetention) ValidateEnrollmentTx(ctx context.Context, tx *sql.Tx, target, id string, item json.RawMessage) error {
	c, err := q.enrolledCommandTx(ctx, tx, id)
	if err != nil {
		return err
	}
	if err := ValidateQuerySource(target, id, item, c, true); err != nil {
		return err
	}
	return q.ValidateEventOwnerTx(ctx, tx, target, id)
}

// Database guards apply only to explicitly enrolled commands. Older writers can
// still operate on legacy commands but cannot rewrite the
// enrolled identity, or invent/roll back an enrolled terminal anchor.
var queryEnrollmentGuards = map[string]string{
	"query_retention_command_binding_v1":  `CREATE TRIGGER IF NOT EXISTS query_retention_command_binding_v1 BEFORE UPDATE OF command_id,target,command_type,payload,dry_run ON commands WHEN EXISTS(SELECT 1 FROM query_retention_enrollment_v1 WHERE command_id=OLD.command_id) AND (NEW.command_id<>OLD.command_id OR NEW.target<>OLD.target OR NEW.command_type<>OLD.command_type OR NEW.payload<>OLD.payload OR NEW.dry_run<>OLD.dry_run) BEGIN SELECT RAISE(ABORT,'immutable enrolled query binding'); END`,
	"query_retention_command_terminal_v1": `CREATE TRIGGER IF NOT EXISTS query_retention_command_terminal_v1 BEFORE UPDATE OF state,terminal_at,terminal_state ON commands WHEN EXISTS(SELECT 1 FROM query_retention_enrollment_v1 e WHERE e.command_id=OLD.command_id AND ((e.terminal_state<>'' AND (NEW.state<>e.terminal_state OR COALESCE(NEW.terminal_state,'')<>e.terminal_state OR COALESCE(NEW.terminal_at,0)<>e.terminal_at)) OR (NEW.state IN ('succeeded','failed','cancelled') AND (e.terminal_state<>NEW.state OR e.terminal_at<>COALESCE(NEW.terminal_at,0))))) BEGIN SELECT RAISE(ABORT,'immutable enrolled query terminal anchor'); END`,
}

var ErrQueryTerminalConflict = errors.New("query terminal evidence conflicts; release suppressed")

// MarkTerminalConflictTx records contradictory execution evidence without
// rewriting the command's already committed execution state or immutable time.
func (q *QueryRetention) MarkTerminalConflictTx(ctx context.Context, tx *sql.Tx, id string, now time.Time) error {
	if err := q.lock(ctx, tx); err != nil {
		return err
	}
	res, err := tx.ExecContext(ctx, `UPDATE query_retention_enrollment_v1 SET terminal_conflict=1 WHERE command_id=?`, id)
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil || n == 0 {
		return err
	}
	if _, err = tx.ExecContext(ctx, `UPDATE query_retention_v1 SET data_state='terminal_conflict',body=CASE WHEN type IN(239,514,508) THEN '' ELSE body END,delivery_state=CASE WHEN delivery_state IN ('waiting','pending','retry') THEN 'suppressed' ELSE delivery_state END WHERE command_id=?`, id); err != nil {
		return err
	}
	var typ int
	if err = tx.QueryRowContext(ctx, `SELECT type FROM query_retention_enrollment_v1 WHERE command_id=?`, id).Scan(&typ); err != nil {
		return err
	}
	if typ == 508 {
		if _, err = tx.ExecContext(ctx, `UPDATE d2_extended_results_items_v1 SET data_state='terminal_conflict',body='',delivery_state=CASE WHEN delivery_state='delivered' THEN delivery_state ELSE 'suppressed' END WHERE command_id=?`, id); err != nil {
			return err
		}
	}
	return q.db.InsertAudit(ctx, tx, "query_terminal_conflict", id, `{"release":"suppressed","executionStateChanged":false}`, now)
}

func (q *QueryRetention) IsEnrolledTx(ctx context.Context, tx *sql.Tx, id string) (bool, error) {
	var count int
	err := tx.QueryRowContext(ctx, `SELECT count(*) FROM query_retention_enrollment_v1 WHERE command_id=?`, id).Scan(&count)
	return count == 1, err
}

var ErrQueryOwnerMissing = errors.New("query retention requires a fresh trusted device pairing; legacy ownership is not inherited")
var ErrQueryOwnerChanged = errors.New("query pairing or recipient ownership changed; event rejected")
var ErrQueryEventOwnerMissing = errors.New("query event requires authenticated session ownership")

func (q *QueryRetention) enrollmentOwnerTx(ctx context.Context, tx *sql.Tx, id string) (o PairingOwner, err error) {
	err = tx.QueryRowContext(ctx, `SELECT owner_realm,target,owner_incarnation,owner_robot FROM query_retention_enrollment_v1 WHERE command_id=?`, id).Scan(&o.Realm, &o.DeviceID, &o.Incarnation, &o.RobotID)
	return
}
func (q *QueryRetention) checkCurrentOwnerTx(ctx context.Context, tx *sql.Tx, id string) error {
	frozen, err := q.enrollmentOwnerTx(ctx, tx, id)
	if err != nil {
		return err
	}
	current, found, err := q.db.CurrentPairingOwnerTx(ctx, tx, frozen.DeviceID)
	if err != nil {
		return err
	}
	if !found || current.Realm != frozen.Realm || current.DeviceID != frozen.DeviceID || current.Incarnation != frozen.Incarnation || current.RobotID != frozen.RobotID {
		return ErrQueryOwnerChanged
	}
	return nil
}

// Only trusted server code can populate this context. Wire metadata is ignored.
func (q *QueryRetention) ValidateEventOwnerTx(ctx context.Context, tx *sql.Tx, target, id string) error {
	source, found := PairingOwnerFromContext(ctx)
	if !found {
		return ErrQueryEventOwnerMissing
	}
	frozen, err := q.enrollmentOwnerTx(ctx, tx, id)
	if err != nil {
		return err
	}
	if target != frozen.DeviceID || source.DeviceID != frozen.DeviceID || source.Realm != frozen.Realm || source.Incarnation != frozen.Incarnation {
		return ErrQueryOwnerChanged
	}
	return q.checkCurrentOwnerTx(ctx, tx, id)
}

// Used only after reading an authenticated, committed reliable inbox record.
// Admission must never use this helper in place of its actual session context.
func (q *QueryRetention) ContextForDurableEventTx(ctx context.Context, tx *sql.Tx, target, id string) (context.Context, error) {
	cmd, found, err := q.db.GetCommandForUpdate(ctx, tx, id)
	if err != nil {
		return ctx, err
	}
	if !found {
		return ctx, errors.New("durable query command missing")
	}
	if cmd.CommandType != 503 && cmd.CommandType != 505 && cmd.CommandType != 506 && cmd.CommandType != 507 {
		return ctx, nil
	}
	if cmd.Target != target {
		return ctx, ErrQueryOwnerChanged
	}
	if _, err = q.enrolledCommandTx(ctx, tx, id); err != nil {
		return ctx, err
	}
	owner, err := q.enrollmentOwnerTx(ctx, tx, id)
	if err != nil {
		return ctx, err
	}
	return WithPairingOwner(ctx, owner), nil
}

func (q *QueryRetention) ValidateDispatchOwner(ctx context.Context, id, target string) error {
	return q.transaction(ctx, func(tx *sql.Tx) error {
		c, found, err := q.db.GetCommandForUpdate(ctx, tx, id)
		if err != nil {
			return err
		}
		if !found {
			return errors.New("dispatch command missing")
		}
		if c.CommandType != 508 && c.CommandType != 514 && c.CommandType != 239 && c.CommandType != 503 && c.CommandType != 505 && c.CommandType != 506 && c.CommandType != 507 {
			return nil
		}
		if c.CommandType == 239 {
			url, _, e := q.Query239RecipientTx(ctx, tx, id)
			if e != nil {
				return e
			}
			if url == "" {
				return errors.New("239 dispatch grant revoked or receiver unavailable")
			}
		}
		if c.CommandType == 514 || c.CommandType == 508 {
			url, _, e := q.ExtendedResultsRecipientTx(ctx, tx, id)
			if e != nil {
				return e
			}
			if url == "" {
				return errors.New("extended query dispatch grant unavailable")
			}
		}
		return q.ValidateEventOwnerTx(ctx, tx, target, id)
	})
}
