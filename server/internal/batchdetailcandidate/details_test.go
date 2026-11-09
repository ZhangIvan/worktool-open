package batchdetailcandidate

import (
	"cn.worktool.open/server/internal/wire"
	"encoding/json"
	"os"
	"strings"
	"testing"
)

func fixture() Detail {
	return Detail{1, 238, 2, 2, "COMPLETE", []Cell{{0, 0, "LOCAL_COMPLETED", 0}, {0, 1, "LOCAL_FAILED", 201001}, {1, 0, "NOT_ATTEMPTED", 201002}, {1, 1, "UNKNOWN", 0}}}
}
func encoded(v Detail) []byte { b, _ := json.Marshal(v); return b }
func TestAcceptAndPresentation(t *testing.T) {
	v := Present(encoded(fixture()), 238, 2, 2, 201001)
	if v.LegacyCode != 201001 || v.DetailStatus != "ACCEPTED" || len(v.Rows) != 4 || !strings.Contains(v.Rows[0], "delivery unverified") {
		t.Fatal(v)
	}
}
func TestRejectAtomicAndPreserveLegacy(t *testing.T) {
	for _, mutate := range []func(*Detail){func(d *Detail) { d.Cells = d.Cells[:3] }, func(d *Detail) { d.Cells[3] = d.Cells[0] }, func(d *Detail) { d.Cells[0].UnitIndex = -1 }, func(d *Detail) { d.Cells[0].State = "DELIVERED" }, func(d *Detail) { d.Cells[0].ErrorCode = 1 }, func(d *Detail) { d.Cells[1].ErrorCode = 0 }, func(d *Detail) { d.Coverage = "TRUNCATED" }, func(d *Detail) { d.TargetCount = 257 }, func(d *Detail) { d.CommandType = 229 }} {
		d := fixture()
		mutate(&d)
		v := Present(encoded(d), 238, 2, 2, 201001)
		if v.DetailStatus != "REJECTED" || v.LegacyCode != 201001 || len(v.Rows) != 0 {
			t.Fatal(v)
		}
	}
}
func TestMissingUnknownVersionAndMalformed(t *testing.T) {
	d := fixture()
	d.Version = 2
	for _, tc := range []struct {
		raw    []byte
		status string
	}{{nil, "ABSENT"}, {encoded(d), "UNSUPPORTED"}, {[]byte("{"), "REJECTED"}, {[]byte("null"), "REJECTED"}, {[]byte(strings.Repeat(" ", MaxBytes+1)), "REJECTED"}, {[]byte(strings.Replace(string(encoded(fixture())), `"version":1`, `"version":1,"version":1`, 1)), "REJECTED"}, {[]byte(strings.Replace(string(encoded(fixture())), `"errorCode":0`, `"errorCode":null`, 1)), "REJECTED"}, {[]byte(strings.Replace(string(encoded(fixture())), `"state":"UNKNOWN"`, `"state":"UNKNOWN","reason":"private"`, 1)), "REJECTED"}, {append(encoded(fixture()), []byte("{}")...), "REJECTED"}} {
		v := Present(tc.raw, 238, 2, 2, 0)
		if v.DetailStatus != tc.status || v.LegacyCode != 0 || len(v.Rows) != 0 {
			t.Fatal(tc.status, v)
		}
	}
}
func TestOldConsumerIgnoresOptionalDetail(t *testing.T) {
	raw := []byte(`{"errorCode":201001,"rawMsg":"original action payload","terminalDetails":` + string(encoded(fixture())) + `}`)
	var old wire.ExecResult
	if json.Unmarshal(raw, &old) != nil || old.ErrorCode != 201001 || old.RawMsg != "original action payload" {
		t.Fatal(old)
	}
}
func TestExpectedNormalizedDimensionsRequired(t *testing.T) {
	if _, s := Accept(encoded(fixture()), 238, 2, 3); s != "REJECTED" {
		t.Fatal(s)
	}
	d := fixture()
	d.CommandType = 229
	if _, s := Accept(encoded(d), 229, 2, 2); s != "ACCEPTED" {
		t.Fatal(s)
	}
}

func TestSharedAndroidMapperFixture(t *testing.T) {
	raw, err := os.ReadFile("../../../android/feature/executor/src/test/resources/terminal-details-v1.json")
	if err != nil {
		t.Fatal(err)
	}
	v, status := Accept(raw, 238, 2, 2)
	if status != "ACCEPTED" || string(encoded(*v)) != string(encoded(fixture())) {
		t.Fatal(status, v)
	}
}

func TestStrictNumericAndEmptyValues(t *testing.T) {
	base := string(encoded(fixture()))
	for _, pair := range [][2]string{
		{`"errorCode":0`, `"errorCode":2147483648`}, {`"errorCode":0`, `"errorCode":-1`}, {`"errorCode":0`, `"errorCode":0.5`},
		{`"targetIndex":0`, `"targetIndex":0.5`}, {`"targetCount":2`, `"targetCount":2.0`}, {`"unitCount":2`, `"unitCount":null`},
	} {
		if _, s := Accept([]byte(strings.Replace(base, pair[0], pair[1], 1)), 238, 2, 2); s != "REJECTED" {
			t.Fatal(pair, s)
		}
	}
	for _, cells := range []string{"null", "[]"} {
		var raw map[string]json.RawMessage
		json.Unmarshal([]byte(base), &raw)
		raw["cells"] = json.RawMessage(cells)
		b, _ := json.Marshal(raw)
		if _, s := Accept(b, 238, 2, 2); s != "REJECTED" {
			t.Fatal(cells, s)
		}
	}
	for _, dimensions := range [][2]int{{0, 2}, {2, 0}, {int(^uint(0) >> 1), 2}, {2, int(^uint(0) >> 1)}, {257, 1}} {
		if _, s := Accept([]byte(base), 238, dimensions[0], dimensions[1]); s != "REJECTED" {
			t.Fatal(dimensions, s)
		}
	}
}
func TestFullBoundaryAndKnownCodesWithoutSuccessClaim(t *testing.T) {
	d := Detail{1, 229, 16, 16, "COMPLETE", nil}
	for i := 0; i < 256; i++ {
		d.Cells = append(d.Cells, Cell{i / 16, i % 16, "UNKNOWN", 2147483647})
	}
	if _, s := Accept(encoded(d), 229, 16, 16); s != "ACCEPTED" {
		t.Fatal(s)
	}
	d.Cells[0].State = "NOT_ATTEMPTED"
	v := Present(encoded(d), 229, 16, 16, 201001)
	if len(v.Rows) != 256 || v.LegacyCode != 201001 || !strings.Contains(v.Rows[0], "Not attempted") || !strings.Contains(v.Rows[1], "Unknown") {
		t.Fatal(v)
	}
}
