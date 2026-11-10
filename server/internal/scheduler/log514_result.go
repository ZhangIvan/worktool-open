package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
)

type log514ResultContextKey struct{}

func (s *Service) HandleLog514Result(ctx context.Context, target, id, event, digest string, item json.RawMessage) error {
	if err := sqlite.Validate514RawReceiptJSON(item); err != nil {
		return err
	}
	if s.QueryRetention == nil {
		return errors.New("514 retention not configured")
	}
	var shape struct {
		Type    int     `json:"type"`
		Code    *int    `json:"errorCode"`
		Cost    *int64  `json:"timeCost"`
		Log     *string `json:"log"`
		Meta    *string `json:"metaJson"`
		RunTime string  `json:"runTime"`
	}
	if json.Unmarshal(item, &shape) != nil || shape.Type != 514 || shape.Code == nil || shape.Cost == nil || *shape.Cost < 0 {
		return errors.New("invalid514 actual receipt")
	}
	r, e := wire.DecodeExecResult(item)
	if e != nil {
		return e
	}
	metadata := ""
	if shape.Meta != nil {
		metadata = *shape.Meta
	}
	sanitizedMeta, e := controlledResultMetadata(id, metadata, *shape.Code == 0)
	if e != nil {
		return e
	}
	cleanMeta, e := json.Marshal(sanitizedMeta)
	if e != nil {
		return e
	}
	var body json.RawMessage
	if *shape.Code == 0 {
		if shape.Log == nil || shape.Meta == nil {
			return errors.New("successful514 requires controlled log")
		}
		body, e = json.Marshal(map[string]any{"type": 514, "errorCode": *shape.Code, "log": *shape.Log, "metaJson": string(cleanMeta), "timeCost": *shape.Cost, "runTime": shape.RunTime})
		if e != nil {
			return e
		}
		if e = sqlite.ValidateRetentionBody(body); e != nil {
			return e
		}
	} else if shape.Log != nil && *shape.Log != "" {
		return errors.New("failed514 must not carry log")
	}
	// Never persist the raw log, path-bearing metadata or query body in normal receipts.
	r.RawMsg = ""
	r.MetaJSON = ""
	r.ErrorReason = ""
	r.SuccessList = nil
	r.FailList = nil
	ctx = context.WithValue(ctx, log514ResultContextKey{}, true)
	applied := false
	now := s.Now().UTC()
	e = s.QueryRetention.CommitLog514Result(ctx, target, id, event, digest, body, now, func(tx *sql.Tx, cmd sqlite.Command) error {
		_, err := s.handleResultTxMode(ctx, tx, id, r, false)
		applied = err == nil && cmd.State != "succeeded" && cmd.State != "failed" && cmd.State != "cancelled"
		return err
	})
	if e == nil && applied {
		s.breaker.Record(now, r.ErrorCode == 0)
	}
	return e
}
