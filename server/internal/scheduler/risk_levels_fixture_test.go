package scheduler

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

// TestRiskLevelsFixtureParity（2026-11-26）：FR-53 分级的唯一事实源是
// protocol/fixtures/risk-levels.json——服务端 ClassifyRisk 必须与之逐型一致；Android 端
// （core:task-engine RiskLevels.of 与各执行器自报级别）用同一夹具各写一个对照测试。
// 任一端单独改表都会让两端的测试同时变红，直到夹具被有意更新（服务端先改，夹具随后）。
func TestRiskLevelsFixtureParity(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join("..", "..", "..", "protocol", "fixtures", "risk-levels.json"))
	if err != nil {
		t.Fatalf("read fixture: %v", err)
	}
	var rawLevels map[string]json.RawMessage
	if err := json.Unmarshal(raw, &rawLevels); err != nil {
		t.Fatalf("parse fixture: %v", err)
	}
	seen := map[int]string{}
	for level, rawTypes := range rawLevels {
		if level == "_comment" {
			continue // 说明字段，非分级数据
		}
		if level != RiskL0 && level != RiskL1 && level != RiskL2 {
			t.Fatalf("未知风险级 %q", level)
		}
		var types []int
		if err := json.Unmarshal(rawTypes, &types); err != nil {
			t.Fatalf("parse %s: %v", level, err)
		}
		for _, typ := range types {
			if prev, dup := seen[typ]; dup {
				t.Fatalf("type=%d 在夹具里出现两次(%s/%s)", typ, prev, level)
			}
			seen[typ] = level
		}
	}
	if len(seen) == 0 {
		t.Fatal("夹具为空")
	}
	// 夹具必须恰好覆盖「已登记类型全集」(分级表 ∪ plannedActionNames)，不多不少。
	registered := map[int]bool{}
	for typ := range plannedActionNames {
		registered[typ] = true
	}
	for typ := range riskClassByType {
		registered[typ] = true
	}
	for typ := range registered {
		if _, ok := seen[typ]; !ok {
			t.Errorf("已登记类型 %d 不在夹具中(请有意更新夹具)", typ)
		}
	}
	for typ, level := range seen {
		if !registered[typ] {
			t.Errorf("夹具含未登记类型 %d(服务端会判未登记 L2,与夹具 %s 不符)", typ, level)
		}
		if got := ClassifyRisk(typ); got != level {
			t.Errorf("ClassifyRisk(%d)=%s, 夹具=%s", typ, got, level)
		}
	}
	// 未登记类型 fail-closed：固定抽样，防止「未登记→L2」被悄悄放宽。
	for _, typ := range []int{999, 305, 235, 243, 215, 216, 217, 231, 232} {
		if _, ok := registered[typ]; ok {
			continue
		}
		if got := ClassifyRisk(typ); got != RiskL2 {
			t.Errorf("未登记类型 %d 必须 L2 fail-closed, got %s", typ, got)
		}
	}
}
