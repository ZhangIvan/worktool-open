// M3-3（W4 L5a，docs/17 §3.4）服务端 rotate/readonly 投影端点：
//   - POST /api/v1/admin/tokens/{tokenHashPrefix}/rotate：按前缀定位轮换（新签同
//     scope/tenant + 旧行 revoked + rotated_from 链，同事务原子）；新原始值仅此
//     一次返回；轮换恒继承原 scope/tenant（不接受换面/换租户定制——请求体仅
//     expiresInMs 可选）；Immutable 候选装配下显式定制 400 拒绝（Q9-F2，与签发
//     面 ISSUE_PARAMS_UNSUPPORTED 同纪律，绝不静默丢弃）。
//   - readonly 面：scope=readonly 令牌放行管理面只读投影（本期冻结白名单 =
//     GET /api/v1/admin/tokens，docs/17 §3.7-1 未冻结前其余 GET 维持 401
//     fail-closed）；管理面任意写方法（非 GET）携 readonly 令牌 → 403
//     READONLY_SCOPE（readonlyWriteGate 平级面统一写拒，先于各 handler 鉴权）。
package admin

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// tokenHashPrefixPattern 与 /admin/tokens 投影 hashPrefix8 同口径的前缀寻址形
// 态（8..64 位小写 hex；8 位起防短前缀爆破面，64 位=全 hash）。
var tokenHashPrefixPattern = regexp.MustCompile(`^[0-9a-f]{8,64}$`)

// handleTokenRotate POST /api/v1/admin/tokens/{tokenHashPrefix}/rotate。
func (s *Server) handleTokenRotate(w http.ResponseWriter, r *http.Request) {
	admin := s.requireAdmin(w, r)
	if admin == nil {
		return
	}
	prefix := r.PathValue("tokenHashPrefix")
	if !tokenHashPrefixPattern.MatchString(prefix) {
		(&adminError{http.StatusBadRequest, "INVALID_TOKEN_PREFIX",
			"tokenHashPrefix 须为 8..64 位小写 hex（与 /admin/tokens 投影 hashPrefix8 同口径）"}).write(w)
		return
	}
	// 请求体：空 / {} / {"expiresInMs":N}（可选新有效期；scope/tenant 恒继承，
	// 换面/换租户不属于轮换语义 → 未定义字段拒绝）。
	var req struct {
		ExpiresInMs int64 `json:"expiresInMs"`
	}
	if body, _ := io.ReadAll(http.MaxBytesReader(w, r.Body, 4<<10)); len(bytes.TrimSpace(body)) > 0 {
		dec := json.NewDecoder(bytes.NewReader(body))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&req); err != nil {
			(&adminError{http.StatusBadRequest, "INVALID_BODY",
				"请求体须为空或 {expiresInMs?}（轮换恒继承原 scope/tenant；expiresInMs 缺省=不过期，上限 180d）"}).write(w)
			return
		}
		if req.ExpiresInMs < 0 || req.ExpiresInMs > openapiTokenExpiryCapMs {
			(&adminError{http.StatusBadRequest, "INVALID_EXPIRY",
				"expiresInMs 须为 0.." + strconv.FormatInt(openapiTokenExpiryCapMs, 10) + "（缺省/0=不过期；上限 180d）"}).write(w)
			return
		}
	}
	// Q9-F2：Immutable 候选装配下 rotate 拒绝定制（显式 400，绝不静默丢弃——
	// 请求有效期得永不过期=静默变更意图）。
	if s.db.ImmutableRobotOwnershipEnabled() && req.ExpiresInMs != 0 {
		(&adminError{http.StatusBadRequest, "ROTATE_PARAMS_UNSUPPORTED",
			"ImmutableRobotOwnership 候选装配下本端点不支持 expiresInMs 定制（轮换恒为继承 scope/tenant、不过期）；请去除该字段重试或退出候选装配"}).write(w)
		return
	}
	raw, err := wire.RandomHex(32)
	if err != nil {
		(&adminError{http.StatusInternalServerError, "KEYGEN", err.Error()}).write(w)
		return
	}
	now := s.now().UTC()
	var expiresMs int64
	if req.ExpiresInMs > 0 {
		expiresMs = now.Add(time.Duration(req.ExpiresInMs) * time.Millisecond).UnixMilli()
	}
	old, err := s.db.RotateAuthorizedAdminToken(r.Context(), admin.TokenHash, prefix, sha256Hex(raw), expiresMs, now)
	if err != nil {
		switch {
		case errors.Is(err, sqlite.ErrTokenPrefixInvalid):
			(&adminError{http.StatusBadRequest, "INVALID_TOKEN_PREFIX", "tokenHashPrefix 须为 8..64 位小写 hex"}).write(w)
		case errors.Is(err, sqlite.ErrNotFound):
			(&adminError{http.StatusNotFound, "TOKEN_NOT_FOUND", "前缀未命中任何令牌（以 /admin/tokens 投影 hashPrefix8 为准）"}).write(w)
		case errors.Is(err, sqlite.ErrTokenPrefixAmbiguous):
			(&adminError{http.StatusConflict, "TOKEN_PREFIX_AMBIGUOUS", "前缀命中多枚令牌；请用更长前缀（≥12 位通常唯一）"}).write(w)
		case errors.Is(err, sqlite.ErrTokenNotActive):
			(&adminError{http.StatusConflict, "TOKEN_NOT_ACTIVE", "目标令牌非 active（已吊销或已轮换；轮换对象须为现行令牌）"}).write(w)
		case errors.Is(err, sqlite.ErrTokenScopeForbidden):
			(&adminError{http.StatusForbidden, "SCOPE_FORBIDDEN",
				"admin/approver scope 令牌不得经本端点轮换（P0-3 分持：仅启动打印通道 IssueAdminToken/IssueApproverToken）"}).write(w)
		default:
			s.writeAdminMutationError(w, err)
		}
		return
	}
	s.log.Printf("admin: 轮换令牌 old=%s new=%s robot=%s scope=%s（同事务，原始值仅一次返回）",
		old.TokenHash[:8], sha256Hex(raw)[:8], old.RobotID, old.EffectiveScope())
	resp := map[string]any{
		"token": raw, "robotId": old.RobotID, "tenant": old.Tenant,
		"scope": old.EffectiveScope(), "createdMs": now.UnixMilli(),
		"rotatedFrom": old.TokenHash[:8],
	}
	if expiresMs > 0 {
		resp["expiresMs"] = expiresMs
	}
	writeJSON(w, http.StatusOK, resp)
}

