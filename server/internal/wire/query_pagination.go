package wire

import (
	"encoding/json"
	"io"
	"strings"
)

// QueryPaginationClaim is the strictly bounded, versioned pagination observation
// a successful 502/507 receipt may declare in metaJson (spec §4.3 queryPagination v1).
// It is a device observation of why list reading stopped, never proof that the
// complete list was collected: stopping is not completeness.
type QueryPaginationClaim struct {
	Version        int
	Partial        bool
	StopReason     string
	ObservedPages  int
	hasStopReason  bool
	hasObserved    bool
}

// Pagination stop reasons are a frozen wire enum; unknown values are invalid,
// not silently remapped (the device and server must agree on the vocabulary).
var queryPaginationStopReasons = map[string]bool{
	"NOT_REACHED":           true,
	"EMPTY_REGION":          true,
	"SCROLL_REJECTED":       true,
	"NO_SCROLL_PROGRESS":    true,
	"REPEATED_PAGE":         true,
	"PAGE_BUDGET_EXHAUSTED": true,
}

const queryPaginationMaxObservedPages = 10000

// HasQueryPagination reports whether the claim was present (valid or not).
// A successful paginated-list receipt MUST declare partial=true; a false or
// missing value never grants completeness. Absent metadata (older devices)
// returns a nil claim without error and changes no result semantics.
func (r *ExecResult) QueryPaginationClaim() (claim *QueryPaginationClaim, present bool, err error) {
	if r == nil || (r.Type != 502 && r.Type != 507) || r.ErrorCode != 0 || len(r.MetaJSON) == 0 || len(r.MetaJSON) > 64*1024 {
		return nil, false, nil
	}
	d := json.NewDecoder(strings.NewReader(r.MetaJSON))
	start, e := d.Token()
	if e != nil || start != json.Delim('{') {
		// Malformed metadata that still mentions the field is surfaced as an
		// invalid claim (audit path), not silently treated as absent.
		if strings.Contains(r.MetaJSON, "queryPagination") {
			return nil, true, errorString("invalid result metadata")
		}
		return nil, false, nil
	}
	var rawPagination json.RawMessage
	seen := map[string]bool{}
	outerValid := true
	for d.More() {
		key, e := d.Token()
		if e != nil {
			outerValid = false
			break
		}
		name, ok := key.(string)
		if !ok || seen[name] {
			outerValid = false
			break
		}
		seen[name] = true
		var raw json.RawMessage
		if d.Decode(&raw) != nil {
			outerValid = false
			break
		}
		if name == "queryPagination" {
			rawPagination = raw
		}
	}
	if outerValid {
		if end, e := d.Token(); e != nil || end != json.Delim('}') {
			outerValid = false
		} else {
			var trailing any
			if d.Decode(&trailing) != io.EOF {
				outerValid = false
			}
		}
	}
	if !outerValid {
		if strings.Contains(r.MetaJSON, "queryPagination") {
			return nil, true, errorString("invalid result metadata")
		}
		return nil, false, nil
	}
	if rawPagination == nil {
		return nil, false, nil
	}
	// Strict object shape with duplicate-key rejection, mirroring the local-send
	// evidence discipline: only the four frozen fields, exact types.
	pd := json.NewDecoder(strings.NewReader(string(rawPagination)))
	pstart, e := pd.Token()
	if e != nil || pstart != json.Delim('{') {
		return nil, true, errorString("queryPagination must be an object")
	}
	c := &QueryPaginationClaim{}
	pseen := map[string]bool{}
	for pd.More() {
		key, e := pd.Token()
		if e != nil {
			return nil, true, errorString("invalid queryPagination object")
		}
		name, ok := key.(string)
		if !ok || pseen[name] {
			return nil, true, errorString("duplicate queryPagination key")
		}
		pseen[name] = true
		var raw json.RawMessage
		if pd.Decode(&raw) != nil {
			return nil, true, errorString("invalid queryPagination value")
		}
		switch name {
		case "version":
			if json.Unmarshal(raw, &c.Version) != nil {
				return nil, true, errorString("invalid queryPagination version")
			}
		case "partial":
			if json.Unmarshal(raw, &c.Partial) != nil {
				return nil, true, errorString("invalid queryPagination partial")
			}
		case "stopReason":
			c.hasStopReason = true
			if json.Unmarshal(raw, &c.StopReason) != nil {
				return nil, true, errorString("invalid queryPagination stopReason")
			}
		case "observedPages":
			c.hasObserved = true
			var pages float64
			if json.Unmarshal(raw, &pages) != nil || pages != float64(int(pages)) {
				return nil, true, errorString("invalid queryPagination observedPages")
			}
			c.ObservedPages = int(pages)
		default:
			return nil, true, errorString("unsupported queryPagination field")
		}
	}
	pend, e := pd.Token()
	if e != nil || pend != json.Delim('}') {
		return nil, true, errorString("invalid queryPagination object")
	}
	var ptrailing any
	if pd.Decode(&ptrailing) != io.EOF {
		return nil, true, errorString("trailing queryPagination data")
	}
	if c.Version != 1 || !c.Partial || !c.hasStopReason || !c.hasObserved || !queryPaginationStopReasons[c.StopReason] || c.ObservedPages < 0 || c.ObservedPages > queryPaginationMaxObservedPages {
		return nil, true, errorString("invalid queryPagination claim")
	}
	return c, true, nil
}

type errorString string

func (e errorString) Error() string { return string(e) }

// Map projects only the four frozen fields; nothing else crosses to consumers.
func (c *QueryPaginationClaim) Map() map[string]any {
	return map[string]any{
		"version":       1,
		"partial":       true,
		"stopReason":    c.StopReason,
		"observedPages": c.ObservedPages,
	}
}
