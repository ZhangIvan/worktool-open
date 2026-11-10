package scheduler

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"encoding/json"
	"errors"
)

func controlledResultMetadata(id, raw string, required bool) (map[string]json.RawMessage, error) {
	if raw == "" {
		if required {
			return nil, errors.New("actual result metadata required")
		}
		return map[string]json.RawMessage{}, nil
	}
	if e := sqlite.Validate514RawReceiptJSON([]byte(raw)); e != nil {
		return nil, e
	}
	var m map[string]json.RawMessage
	if json.Unmarshal([]byte(raw), &m) != nil || m == nil {
		return nil, errors.New("invalid actual result metadata")
	}
	if v, ok := m["dispatchId"]; ok {
		var got *string
		if json.Unmarshal(v, &got) != nil || got == nil || *got != id {
			return nil, errors.New("actual result dispatch mismatch")
		}
	} else if required {
		return nil, errors.New("actual result dispatch required")
	}
	delete(m, "dispatchId")
	return m, nil
}
