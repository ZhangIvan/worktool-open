// Copyright 2026 WorkTool-Open contributors (Apache-2.0, see root LICENSE).
package compat

import (
	"encoding/json"
	"testing"
)

// These tests call the actual prevalidator only. No HTTP, database or server.
func TestPrevalidate203RejectsMalformedCanonical(t *testing.T) {
	cases := []struct{ name, raw string }{
		{"missing", ""},
		{"null", "null"},
		{"string", `"room-a"`},
		{"number", `42`},
		{"boolean", `true`},
		{"object", `{}`},
		{"empty-array", `[]`},
		{"null-member", `[null]`},
		{"number-member", `[42]`},
		{"boolean-member", `[true]`},
		{"object-member", `[{}]`},
		{"array-member", `[[]]`},
		{"empty-string", `[""]`},
		{"whitespace", `[" \t\r\n"]`},
		{"unicode-whitespace", `["\u3000"]`},
		{"multiple-targets", `["room-a","room-b"]`},
		{"duplicate-targets", `["room-a","room-a"]`},
		{"mixed-number", `["room-a",42]`},
		{"mixed-null", `[null,"room-a"]`},
		{"mixed-blank", `[" ","room-a"]`},
		{"mixed-object", `["room-a",{}]`},
	}
	for _, tc := range cases {
		for _, withAlias := range []bool{false, true} {
			name := tc.name + "/without-alias"
			if withAlias {
				name = tc.name + "/with-alias"
			}
			t.Run(name, func(t *testing.T) {
				item := map[string]json.RawMessage{"receivedContent": json.RawMessage(`"notice"`)}
				if tc.raw != "" {
					item["titleList"] = json.RawMessage(tc.raw)
				}
				if withAlias {
					item["targetRoom"] = json.RawMessage(`"alias-room"`)
				}
				payload, err := json.Marshal(item)
				if err != nil {
					t.Fatal(err)
				}
				if err := ValidateRequired(203, string(payload)); err == nil {
					t.Errorf("malformed canonical accepted: %s", payload)
				}
				errs := validateRequiredAll(203, item)
				if len(errs) != 1 || errs[0].Field != "titleList" || errs[0].Code != codeUpstreamData {
					t.Errorf("want one titleList/101011 error, got %+v", errs)
				}
			})
		}
	}
}

func TestPrevalidate203AcceptsSingleNonblankCanonical(t *testing.T) {
	for _, payload := range []string{
		`{"titleList":["room-a"],"receivedContent":"notice"}`,
		`{"titleList":[" room-a "],"receivedContent":"notice"}`,
		`{"titleList":["room-a"],"targetRoom":"alias-room","receivedContent":"notice"}`,
		`{"titleList":["room-a"],"targetRoom":null,"receivedContent":"notice"}`,
	} {
		if err := ValidateRequired(203, payload); err != nil {
			t.Errorf("valid canonical rejected: %s: %v", payload, err)
		}
	}
}

func TestPrevalidate203PreservesAllFieldErrors(t *testing.T) {
	item := map[string]json.RawMessage{"titleList": json.RawMessage(`["room-a",42]`)}
	errs := validateRequiredAll(203, item)
	if len(errs) != 2 || errs[0].Field != "titleList" || errs[1].Field != "receivedContent" {
		t.Fatalf("want target and content errors, got %+v", errs)
	}
	for _, err := range errs {
		if err.Code != codeUpstreamData {
			t.Errorf("unexpected error code: %+v", err)
		}
	}
}

func TestPrevalidate203LeavesOtherArrayRulesUnchanged(t *testing.T) {
	for _, tc := range []struct {
		commandType int
		payload     string
	}{
		{206, `{"groupName":"group","selectList":["one",42]}`},
		{226, `{"titleList":["one","two"],"originalContent":"original"}`},
	} {
		if err := ValidateRequired(tc.commandType, tc.payload); err != nil {
			t.Errorf("unrelated command %d changed: %v", tc.commandType, err)
		}
	}
}
