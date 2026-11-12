package wire

import "testing"

// P2 分页车道：queryPagination v1 严格形状（spec §4.3）。partial 恒 true、
// 停止原因限冻结枚举、观察页数有界；absent ≠ invalid（旧端兼容）。
func TestQueryPaginationClaimMatrix(t *testing.T) {
	valid := `{"dispatchId":"q","queryPagination":{"version":1,"partial":true,"stopReason":"NO_SCROLL_PROGRESS","observedPages":2}}`
	cases := []struct {
		name    string
		typ     int
		code    int
		meta    string
		present bool
		valid   bool
	}{
		{"valid 502", 502, 0, valid, true, true},
		{"valid 507", 507, 0, valid, true, true},
		{"absent metadata", 502, 0, `{"dispatchId":"q"}`, false, false},
		{"empty metadata", 502, 0, "", false, false},
		{"failure receipt ignored", 502, 201001, valid, false, false},
		{"non paginated type ignored", 503, 0, valid, false, false},
		{"partial false invalid", 502, 0, `{"queryPagination":{"version":1,"partial":false,"stopReason":"EMPTY_REGION","observedPages":1}}`, true, false},
		{"unknown stop reason invalid", 502, 0, `{"queryPagination":{"version":1,"partial":true,"stopReason":"INVENTED","observedPages":1}}`, true, false},
		{"wrong version invalid", 502, 0, `{"queryPagination":{"version":2,"partial":true,"stopReason":"EMPTY_REGION","observedPages":1}}`, true, false},
		{"negative pages invalid", 502, 0, `{"queryPagination":{"version":1,"partial":true,"stopReason":"EMPTY_REGION","observedPages":-1}}`, true, false},
		{"oversized pages invalid", 502, 0, `{"queryPagination":{"version":1,"partial":true,"stopReason":"EMPTY_REGION","observedPages":10001}}`, true, false},
		{"missing field invalid", 502, 0, `{"queryPagination":{"version":1,"partial":true,"stopReason":"EMPTY_REGION"}}`, true, false},
		{"extra field invalid", 502, 0, `{"queryPagination":{"version":1,"partial":true,"stopReason":"EMPTY_REGION","observedPages":1,"extra":1}}`, true, false},
		{"duplicate inner key invalid", 502, 0, `{"queryPagination":{"version":1,"partial":true,"stopReason":"EMPTY_REGION","stopReason":"EMPTY_REGION","observedPages":1}}`, true, false},
		{"duplicate outer key invalid", 502, 0, `{"queryPagination":{"version":1,"partial":true,"stopReason":"EMPTY_REGION","observedPages":1},"queryPagination":{"version":1,"partial":true,"stopReason":"EMPTY_REGION","observedPages":1}}`, true, false},
		{"non object invalid", 502, 0, `{"queryPagination":[1]}`, true, false},
		{"trailing outer data invalid", 502, 0, valid[:len(valid)-1] + `,"x":1}}`, true, false},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			r := &ExecResult{Type: c.typ, ErrorCode: c.code, MetaJSON: c.meta}
			claim, present, err := r.QueryPaginationClaim()
			if present != c.present {
				t.Fatalf("present=%v want %v (err=%v)", present, c.present, err)
			}
			if c.valid {
				if err != nil || claim == nil {
					t.Fatalf("expected valid claim: %v %v", claim, err)
				}
				if claim.Version != 1 || !claim.Partial || claim.StopReason != "NO_SCROLL_PROGRESS" || claim.ObservedPages != 2 {
					t.Fatalf("claim fields: %+v", claim)
				}
				m := claim.Map()
				if m["partial"] != true || m["stopReason"] != "NO_SCROLL_PROGRESS" || m["observedPages"] != 2 || m["version"] != 1 || len(m) != 4 {
					t.Fatalf("map projection must be the four frozen fields only: %v", m)
				}
			} else if c.present && err == nil {
				t.Fatalf("expected invalid claim error, got claim=%v", claim)
			}
		})
	}
}
