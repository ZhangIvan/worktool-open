package batchdetailcandidate

import (
	"context"
	"database/sql"
	"encoding/json"
	"strings"

	"cn.worktool.open/server/internal/store/sqlite"
)

// ReceiptContext is a CALLER PRECONDITION, not an authentication mechanism.
// Only an independently authenticated, explicit-ID receipt owner may construct it.
// No production adapter currently does so. Never populate it from raw metadata.
// TerminalState is the existing aggregate decision for THIS receipt, not a cell state.
type ReceiptContext struct {
	Verified      bool
	DeviceID      string
	CommandID     string
	CommandType   int
	TerminalState string
}

type BindingOptions struct{ Enabled bool }

// BoundDetail is local claimed evidence only. It is neither persisted nor delivered.
type BoundDetail struct {
	CommandID string
	DeviceID  string
	Detail    *Detail
}

// BindTx is an unwired, read-only candidate. tx must belong to the same result
// transaction/snapshot whose owner supplied rc. A returned value must NOT be
// retained for a later transaction. This function does not lock, commit, mutate
// aggregate/retry state, authenticate a receipt, or establish replay protection.
// explicitID must be the original explicit envelope commandId, NEVER a fallback.
func (o BindingOptions) BindTx(ctx context.Context, db *sqlite.DB, tx *sql.Tx, rc ReceiptContext, explicitID string, raw []byte, legacyCode int) (*BoundDetail, string) {
	if !o.Enabled {
		return nil, "DISABLED"
	}
	if len(raw) == 0 {
		return nil, "ABSENT"
	}
	if !rc.Verified || rc.DeviceID == "" || strings.HasPrefix(rc.DeviceID, "v1:") || explicitID == "" || explicitID != rc.CommandID || db == nil || tx == nil {
		return nil, "REJECTED"
	}
	terminal := "failed"
	if legacyCode == 0 {
		terminal = "succeeded"
	}
	if legacyCode < 0 || rc.TerminalState != terminal {
		return nil, "REJECTED"
	}
	cmd, found, err := db.GetCommandForUpdate(ctx, tx, explicitID)
	if err != nil || !found || cmd.CommandID != explicitID || cmd.Target != rc.DeviceID || cmd.CommandType != rc.CommandType || cmd.DryRun {
		return nil, "REJECTED"
	}
	switch cmd.State {
	case "dispatched", "acked", "running", "execution_unknown":
	default:
		return nil, "REJECTED"
	}
	// Existing terminal rows/replays require a separate event/attempt retention
	// contract; this candidate cannot attach new detail to such a row.
	if (cmd.TerminalAt.Valid || cmd.TerminalState.Valid) && (cmd.State != "execution_unknown" || !cmd.TerminalState.Valid || cmd.TerminalState.String != "execution_unknown") {
		return nil, "REJECTED"
	}
	targets, units, ok := normalizedDimensions([]byte(cmd.Payload), cmd.CommandType)
	if !ok {
		return nil, "REJECTED"
	}
	detail, status := Accept(raw, cmd.CommandType, targets, units)
	if detail == nil {
		return nil, status
	}
	return &BoundDetail{CommandID: cmd.CommandID, DeviceID: cmd.Target, Detail: detail}, status
}

// kotlinBlank mirrors Kotlin/JVM Char.isWhitespace (Java isWhitespace OR
// isSpaceChar), including NBSP and excluding U+0085. No trimming/deduplication.
func kotlinBlank(s string) bool {
	for _, r := range s {
		if !(r >= 9 && r <= 13 || r >= 0x1c && r <= 0x20 || r == 0xa0 || r == 0x1680 || r >= 0x2000 && r <= 0x200a || r == 0x2028 || r == 0x2029 || r == 0x202f || r == 0x205f || r == 0x3000) {
			return false
		}
	}
	return true
}
func jsonString(raw json.RawMessage) (string, bool) {
	if len(raw) == 0 || raw[0] != '"' {
		return "", false
	}
	var s string
	err := json.Unmarshal(raw, &s)
	return s, err == nil
}
func stringCount(raw json.RawMessage, nonblank bool) int {
	var a []json.RawMessage
	if json.Unmarshal(raw, &a) != nil {
		return 0
	}
	n := 0
	for _, v := range a {
		if s, ok := jsonString(v); ok && (!nonblank || !kotlinBlank(s)) {
			n++
		}
	}
	return n
}

// uniqueMap rejects ambiguous object keys rather than mimicking a decoder's
// last-key-wins behavior. Known command payloads may have unrelated fields.
func uniqueMap(raw []byte) (map[string]json.RawMessage, bool) {
	var m map[string]json.RawMessage
	if json.Unmarshal(raw, &m) != nil || m == nil {
		return nil, false
	}
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	return object(raw, keys...)
}

// Counts match IntentNormalizer.normalizeSendBatch/normalizeSendBatchText,
// stringListExtra, outboundMessages. Targets include blank/duplicate strings;
// nonstrings are removed. 229 retains messages with nonblank content OR URL.
// 238 parses the nested JSON string and retains >=2 nonblank string units.
// The payload is read only from the stored command; never from the receipt.
func normalizedDimensions(payload []byte, typ int) (int, int, bool) {
	if len(payload) > 1<<20 {
		return 0, 0, false
	}
	m, ok := uniqueMap(payload)
	if !ok {
		return 0, 0, false
	}
	var storedType int
	if json.Unmarshal(m["type"], &storedType) != nil || storedType != typ {
		return 0, 0, false
	}
	targets, units := 0, 0
	switch typ {
	case 229:
		targets = stringCount(m["nameList"], false)
		var a []json.RawMessage
		if json.Unmarshal(m["weworkMessageList"], &a) != nil {
			return 0, 0, false
		}
		for _, v := range a {
			if len(v) == 0 || v[0] != '{' {
				continue
			}
			item, valid := uniqueMap(v)
			if !valid {
				return 0, 0, false
			}
			content, _ := jsonString(item["receivedContent"])
			url, _ := jsonString(item["fileUrl"])
			if !kotlinBlank(content) || !kotlinBlank(url) {
				units++
			}
		}
	case 238:
		targets = stringCount(m["titleList"], false)
		s, valid := jsonString(m["receivedContent"])
		if !valid {
			return 0, 0, false
		}
		units = stringCount([]byte(s), true)
		if units < 2 {
			return 0, 0, false
		}
	default:
		return 0, 0, false
	}
	return targets, units, targets > 0 && targets <= MaxCells && units > 0 && units <= MaxCells && targets*units <= MaxCells
}
