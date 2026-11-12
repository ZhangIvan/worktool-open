package sqlite

import (
	"os"
	"testing"

	"cn.worktool.open/server/internal/repo"
)

// TestCaptureScopeFixtureContract（2026-11-12 W2-1/EX-15 capture_scope_v1 冻结面，
// spec §5.7.4 / schema capture-scope.schema.json）：协议正反例夹具与生产解析器
// [ParseCaptureScopeRequest] 判据一致——正例 nonce 严格解出（唯一 JSON/无未知字段/
// ≤512 字节全过），反例（nonce 大写 hex）必须被拒。schema 形状另由 python e2e
// （jsonschema 独立第三方）与 Kotlin 夹具清单三方锁定，本测试锁「夹具=Go 生产判据」。
func TestCaptureScopeFixtureContract(t *testing.T) {
	posPath, err := repo.ProtocolPath("fixtures/capture-scope.request.valid.json")
	if err != nil {
		t.Fatalf("定位正例夹具失败: %v", err)
	}
	pos, err := os.ReadFile(posPath)
	if err != nil {
		t.Fatalf("读正例夹具失败: %v", err)
	}
	nonce, err := ParseCaptureScopeRequest(pos)
	if err != nil {
		t.Fatalf("正例夹具必须通过 ParseCaptureScopeRequest: %v", err)
	}
	// 与应答夹具同 nonce（回显关联键，spec §5.7.4）。
	if nonce != "5c1f9a7b3e2d4c6f8a0b2d4e6f8a0c2e" {
		t.Fatalf("正例 nonce 解出 %q != 夹具期望值", nonce)
	}

	negPath, err := repo.ProtocolPath("fixtures/negative/capture-scope.request.bad-nonce.json")
	if err != nil {
		t.Fatalf("定位反例夹具失败: %v", err)
	}
	neg, err := os.ReadFile(negPath)
	if err != nil {
		t.Fatalf("读反例夹具失败: %v", err)
	}
	if _, err := ParseCaptureScopeRequest(neg); err == nil {
		t.Fatal("反例夹具（nonce 大写 hex）必须被 ParseCaptureScopeRequest 拒绝")
	}
}
