// T3.9 管理面 token scope/expiry 锁测（docs/17 §3.6 M1+M2）：过期 401 统一口径
// + api_token_expired 惰性审计；签发扩展（scope 拒铸 admin/approver、有效期
// 上限与落库）。
package admin

import (
	"context"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"testing"
	"time"

	sqlitestore "cn.worktool.open/server/internal/store/sqlite"
)

// TestAPITokenExpiredRejected401 M2：注入过去 expires_ms 的令牌 → 管理面 401
// INVALID_TOKEN（message 注明已过期，不新增可探测分类码）+ api_token_expired
// 审计（惰性：首次因过期拒用）。
func TestAPITokenExpiredRejected401(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	// 直接注入一枚过期 admin scope 令牌（原始值已知，仅存 hash 纪律保持）。
	raw := "expired-token-raw-value-0000000000000000"
	expiredMs := (*f.now).Add(-time.Hour).UnixMilli()
	if err := f.db.InsertAPITokenScoped(ctx, sha256HexForTest(raw), "admin", "default",
		sqlitestore.TokenScopeAdmin, expiredMs, f.now.UTC()); err != nil {
		t.Fatal(err)
	}
	st, out := f.callTok(t, http.MethodGet, "/api/v1/admin/devices", "", raw)
	if st != http.StatusUnauthorized {
		t.Fatalf("过期令牌须 401: %d %v", st, out)
	}
	if out["error"] != "INVALID_TOKEN" {
		t.Fatalf("统一不分类口径（INVALID_TOKEN）: %v", out["error"])
	}
	if msg, _ := out["message"].(string); !strings.Contains(msg, "已过期") {
		t.Fatalf("message 须注明已过期: %q", msg)
	}
	rows, err := f.db.QueryDump(ctx, `SELECT kind, subject FROM audit_log WHERE kind='api_token_expired'`)
	if err != nil || len(rows) != 1 {
		t.Fatalf("api_token_expired 惰性审计须落一行: %v %v", rows, err)
	}
	// 再次过期使用：仍 401；审计不重复刷（首次登记语义——last_used 未推进）。
	st, _ = f.callTok(t, http.MethodGet, "/api/v1/admin/devices", "", raw)
	if st != http.StatusUnauthorized {
		t.Fatal(st)
	}
	rows, err = f.db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE kind='api_token_expired'`)
	if err != nil || rows[0][0] != "1" {
		t.Fatalf("同一过期令牌审计不应重复刷屏: %v %v", rows, err)
	}
	// 未过期令牌照常放行（对照）。
	st, _ = f.call(t, http.MethodGet, "/api/v1/admin/devices", "", true)
	if st != http.StatusOK {
		t.Fatalf("有效令牌须放行: %d", st)
	}
}

// TestIssueTokenWithScopeAndExpiry M2：签发 body 加 {scope?, expiresInMs?}——
// robot 面拒铸 admin/approver scope（沿用保留名测试口径 403）；readonly 可签
// （面=M3 卡，fail-closed）；有效期封顶 180d；落库断言。
func TestIssueTokenWithScopeAndExpiry(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	const path = "/api/v1/admin/robots/bot-scope-1/openapi-tokens"

	// 互铸 admin/approver → 403（P0-3 分持：只走启动打印通道）。
	for _, scope := range []string{"admin", "approver"} {
		st, out := f.call(t, http.MethodPost, path, `{"scope":"`+scope+`"}`, true)
		if st != http.StatusForbidden || !strings.Contains(fmt.Sprint(out), "SCOPE_FORBIDDEN") {
			t.Fatalf("scope=%s 须 403 SCOPE_FORBIDDEN: %d %v", scope, st, out)
		}
	}
	// 非法 scope → 400；超限有效期 → 400。
	if st, _ := f.call(t, http.MethodPost, path, `{"scope":"superuser"}`, true); st != http.StatusBadRequest {
		t.Fatalf("未知 scope 须 400: %d", st)
	}
	if st, _ := f.call(t, http.MethodPost, path,
		`{"expiresInMs":`+strconv.FormatInt(openapiTokenExpiryCapMs+1, 10)+`}`, true); st != http.StatusBadRequest {
		t.Fatalf("超 180d 须 400: %d", st)
	}

	// robot scope + 有效期：签发成功，落库断言（scope 列 + expires_ms）。
	st, out := f.call(t, http.MethodPost, path, `{"scope":"robot","expiresInMs":3600000}`, true)
	if st != http.StatusCreated {
		t.Fatalf("robot scope 签发失败: %d %v", st, out)
	}
	raw, _ := out["token"].(string)
	if raw == "" || out["scope"] != "robot" {
		t.Fatalf("响应须回原始值一次+scope: %v", out)
	}
	tok, ok, err := f.db.GetAPIToken(ctx, sha256HexForTest(raw))
	if err != nil || !ok {
		t.Fatalf("落库缺失: %v %v", ok, err)
	}
	if tok.Scope != "robot" || !tok.ExpiresMs.Valid {
		t.Fatalf("scope/expires 落库: %+v", tok)
	}
	wantExp := (*f.now).Add(time.Hour).UnixMilli()
	if tok.ExpiresMs.Int64 != wantExp {
		t.Fatalf("expires_ms=%d want %d", tok.ExpiresMs.Int64, wantExp)
	}

	// readonly 可签（兼容面拒用=双面行走防护，api 包另测）；管理面本面亦拒
	//（readonly 面=M3 卡 fail-closed）。
	st, out = f.call(t, http.MethodPost, path, `{"scope":"readonly"}`, true)
	if st != http.StatusCreated {
		t.Fatalf("readonly 签发失败: %d %v", st, out)
	}
	roRaw, _ := out["token"].(string)
	if st, _ = f.callTok(t, http.MethodGet, "/api/v1/admin/devices", "", roRaw); st != http.StatusUnauthorized {
		t.Fatalf("readonly 令牌管理面写外端点须 401（readonly 面=M3 卡）: %d", st)
	}

	// 缺省 body：现状兼容（scope=robot、不过期）。
	st, out = f.call(t, http.MethodPost, path, `{}`, true)
	if st != http.StatusCreated {
		t.Fatalf("缺省签发失败: %d", st)
	}
	defRaw, _ := out["token"].(string)
	defTok, _, _ := f.db.GetAPIToken(ctx, sha256HexForTest(defRaw))
	if defTok.Scope != "robot" || defTok.ExpiresMs.Valid {
		t.Fatalf("缺省须 robot+不过期: %+v", defTok)
	}

	// 启动打印通道令牌照常（admin/approver 显式落对应 scope 列）。
	if tok, _, _ := f.db.GetAPIToken(ctx, sha256HexForTest(f.token)); tok.EffectiveScope() != "admin" {
		t.Fatalf("IssueAdminToken 须落 admin scope 列: %+v", tok)
	}
	if tok, _, _ := f.db.GetAPIToken(ctx, sha256HexForTest(f.approverToken)); tok.EffectiveScope() != "approver" {
		t.Fatalf("IssueApproverToken 须落 approver scope 列: %+v", tok)
	}

	// 令牌列表投影带显式 scope 列与过期（additive）。
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/tokens", "", true)
	if st != http.StatusOK {
		t.Fatal(st)
	}
	found := false
	for _, rowRaw := range out["tokens"].([]any) {
		item := rowRaw.(map[string]any)
		if item["hashPrefix8"] == tok.TokenHash[:8] {
			found = true
			if item["tokenScope"] != "robot" || item["expiresMs"] == nil {
				t.Fatalf("tokens 投影须带 tokenScope/expiresMs: %v", item)
			}
		}
	}
	if !found {
		t.Fatal("tokens 列表缺新签发行")
	}
}
