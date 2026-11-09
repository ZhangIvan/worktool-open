package sqlite

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"

	"cn.worktool.open/server/internal/wire"
)

// ValidateRecentQueryReceipt keeps 505 query bodies off the independent receipt
// storage paths. Existing execution diagnostic fields retain their meanings.
// It neither confirms a query nor upgrades a legacy receipt to a durable ACK.
func ValidateRecentQueryReceipt(item json.RawMessage, commandID string) error {
	bad := errors.New("invalid recent query execution receipt")
	if commandID == "" || len(item) > 128<<10 {
		return bad
	}
	dec := json.NewDecoder(bytes.NewReader(item))
	if retentionUniqueJSON(dec) != nil {
		return bad
	}
	if _, err := dec.Token(); err != io.EOF {
		return bad
	}
	var fields map[string]json.RawMessage
	if json.Unmarshal(item, &fields) != nil || fields == nil {
		return bad
	}
	allowed := map[string]bool{"type": true, "errorCode": true, "errorReason": true, "runTime": true, "timeCost": true, "successList": true, "failList": true, "metaJson": true, "rawMsg": true, "epoch": true}
	for key := range fields {
		if !allowed[key] {
			return bad
		}
	}
	r, err := wire.DecodeExecResult(item)
	if err != nil || r.Type != 505 || !wire.IsExecResult(item) || r.RawMsg != "" {
		return bad
	}
	if raw, ok := fields["epoch"]; ok {
		var epoch int64
		if json.Unmarshal(raw, &epoch) != nil || epoch < 0 {
			return bad
		}
	}
	if r.MetaJSON != "" {
		d := json.NewDecoder(bytes.NewBufferString(r.MetaJSON))
		if retentionUniqueJSON(d) != nil {
			return bad
		}
		if _, err := d.Token(); err != io.EOF {
			return bad
		}
		var meta map[string]json.RawMessage
		if json.Unmarshal([]byte(r.MetaJSON), &meta) != nil || meta == nil {
			return bad
		}
		for k, v := range meta {
			switch k {
			case "dispatchId":
				var id string
				if json.Unmarshal(v, &id) != nil || id != commandID {
					return bad
				}
			case "deviceDryRun":
				var b bool
				if bytes.Equal(v, []byte("null")) || json.Unmarshal(v, &b) != nil {
					return bad
				}
			case "skipped":
				var s string
				if json.Unmarshal(v, &s) != nil || s != "expired" {
					return bad
				}
			default:
				return bad
			}
		}
	}
	return nil
}
