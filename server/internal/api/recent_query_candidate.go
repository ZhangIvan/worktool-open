package api

import (
	"bytes"
	"encoding/json"
	"errors"
	"strings"

	"cn.worktool.open/server/internal/store/sqlite"
)

// recentQueryCandidate is an in-memory shape only. It is deliberately not wired
// to ordinary/reliable dispatch, persistence, callbacks or retention. Acceptance
// here does not imply delivery, execution success or complete recent history.
type recentQueryCandidate struct {
	MessageList []string
}

// validateRecentQueryCandidate prepares a possible 505 contract without enabling
// it. target and commandID must come from the authenticated envelope; cmd/found
// must come from the store lookup for that commandID, never from item identity.
func validateRecentQueryCandidate(target, commandID string, item json.RawMessage, cmd sqlite.Command, found bool) (recentQueryCandidate, error) {
	invalid := func() (recentQueryCandidate, error) {
		return recentQueryCandidate{}, errors.New("invalid recent query candidate")
	}
	if strings.TrimSpace(commandID) == "" || strings.TrimSpace(target) == "" {
		return invalid()
	}
	if err := sqlite.ValidateQuerySource(target, commandID, item, cmd, found); err != nil {
		return recentQueryCandidate{}, err
	}
	var raw struct {
		Type        int             `json:"type"`
		MessageList json.RawMessage `json:"messageList"`
	}
	if json.Unmarshal(item, &raw) != nil || raw.Type != 505 {
		return invalid()
	}
	list := bytes.TrimSpace(raw.MessageList)
	if len(list) == 0 || list[0] != '[' {
		return invalid()
	}
	var elements []json.RawMessage
	if json.Unmarshal(list, &elements) != nil {
		return invalid()
	}
	names := make([]string, 0, len(elements))
	for _, element := range elements {
		value := bytes.TrimSpace(element)
		var name string
		// json.Unmarshal(null, *string) succeeds; reject null explicitly.
		if len(value) == 0 || value[0] != '"' || json.Unmarshal(value, &name) != nil {
			return invalid()
		}
		names = append(names, name)
	}
	return recentQueryCandidate{MessageList: names}, nil
}
