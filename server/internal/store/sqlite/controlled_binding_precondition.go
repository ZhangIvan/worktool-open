package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"strconv"
	"time"
)

var (
	ErrBindingPreconditionRequired = errors.New("controlled binding precondition required")
	ErrBindingPreconditionInvalid  = errors.New("controlled binding precondition invalid")
	ErrBindingStale                = errors.New("controlled binding snapshot is stale")
)

// This projection is controlled-only; the ordinary legacy API is unchanged.
type ControlledRegisteredRobot struct {
	RegisteredRobotCandidate
	BindingRevision string `json:"bindingRevision"`
}

type BindingPrecondition struct {
	DeviceID string
	Revision string
}

type ControlledBindingResult struct {
	RobotID         string `json:"robotId"`
	DeviceID        string `json:"deviceId"`
	Changed         bool   `json:"changed"`
	BindingRevision string `json:"bindingRevision"`
}

// Canonical decimal strings keep the full signed SQLite integer range in JS.
func ValidBindingRevision(revision string) bool {
	if revision == "0" {
		return true
	}
	if len(revision) == 0 || len(revision) > 19 || revision[0] < '1' || revision[0] > '9' {
		return false
	}
	for _, c := range revision {
		if c < '0' || c > '9' {
			return false
		}
	}
	n, err := strconv.ParseInt(revision, 10, 64)
	return err == nil && n > 0
}

func controlledBindingRevision(ctx context.Context, c *sql.Conn, robot string) (string, error) {
	var count, positive, last int64
	if err := c.QueryRowContext(ctx, `SELECT COUNT(*),COUNT(CASE WHEN id>0 THEN 1 END),COALESCE(MAX(id),0) FROM audit_log WHERE subject=? AND kind IN ('admin_robot_bound','admin_robot_unbound')`, robot).Scan(&count, &positive, &last); err != nil {
		return "", err
	}
	// A nonpositive event is not the same thing as no history. Do not adopt it
	// as revision zero, even though normal production appends always use >0 IDs.
	if count != positive || last < 0 {
		return "", ErrRobotBindingBlocked
	}
	return strconv.FormatInt(last, 10), nil
}

func controlledBindingSnapshot(ctx context.Context, c *sql.Conn, robot string) (BindingPrecondition, error) {
	if err := registeredRobot(ctx, c, robot, func() error { return nil }); err != nil {
		return BindingPrecondition{}, err
	}
	var out BindingPrecondition
	var count int
	if err := c.QueryRowContext(ctx, `SELECT COUNT(*),COALESCE(MAX(device_id),'') FROM devices WHERE robot_id=?`, robot).Scan(&count, &out.DeviceID); err != nil {
		return out, err
	}
	if count > 1 {
		return BindingPrecondition{}, ErrRobotBindingBlocked
	}
	var err error
	out.Revision, err = controlledBindingRevision(ctx, c, robot)
	return out, err
}

// Bind requires a snapshot even for DELETE and no-op requests. Comparison,
// quiescence checks, update, audit append and returned revision share the same
// BEGIN IMMEDIATE transaction. A separate GET is never an operation receipt.
// This protects the new controlled writer, not old binaries opening this schema.
func (s *ControlledAdminRegistry) Bind(ctx context.Context, raw, robot, device string, unbind bool, at time.Time, expected BindingPrecondition) (result ControlledBindingResult, err error) {
	if !ValidRegistryID(robot) || (!unbind && device == "") {
		return result, ErrRobotRegistryInput
	}
	if expected.Revision == "" {
		return result, ErrBindingPreconditionRequired
	}
	if !ValidBindingRevision(expected.Revision) {
		return result, ErrBindingPreconditionInvalid
	}
	err = s.authorized(ctx, raw, func(c *sql.Conn, hash string) error {
		current, e := controlledBindingSnapshot(ctx, c, robot)
		if e != nil {
			return e
		}
		if current != expected {
			return ErrBindingStale
		}
		op := "bind"
		if unbind {
			op = "unbind"
			device = current.DeviceID
		}
		return controlledAdminGrant(ctx, c, hash, op, robot, device, at, func() error {
			changed, e := changeRobotBinding(ctx, controlledAdminSQL{c}, robot, device, unbind, at, func() error { return nil })
			if e != nil {
				return e
			}
			revision, e := controlledBindingRevision(ctx, c, robot)
			if e != nil {
				return e
			}
			result = ControlledBindingResult{RobotID: robot, DeviceID: device, Changed: changed, BindingRevision: revision}
			if unbind {
				result.DeviceID = ""
			}
			return nil
		})
	})
	if err != nil {
		result = ControlledBindingResult{}
	}
	return
}
