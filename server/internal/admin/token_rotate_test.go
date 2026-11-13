// L5a（W4，M3-3 服务端）：token rotate 端点 + readonly 投影面锁测
// （docs/17 §3.4/§3.6 M3）：旧失效+新签同事务（故障注入无中间态）、rotated_from
// 链、按前缀定位（无匹配 404/多匹配 409/非 active 409）、P0-3 分持（admin/
// approver 目标 403）、readonly 面（GET 投影放行 / 管理面写操作 403
// READONLY_SCOPE / 白名单外 GET 维持 401 fail-closed）、Immutable 模式拒定制
// （Q9-F2 语义）与投影扩展（rotatedFrom/valid）。
package admin

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"testing"
	"time"

	sqlitestore "cn.worktool.open/server/internal/store/sqlite"
)

// issueRobotTokenForRotate 经管理面签发一枚 robot scope 令牌，返回原始值。
func issueRobotTokenForRotate(t *testing.T, f *fixture, robotID, body string) string {
	t.Helper()
	st, out := f.call(t, http.MethodPost, "/api/v1/admin/robots/"+robotID+"/openapi-tokens", body, true)
	if st != http.StatusCreated {
		t.Fatalf("签发应 201，got %d %v", st, out)
	}
	raw, _ := out["token"].(string)
	if raw == "" {
		t.Fatalf("签发响应缺 token：%v", out)
	}
	return raw
}

// TestRotateChainsRotatedFrom M3：轮换后旧行 revoked、新行 active 且
// rotated_from=旧 hash 前 8 位（链前驱）；响应回新原始值一次 + rotatedFrom 回显；
// api_token_rotated 审计含新旧前缀链。
func TestRotateChainsRotatedFrom(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	oldRaw := issueRobotTokenForRotate(t, f, "bot-rot-1", `{"tenant":"t-rot"}`)
	oldHash := sha256HexForTest(oldRaw)

	st, out := f.call(t, http.MethodPost, "/api/v1/admin/tokens/"+oldHash[:8]+"/rotate", "", true)
	if st != http.StatusOK {
		t.Fatalf("轮换应 200，got %d %v", st, out)
	}
	newRaw, _ := out["token"].(string)
	if newRaw == "" || newRaw == oldRaw {
		t.Fatalf("轮换响应须回新原始值：%v", out)
	}
	if out["rotatedFrom"] != oldHash[:8] {
		t.Fatalf("响应须回 rotatedFrom=旧前 8 位：%v", out["rotatedFrom"])
	}
	if out["scope"] != "robot" || out["tenant"] != "t-rot" || out["robotId"] != "bot-rot-1" {
		t.Fatalf("轮换须继承 scope/tenant/robotId：%v", out)
	}
	// 落库断言：旧行 revoked；新行 active 且 rotated_from 链前驱。
	oldTok, ok, err := f.db.GetAPIToken(ctx, oldHash)
	if err != nil || !ok || oldTok.Status != "revoked" {
		t.Fatalf("旧令牌须 revoked：%+v ok=%v err=%v", oldTok, ok, err)
	}
	newTok, ok, err := f.db.GetAPIToken(ctx, sha256HexForTest(newRaw))
	if err != nil || !ok || newTok.Status != "active" {
		t.Fatalf("新令牌须 active：%+v ok=%v err=%v", newTok, ok, err)
	}
	if newTok.RotatedFrom != oldHash[:8] {
		t.Fatalf("新行 rotated_from 须为旧 hash 前 8 位：%q", newTok.RotatedFrom)
	}
	if newTok.RobotID != "bot-rot-1" || newTok.Tenant != "t-rot" || newTok.EffectiveScope() != "robot" {
		t.Fatalf("新行须继承 robot/tenant/scope：%+v", newTok)
	}
	if newTok.ExpiresMs.Valid {
		t.Fatalf("缺省轮换不得带过期：%+v", newTok)
	}
	// 审计：api_token_rotated 含新旧前缀链。
	rows, err := f.db.QueryDump(ctx, `SELECT subject, detail FROM audit_log WHERE kind='api_token_rotated'`)
	if err != nil || len(rows) != 1 {
		t.Fatalf("api_token_rotated 审计须恰一行：%v %v", rows, err)
	}
	if rows[0][0] != oldHash[:8] || !strings.Contains(rows[0][1], newTok.TokenHash[:8]) {
		t.Fatalf("审计须含新旧前缀链：%v", rows)
	}
	// 旧原始值立即失效（轮换=即时切换，无双活宽限——docs/17 §3.7-4）。
	if st, _ := f.callTok(t, http.MethodGet, "/api/v1/admin/tokens", "", oldRaw); st != http.StatusUnauthorized {
		t.Fatalf("旧 robot 令牌入管理面本就 401（对照），got %d", st)
	}
}

