package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
)

type multi508ResultContextKey struct{}

func (s *Service) HandleMulti508Result(ctx context.Context, target, id, event, digest string, raw json.RawMessage) error {
	if e := sqlite.Validate514RawReceiptJSON(raw); e != nil {
		return e
	}
	if s.QueryRetention == nil {
		return errors.New("508 not configured")
	}
	var v struct {
		Type int    `json:"type"`
		Code *int   `json:"errorCode"`
		Cost *int64 `json:"timeCost"`
		Meta string `json:"metaJson"`
	}
	if json.Unmarshal(raw, &v) != nil || v.Type != 508 || v.Code == nil || v.Cost == nil || *v.Cost < 0 {
		return errors.New("invalid actual508 result")
	}
	var meta struct {
		Query *struct {
			Version  int    `json:"version"`
			Count    *int   `json:"emittedItemCount"`
			Coverage string `json:"coverage"`
		} `json:"query508"`
	}
	cleanMeta, e := controlledResultMetadata(id, v.Meta, *v.Code == 0)
	if e != nil {
		return e
	}
	count := -1
	if raw, ok := cleanMeta["query508"]; ok {
		if json.Unmarshal(raw, &meta.Query) != nil || meta.Query == nil || meta.Query.Version != 1 || meta.Query.Count == nil || *meta.Query.Count < 0 || *meta.Query.Count > 10000 || meta.Query.Coverage != "unverified" {
			return errors.New("invalid508 actual manifest")
		}
		count = *meta.Query.Count
	} else if *v.Code == 0 {
		return errors.New("successful508 requires actual manifest")
	}
	if *v.Code == 0 {
		if _, ok := cleanMeta["deviceDryRun"]; ok {
			return errors.New("dry-run508 is not actual collection")
		}
		if _, ok := cleanMeta["skipped"]; ok {
			return errors.New("skipped508 is not actual collection")
		}
	}
	r, e := wire.DecodeExecResult(raw)
	if e != nil {
		return e
	}
	r.RawMsg = ""
	r.ErrorReason = ""
	r.SuccessList = nil
	r.FailList = nil
	r.MetaJSON = ""
	if count >= 0 {
		sanitized, _ := json.Marshal(map[string]any{"query508": map[string]any{"version": 1, "emittedItemCount": count, "coverage": "unverified"}})
		r.MetaJSON = string(sanitized)
	}
	ctx = context.WithValue(ctx, multi508ResultContextKey{}, true)
	applied := false
	now := s.Now().UTC()
	e = s.QueryRetention.CommitMultiResult(ctx, target, id, event, digest, count, r.ErrorCode == 0, now, func(tx *sql.Tx, c sqlite.Command) error {
		_, e := s.handleResultTxMode(ctx, tx, id, r, false)
		applied = e == nil && c.State != "succeeded" && c.State != "failed" && c.State != "cancelled"
		return e
	})
	if e == nil && applied {
		s.breaker.Record(now, r.ErrorCode == 0)
	}
	return e
}