// ---- readonly 面（M3-3，docs/17 §3.4）----

// requireReadonly 只读投影面鉴权：scope ∈ {admin, readonly} 放行（readonly 仅
// GET；写方法 403 READONLY_SCOPE）；其余 scope 统一 401（不分类，防探测面——
// 与 requireScope 旧语义同纪律）。当前冻结白名单（docs/17 §3.7-1 开放问题 1
// 未冻结，L5b UI 对齐后扩）：GET /api/v1/admin/tokens。
func (s *Server) requireReadonly(w http.ResponseWriter, r *http.Request) *sqlite.APIToken {
	t := s.authenticateBearer(w, r)
	if t == nil {
		return nil
	}
	switch t.EffectiveScope() {
	case adminScopeRobotID:
		_ = s.db.TouchAPIToken(r.Context(), t.TokenHash, s.now().UTC())
		return t
	case sqlite.TokenScopeReadonly:
		if r.Method != http.MethodGet {
			(&adminError{http.StatusForbidden, "READONLY_SCOPE",
				"readonly 令牌仅限管理面只读投影（GET）；写操作须管理面令牌（M3-3）"}).write(w)
			return nil
		}
		_ = s.db.TouchAPIToken(r.Context(), t.TokenHash, s.now().UTC())
		return t
	}
	(&adminError{http.StatusUnauthorized, "INVALID_TOKEN", "token 无效、已吊销或非本面令牌"}).write(w)
	return nil
}

// readonlyWriteGate 为平级面统一写拒闸（非 GET 请求携 active readonly 令牌 →
// 403 READONLY_SCOPE，先于各 handler 鉴权）：写方法面不因端点白名单未冻结而
// 漏拒。readonly 以外令牌/解析失败一律放行至原鉴权路径（本闸是细化而非主鉴权）。
func (s *Server) readonlyWriteGate(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			if raw, ok := bearerToken(r); ok {
				if t, found, err := s.db.GetAPIToken(r.Context(), sha256Hex(raw)); err == nil && found &&
					t.Status == "active" && !t.Expired(s.now().UTC()) && t.EffectiveScope() == sqlite.TokenScopeReadonly {
					(&adminError{http.StatusForbidden, "READONLY_SCOPE",
						"readonly 令牌仅限管理面只读投影（GET）；写操作须管理面令牌（M3-3）"}).write(w)
					return
				}
			}
		}
		next.ServeHTTP(w, r)
	})
}

// bearerToken 抽取 Bearer 原始值（缺失/空白 → ok=false）。
func bearerToken(r *http.Request) (string, bool) {
	raw, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	if !ok || strings.TrimSpace(raw) == "" {
		return "", false
	}
	return raw, true
}
