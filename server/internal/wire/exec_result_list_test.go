package wire

import (
	"encoding/json"
	"fmt"
	"reflect"
	"strings"
	"testing"
)

// Pure JSON tests: no envelope, session, authentication, canonicalization,
// network, database, or fixture helpers are invoked.
func TestDecodeExecResultListElements(t *testing.T) {
	const wantError = "wire/envelope: result target list must contain only strings"
	badValues := []struct{ name, raw string }{
		{"null_element", `[null]`},
		{"trailing_null", `["synthetic",null]`},
		{"leading_null", `[null,"synthetic"]`},
		{"number_element", `[0]`},
		{"boolean_element", `[false]`},
		{"object_element", `[{"synthetic-private-element":1}]`},
		{"array_element", `[[]]`},
		{"mixed_element", `["synthetic-private-element",{}]`},
		{"string_shape", `"synthetic-private-element"`},
		{"object_shape", `{"synthetic-private-element":true}`},
		{"number_shape", `0`},
		{"boolean_shape", `false`},
	}
	for _, field := range []string{"successList", "failList"} {
		keys := []struct{ name, raw string }{
			{"canonical", `"` + field + `"`},
			{"upper", `"` + strings.ToUpper(field) + `"`},
			{"title", `"` + strings.ToUpper(field[:1]) + field[1:] + `"`},
			{"escaped", fmt.Sprintf(`"\u%04x%s"`, field[0], field[1:])},
			{"unicode_fold", `"` + strings.ReplaceAll(field, "s", "ſ") + `"`},
		}
		check := func(t *testing.T, fields string) {
			t.Helper()
			raw := `{"type":502,"errorCode":0,"rawMsg":"synthetic-private-raw","metaJson":"synthetic-private-meta",` + fields + `}`
			result, err := DecodeExecResult(json.RawMessage(raw))
			if err == nil {
				t.Fatal("invalid result list was accepted")
			}
			if result != nil {
				t.Fatal("invalid result returned a partial decoded value")
			}
			if err.Error() != wantError {
				t.Fatalf("error must be the fixed payload-free list error: %q", err.Error())
			}
		}
		for _, key := range keys {
			for _, bad := range badValues {
				t.Run(field+"/"+key.name+"/"+bad.name, func(t *testing.T) {
					check(t, key.raw+":"+bad.raw)
				})
			}
			for _, duplicate := range []struct{ name, fields string }{
				{"invalid_before_valid", key.raw + `:[null],"` + field + `":["synthetic"]`},
				{"invalid_before_null", key.raw + `:[null],"` + field + `":null`},
				{"valid_before_invalid", `"` + field + `":["synthetic"],` + key.raw + `:[null]`},
				{"null_before_invalid", `"` + field + `":null,` + key.raw + `:[null]`},
			} {
				t.Run(field+"/"+key.name+"/"+duplicate.name, func(t *testing.T) {
					check(t, duplicate.fields)
				})
			}
		}
	}
}

func TestDecodeExecResultListCompatibility(t *testing.T) {
	cases := []struct{ name, raw string }{
		{"minimal", `{"type":502,"errorCode":0}`},
		{"whole_null", `null`},
		{"internal_missing_type", `{"errorCode":0}`},
		{"internal_zero_type", `{"type":0,"errorCode":0}`},
		{"internal_null_type", `{"type":null,"errorCode":0}`},
		{"null_lists", `{"type":502,"errorCode":0,"successList":null,"failList":null}`},
		{"empty_lists", `{"type":502,"errorCode":0,"successList":[],"failList":[]}`},
		{"values_and_metadata", `{"type":502,"errorCode":201011,"errorReason":"synthetic reason","runTime":"2026-11-08 00:00:00","timeCost":17,"successList":[""," same ","same","same","合成😀"],"failList":["","失败","失败"],"rawMsg":"  [{\"type\":502,\"nameList\":[\"合成\",\"\u0000\"]}]\n  ","metaJson":"synthetic-private-meta","unknown":{"keptOutsideParser":true}}`},
		{"raw_string_not_json", `{"type":502,"errorCode":0,"rawMsg":"not JSON; preserved verbatim","successList":["synthetic"]}`},
		{"other_field_type_error", `{"type":502,"errorCode":0,"timeCost":"synthetic-invalid","successList":[]}`},
	}
	for _, field := range []string{"successList", "failList"} {
		for _, key := range []string{field, strings.ToUpper(field), strings.ReplaceAll(field, "s", "ſ")} {
			for _, pair := range []struct{ name, first, last string }{
				{"last_strings", `["earlier"]`, `["","final","final","合成😀"]`},
				{"last_empty", `["earlier"]`, `[]`},
				{"last_null", `["earlier"]`, `null`},
				{"null_then_strings", `null`, `["final"]`},
			} {
				cases = append(cases, struct{ name, raw string }{
					field + "/" + key + "/" + pair.name,
					`{"type":502,"errorCode":0,"` + field + `":` + pair.first + `,"` + key + `":` + pair.last + `}`,
				})
			}
		}
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var expected ExecResult
			oldErr := json.Unmarshal([]byte(tc.raw), &expected)
			got, err := DecodeExecResult(json.RawMessage(tc.raw))
			if oldErr != nil {
				if got != nil || err == nil || err.Error() != "wire/envelope: 结果载荷解析失败: "+oldErr.Error() {
					t.Fatal("unrelated decode-error behavior changed")
				}
				return
			}
			if err != nil || got == nil || !reflect.DeepEqual(expected, *got) {
				t.Fatal("legacy values, list shape, or metadata changed")
			}
		})
	}
}