// TestTokenRotateAtomic M3：故障注入（新行 INSERT 中止）→ 整事务回滚——旧令牌
// 仍 active、无新行残留（无中间态）；恢复后重试成功。
func TestTokenRotateAtomic(t *testing.T) {
	f := newMutationNoSocketFixture(t)
	// 签发一枚 robot 令牌（record 走 httptest mux，带管理员 Bearer）。
	w := f.record(http.MethodPost, "/api/v1/admin/robots/bot-atomic/openapi-tokens", "{}")
	if w.Code != http.StatusCreated {
		t.Fatalf("签发应 201，got %d %s", w.Code, w.Body)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(w.Body.String()), &out); err != nil {
		t.Fatal(err)
	}
	oldRaw, _ := out["token"].(string)
	oldHash := sha256Hex(oldRaw)
	// 故障注入：轮换新行（rotated_from 非空 = 轮换特征）INSERT 中止 → 整事务
	// 回滚（旧吊销与新签同事务，失败无中间态——docs/17 §3.4）。
	if _, e := f.db.Exec(context.Background(),
		`CREATE TRIGGER token_rotate_fault BEFORE INSERT ON api_tokens WHEN NEW.rotated_from!='' BEGIN SELECT RAISE(ABORT,'PRIVATE_SQL_FAILURE'); END`); e != nil {
		t.Fatal(e)
	}
	w = f.record(http.MethodPost, "/api/v1/admin/tokens/"+oldHash[:8]+"/rotate", "")
	if w.Code != http.StatusInternalServerError || !strings.Contains(w.Body.String(), `"error":"STORE"`) || strings.Contains(w.Body.String(), "PRIVATE_SQL_FAILURE") {
		t.Fatalf("故障轮换须 500 STORE（不泄原文），got %d %s", w.Code, w.Body)
	}
	// 无中间态：旧行仍 active、无轮换新行、无轮换审计。
	if got := mutationNoSocketCount(t, f, `SELECT status FROM api_tokens WHERE token_hash='`+oldHash+`'`); got != "active" {
		t.Fatalf("故障下旧行须保持 active，got %s", got)
	}
	if got := mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM api_tokens WHERE rotated_from!=''`); got != "0" {
		t.Fatalf("故障下不得残留轮换新行，got %s", got)
	}
	if got := mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM audit_log WHERE kind='api_token_rotated'`); got != "0" {
		t.Fatalf("故障下不得残留轮换审计，got %s", got)
	}
	if _, e := f.db.Exec(context.Background(), `DROP TRIGGER token_rotate_fault`); e != nil {
		t.Fatal(e)
	}
	w = f.record(http.MethodPost, "/api/v1/admin/tokens/"+oldHash[:8]+"/rotate", "")
	if w.Code != http.StatusOK {
		t.Fatalf("恢复后重试应 200，got %d %s", w.Code, w.Body)
	}
	if got := mutationNoSocketCount(t, f, `SELECT status FROM api_tokens WHERE token_hash='`+oldHash+`'`); got != "revoked" {
		t.Fatalf("重试后旧行须 revoked，got %s", got)
	}
	if got := mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM api_tokens WHERE rotated_from!=''`); got != "1" {
		t.Fatalf("重试后须恰一行新令牌，got %s", got)
	}
	if got := mutationNoSocketCount(t, f, `SELECT COUNT(*) FROM audit_log WHERE kind='api_token_rotated'`); got != "1" {
		t.Fatalf("重试后须恰一行轮换审计，got %s", got)
	}
}

// TestReadonlyScopeFace M3：readonly 令牌 GET /admin/tokens 放行（只读投影面）；
// 管理面任意写操作 → 403 READONLY_SCOPE（平级面统一写拒）；白名单外 GET 维持
// 401 fail-closed（docs/17 §3.7-1 冻结前口径）。
func TestReadonlyScopeFace(t *testing.T) {
	f := newFixture(t)
	roRaw := issueRobotTokenForRotate(t, f, "bot-ro-1", `{"scope":"readonly"}`)
	// readonly GET tokens 投影 → 200。
	st, out := f.callTok(t, http.MethodGet, "/api/v1/admin/tokens", "", roRaw)
	if st != http.StatusOK {
		t.Fatalf("readonly GET /admin/tokens 应 200，got %d %v", st, out)
	}
	if out["tokens"] == nil {
		t.Fatalf("readonly 投影须返回 tokens：%v", out)
	}
	// readonly 写管理面（rotate / 创建 cron）→ 403 READONLY_SCOPE。
	st, out = f.callTok(t, http.MethodPost, "/api/v1/admin/tokens/aaaaaaaa/rotate", "", roRaw)
	if st != http.StatusForbidden || out["error"] != "READONLY_SCOPE" {
		t.Fatalf("readonly 写须 403 READONLY_SCOPE，got %d %v", st, out)
	}
	st, out = f.callTok(t, http.MethodPost, "/api/v1/admin/cron-jobs", `{}`, roRaw)
	if st != http.StatusForbidden || out["error"] != "READONLY_SCOPE" {
		t.Fatalf("readonly 写须 403 READONLY_SCOPE，got %d %v", st, out)
	}
	// 白名单外 GET（/devices）维持 401（开放问题 1 冻结前 fail-closed）。
	if st, _ := f.callTok(t, http.MethodGet, "/api/v1/admin/devices", "", roRaw); st != http.StatusUnauthorized {
		t.Fatalf("白名单外 GET 维持 401，got %d", st)
	}
	// 对照：admin 令牌不受影响。
	if st, _ := f.call(t, http.MethodGet, "/api/v1/admin/tokens", "", true); st != http.StatusOK {
		t.Fatalf("admin GET tokens 应 200，got %d", st)
	}
}

// TestRotateValidationAndGuards：前缀定位与守护面（404/409/403/400）+
// Immutable 模式拒定制（Q9-F2）+ 投影扩展（rotatedFrom/valid）。
func TestRotateValidationAndGuards(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	// 非法前缀形态 → 400（须为 8..64 位小写 hex）。
	for _, bad := range []string{"short", "ZZZZZZZZZZZZZZZZ", "aaaa-bbbb", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"} {
		st, out := f.call(t, http.MethodPost, "/api/v1/admin/tokens/"+bad+"/rotate", "", true)
		if st != http.StatusBadRequest {
			t.Fatalf("非法前缀 %q 须 400，got %d %v", bad, st, out)
		}
	}
	// 无匹配 → 404。
	if st, _ := f.call(t, http.MethodPost, "/api/v1/admin/tokens/0000ffff/rotate", "", true); st != http.StatusNotFound {
		t.Fatalf("无匹配前缀须 404")
	}
	// 多匹配（同前缀双行）→ 409。
	now := f.now.UTC()
	if err := f.db.InsertAPITokenScoped(ctx, "aaaaaaaa1111111111111111111111111111111111111111111111111111111111", "bot-amb", "default", sqlitestore.TokenScopeRobot, 0, now); err != nil {
		t.Fatal(err)
	}
	if err := f.db.InsertAPITokenScoped(ctx, "aaaaaaaa2222222222222222222222222222222222222222222222222222222222", "bot-amb", "default", sqlitestore.TokenScopeRobot, 0, now); err != nil {
		t.Fatal(err)
	}
	if st, _ := f.call(t, http.MethodPost, "/api/v1/admin/tokens/aaaaaaaa/rotate", "", true); st != http.StatusConflict {
		t.Fatalf("歧义前缀须 409")
	}
	// P0-3 分持：admin/approver 目标令牌不可经本端点轮换（互铸面封死）→ 403。
	adminHash := sha256HexForTest(f.token)
	if st, out := f.call(t, http.MethodPost, "/api/v1/admin/tokens/"+adminHash[:8]+"/rotate", "", true); st != http.StatusForbidden {
		t.Fatalf("admin 令牌轮换须 403，got %d %v", st, out)
	}
	// 非 active（已轮换过的旧行）→ 409。
	raw := issueRobotTokenForRotate(t, f, "bot-rot-2", `{}`)
	h := sha256HexForTest(raw)
	if st, _ := f.call(t, http.MethodPost, "/api/v1/admin/tokens/"+h[:12]+"/rotate", "", true); st != http.StatusOK {
		t.Fatalf("12 位前缀轮换应 200")
	}
	if st, _ := f.call(t, http.MethodPost, "/api/v1/admin/tokens/"+h[:12]+"/rotate", "", true); st != http.StatusConflict {
		t.Fatalf("已 revoked 行再轮换须 409")
	}
	// expiresInMs 定制：正常模式接受（落库）；非法值 400。
	if st, _ := f.call(t, http.MethodPost, "/api/v1/admin/tokens/aaaaaaaa1111/rotate", `{"expiresInMs":-1}`, true); st != http.StatusBadRequest {
		t.Fatalf("负 expiresInMs 须 400")
	}
	raw3 := issueRobotTokenForRotate(t, f, "bot-rot-3", `{}`)
	h3 := sha256HexForTest(raw3)
	st, out := f.call(t, http.MethodPost, "/api/v1/admin/tokens/"+h3[:8]+"/rotate", `{"expiresInMs":3600000}`, true)
	if st != http.StatusOK {
		t.Fatalf("expiresInMs 轮换应 200，got %d %v", st, out)
	}
	newRaw3, _ := out["token"].(string)
	tok3, _, _ := f.db.GetAPIToken(ctx, sha256HexForTest(newRaw3))
	if !tok3.ExpiresMs.Valid || tok3.ExpiresMs.Int64 != (*f.now).Add(time.Hour).UnixMilli() {
		t.Fatalf("新行须带 expires_ms：%+v", tok3)
	}
	// 未知字段（scope/tenant）→ 400（轮换恒继承原值，不接受换面/换租户定制）。
	if st, _ := f.call(t, http.MethodPost, "/api/v1/admin/tokens/0000ffff/rotate", `{"scope":"admin"}`, true); st != http.StatusBadRequest {
		t.Fatalf("未知字段须 400")
	}

	// 投影扩展：GET /admin/tokens 行带 rotatedFrom + valid（有效态）。
	st, out = f.call(t, http.MethodGet, "/api/v1/admin/tokens", "", true)
	if st != http.StatusOK {
		t.Fatal(st)
	}
	byPrefix := map[string]map[string]any{}
	for _, rowRaw := range out["tokens"].([]any) {
		item := rowRaw.(map[string]any)
		byPrefix[fmt.Sprint(item["hashPrefix8"])] = item
	}
	newItem, ok := byPrefix[sha256HexForTest(newRaw3)[:8]]
	if !ok {
		t.Fatalf("投影缺轮换新行：%v", out["tokens"])
	}
	if newItem["rotatedFrom"] != h3[:8] || newItem["valid"] != true {
		t.Fatalf("新行投影须带 rotatedFrom/valid=true：%v", newItem)
	}
	if oldItem, ok := byPrefix[h3[:8]]; !ok || oldItem["valid"] != false || oldItem["status"] != "revoked" {
		t.Fatalf("旧行投影须 valid=false/status=revoked：%v", oldItem)
	}
}

// TestRotateImmutableModeRejectsCustomization Q9-F2：ImmutableRobotOwnership
// 候选装配下 rotate 拒绝定制（expiresInMs 显式 400）；无定制轮换成功且继承
// scope/tenant、不过期。
func TestRotateImmutableModeRejectsCustomization(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	if err := f.db.EnableImmutableRobotOwnershipCandidate(ctx); err != nil {
		t.Fatal(err)
	}
	if st, out := f.call(t, http.MethodPost, "/api/v1/admin/robots", `{"robotId":"robot-imm-rot"}`, true); st != http.StatusCreated {
		t.Fatalf("注册 robot 失败: %d %v", st, out)
	}
	raw := issueRobotTokenForRotate(t, f, "robot-imm-rot", `{}`)
	h := sha256HexForTest(raw)
	st, out := f.call(t, http.MethodPost, "/api/v1/admin/tokens/"+h[:8]+"/rotate", `{"expiresInMs":3600000}`, true)
	if st != http.StatusBadRequest || !strings.Contains(fmt.Sprint(out), "ROTATE_PARAMS_UNSUPPORTED") {
		t.Fatalf("候选装配下 rotate 定制须 400 显式拒绝: %d %v", st, out)
	}
	// 被拒请求不得有中间态：旧行仍 active、无新行。
	tok, _, _ := f.db.GetAPIToken(ctx, h)
	if tok.Status != "active" {
		t.Fatalf("被拒轮换不得吊销旧行：%+v", tok)
	}
	// 无定制轮换成功（继承 robot scope/tenant、不过期）。
	st, out = f.call(t, http.MethodPost, "/api/v1/admin/tokens/"+h[:8]+"/rotate", "", true)
	if st != http.StatusOK {
		t.Fatalf("无定制轮换应 200，got %d %v", st, out)
	}
	newRaw, _ := out["token"].(string)
	newTok, _, _ := f.db.GetAPIToken(ctx, sha256HexForTest(newRaw))
	if newTok.EffectiveScope() != "robot" || newTok.ExpiresMs.Valid || newTok.RobotID != "robot-imm-rot" {
		t.Fatalf("候选装配轮换须继承 scope/robot 且不过期：%+v", newTok)
	}
}
