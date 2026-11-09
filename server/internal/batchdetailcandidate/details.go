// Package batchdetailcandidate is an unwired, non-persisting protocol candidate.
package batchdetailcandidate

import (
	"bytes"
	"encoding/json"
	"io"
	"strconv"
)

const MaxBytes = 32768
const MaxCells = 256

type Cell struct {
	TargetIndex int    `json:"targetIndex"`
	UnitIndex   int    `json:"unitIndex"`
	State       string `json:"state"`
	ErrorCode   int32  `json:"errorCode"`
}
type Detail struct {
	Version     int    `json:"version"`
	CommandType int    `json:"commandType"`
	TargetCount int    `json:"targetCount"`
	UnitCount   int    `json:"unitCount"`
	Coverage    string `json:"coverage"`
	Cells       []Cell `json:"cells"`
}
type View struct {
	LegacyCode   int
	DetailStatus string
	Rows         []string
}

// Exact object parsing rejects duplicate keys, unknown keys, and missing keys.
func object(raw []byte, keys ...string) (map[string]json.RawMessage, bool) {
	d := json.NewDecoder(bytes.NewReader(raw))
	token, err := d.Token()
	if err != nil || token != json.Delim('{') {
		return nil, false
	}
	m := map[string]json.RawMessage{}
	for d.More() {
		k, e := d.Token()
		if e != nil {
			return nil, false
		}
		key, ok := k.(string)
		if !ok {
			return nil, false
		}
		if _, exists := m[key]; exists {
			return nil, false
		}
		var value json.RawMessage
		if d.Decode(&value) != nil {
			return nil, false
		}
		m[key] = value
	}
	if _, e := d.Token(); e != nil {
		return nil, false
	}
	if _, e := d.Token(); e != io.EOF {
		return nil, false
	}
	if len(m) != len(keys) {
		return nil, false
	}
	for _, k := range keys {
		v, ok := m[k]
		if !ok || bytes.Equal(bytes.TrimSpace(v), []byte("null")) {
			return nil, false
		}
	}
	return m, true
}

// Accept rejects detail atomically. Expected dimensions must be derived from the
// same normalized plan, NOT raw request-array lengths. No content hashes or names.
func Accept(raw []byte, commandType, targets, units int) (*Detail, string) {
	if len(raw) == 0 {
		return nil, "ABSENT"
	}
	if len(raw) > MaxBytes {
		return nil, "REJECTED"
	}
	m, ok := object(raw, "version", "commandType", "targetCount", "unitCount", "coverage", "cells")
	if !ok {
		return nil, "REJECTED"
	}
	var version int
	if json.Unmarshal(m["version"], &version) != nil {
		return nil, "REJECTED"
	}
	if version != 1 {
		return nil, "UNSUPPORTED"
	}
	var v Detail
	if json.Unmarshal(raw, &v) != nil {
		return nil, "REJECTED"
	}
	if (commandType != 229 && commandType != 238) || v.CommandType != commandType || v.TargetCount != targets || v.UnitCount != units || targets < 1 || targets > MaxCells || units < 1 || units > MaxCells || targets*units > MaxCells || v.Coverage != "COMPLETE" || len(v.Cells) != targets*units {
		return nil, "REJECTED"
	}
	var cells []json.RawMessage
	if json.Unmarshal(m["cells"], &cells) != nil {
		return nil, "REJECTED"
	}
	for i, c := range v.Cells {
		if _, ok := object(cells[i], "targetIndex", "unitIndex", "state", "errorCode"); !ok {
			return nil, "REJECTED"
		}
		if c.TargetIndex != i/units || c.UnitIndex != i%units || c.ErrorCode < 0 {
			return nil, "REJECTED"
		}
		switch c.State {
		case "LOCAL_COMPLETED":
			if c.ErrorCode != 0 {
				return nil, "REJECTED"
			}
		case "LOCAL_FAILED":
			if c.ErrorCode == 0 {
				return nil, "REJECTED"
			}
		case "UNKNOWN", "NOT_ATTEMPTED":
		default:
			return nil, "REJECTED"
		}
	}
	return &v, "ACCEPTED"
}

// Present never changes the legacy result code, including when detail is rejected.
// Rows are fixed labels only: no HTML, names, message content or exception text.
func Present(raw []byte, commandType, targets, units, legacyCode int) View {
	v, status := Accept(raw, commandType, targets, units)
	out := View{LegacyCode: legacyCode, DetailStatus: status}
	if v == nil {
		return out
	}
	labels := map[string]string{"LOCAL_COMPLETED": "Local action completed (delivery unverified)", "LOCAL_FAILED": "Local operation failed (delivery unverified)", "NOT_ATTEMPTED": "Not attempted", "UNKNOWN": "Unknown"}
	for _, c := range v.Cells {
		out.Rows = append(out.Rows, strconv.Itoa(c.TargetIndex)+":"+strconv.Itoa(c.UnitIndex)+" "+labels[c.State]+" code="+strconv.FormatInt(int64(c.ErrorCode), 10))
	}
	return out
}
