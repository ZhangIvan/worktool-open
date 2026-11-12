package api

// projectQueryPagination re-projects only the strictly validated queryPagination
// v1 block already whitelisted at outbox enqueue (scheduler pipeline). P2 分页
// 车道：502/507 成功回执的分页观察（partial 恒 true + 停止原因 + 观察页数）。
// 停止读取不等于完整名单；该字段绝不升级为完整性证明。无效/缺字段的旧行不回填。
func projectQueryPagination(commandType int, p map[string]any) map[string]any {
	if commandType != 502 && commandType != 507 {
		return nil
	}
	raw, ok := p["queryPagination"].(map[string]any)
	if !ok || p["type"] != "exec_result" {
		return nil
	}
	version, ok := raw["version"].(float64)
	if !ok || version != 1 {
		return nil
	}
	partial, ok := raw["partial"].(bool)
	if !ok || partial != true {
		return nil
	}
	stopReason, ok := raw["stopReason"].(string)
	if !ok || !openAPIQueryPaginationStopReasons[stopReason] {
		return nil
	}
	pages, ok := raw["observedPages"].(float64)
	if !ok || pages != float64(int(pages)) || pages < 0 || pages > 10000 {
		return nil
	}
	return map[string]any{
		"version":       1,
		"partial":       true,
		"stopReason":    stopReason,
		"observedPages": int(pages),
	}
}

var openAPIQueryPaginationStopReasons = map[string]bool{
	"NOT_REACHED":           true,
	"EMPTY_REGION":          true,
	"SCROLL_REJECTED":       true,
	"NO_SCROLL_PROGRESS":    true,
	"REPEATED_PAGE":         true,
	"PAGE_BUDGET_EXHAUSTED": true,
}
