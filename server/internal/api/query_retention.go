package api

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
)

// EnableSyntheticQueryRetention preserves the isolated test hook. Runtime callers use EnableQueryRetention.
func (s *Server) EnableSyntheticQueryRetention(q *sqlite.QueryRetention) error {
	return s.EnableQueryRetention(q)
}
func (s *Server) EnableQueryRetention(q *sqlite.QueryRetention) error {
	if q == nil || s.QueryRetention != nil {
		return errors.New("invalid query retention assembly")
	}
	if s.Hub != nil {
		if err := s.Hub.EnableQueryRetention(q); err != nil {
			return err
		}
	}
	s.QueryRetention = q
	if s.Pipeline != nil {
		s.Pipeline.QueryRetention = q
	}
	if s.Outbox != nil {
		s.Outbox.QueryRetention = q
	}

	return nil
}

func (s *Server) handleRetainedQuery(ctx context.Context, target, commandID string, item json.RawMessage) (bool, error) {
	if s.QueryRetention == nil {
		return false, errors.New("query retention is not enabled")
	}
	if _, ok := sqlite.PairingOwnerFromContext(ctx); !ok {
		if err := s.QueryRetention.Sweep(ctx, s.Now().UTC()); err != nil {
			return false, err
		}
		return false, sqlite.ErrQueryEventOwnerMissing
	}
	_, err := s.QueryRetention.Admit(ctx, target, commandID, item, s.Now().UTC())
	return err == nil, err
}
func (s *Server) handleRetainedQueryTx(ctx context.Context, tx *sql.Tx, target, commandID string, item json.RawMessage) (bool, error) {
	if s.QueryRetention == nil {
		return false, errors.New("query retention is not enabled")
	}
	if _, ok := sqlite.PairingOwnerFromContext(ctx); !ok {
		return false, sqlite.ErrQueryEventOwnerMissing
	}
	if err := sqlite.ValidateRetentionBody(item); err != nil {
		return false, err
	}
	_, err := s.QueryRetention.AdmitTx(ctx, tx, target, commandID, item, s.Now().UTC(), s.Now().UTC())
	return err == nil, err
}
