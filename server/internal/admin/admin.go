package admin

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"cn.worktool.open/server/internal/httpx"
	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// adminScopeRobotID 为 api_tokens.robot_id 的保留值，编码 admin scope。
// v2 deviceId pattern ^[A-Za-z0-9._-]{8,64}$（spec §5.1.2）不含 5 字符值，
// 与真实设备主体无碰撞；admin 令牌不得用于 /openapi/v1 业务面——该约束不再是
// README 告知而是服务端强制：openapi 签发/鉴权两侧硬拒保留名（CR ADM-1，常量
// 单一来源 = sqlite.ReservedAdminScopeRobotID，两包共享防语义漂移）。
const adminScopeRobotID = sqlite.ReservedAdminScopeRobotID

// approverScopeRobotID 为 api_tokens.robot_id 的第二保留值，编码 approver scope
// （P0-3 审批身份车道：决议面独立身份令牌，IssueApproverToken 签发）。决议面
// 只认 approver 令牌——admin 令牌决议=403 APPROVER_SCOPE_REQUIRED，结构性消灭
// 「管理令牌自批」；反向 approver 令牌不得进提交管线（requireAdminSubmit）。
// 保留名硬拒与 admin 同构：兼容面签发/寻址两侧拒 sqlite.ReservedApproverScopeRobotID。
const approverScopeRobotID = sqlite.ReservedApproverScopeRobotID

// pairingCodeTTL 配对码有效期（spec §5.1.1 冻结：10 分钟，不可配）。
const pairingCodeTTL = 10 * time.Minute

// Logger 为最小日志接口（标准 log 与测试桩皆可注入；零遥测，G3）。
type Logger interface {
	Printf(format string, args ...any)
}

// Deps 为装配依赖（DB 必填；Pipeline 审批决议必填；其余可选）。
type Deps struct {
	// QueryRetention is explicitly injected for synthetic candidate verification only.
	QueryRetention *sqlite.QueryRetention
	DB             *sqlite.DB
	// Pipeline 审批决议服务（scheduler.DecideApproval 承载 FR-53 独立 approver
	// 语义：自批拒绝、仅 pending 可决议、决议入审计 SR-12）。
	Pipeline *scheduler.Service
	Now      func() time.Time
	Log      Logger
	// Online 为在线探测（target → 是否有活连接）。nil = 网关探测未接线，
	// 设备列表 online 恒 false（诚实降级，不猜）。生产接线建议：网关车道为
	// Hub 增设只读快照方法（如 OnlineTargets）后注入闭包——见 admin/README。
	Online func(target string) bool
	// UIDir 为单页 UI 目录（仓库 admin/）。空 = 不伺服 UI（仅 API）。
	UIDir string
	// AllowNonLoopbackCallbacks 放行外网回调绑定/探测（默认 false：仅 loopback，
	// 与 api.Server.AllowNonLoopbackCallbacks 同纪律，SR-09；部署侧须 TLS，SR-01）。
	AllowNonLoopbackCallbacks bool
}

// Server 为管理端服务（v0.1 最小面 + W-P0 完整管理后台数据面 console.go）。
type Server struct {
	breakerSettingsMu         sync.Mutex
	breakerSettingsUncertain  bool
	queryRetention            *sqlite.QueryRetention
	db                        *sqlite.DB
	pipeline                  *scheduler.Service
	now                       func() time.Time
	log                       Logger
	online                    func(target string) bool
	uiDir                     string
	allowNonLoopbackCallbacks bool
}

// New 构建管理端服务（缺省 Now/Log 注入默认值；自治设置表幂等建表——失败
// 即 panic，与 api.NewServeMux ensureOpenAPISchema 同 fail-fast 纪律）。
func New(d Deps) *Server {
	now := d.Now
	if now == nil {
		now = time.Now
	}
	lg := d.Log
	if lg == nil {
		lg = log.Default()
	}
	online := d.Online
	if online == nil {
		online = func(string) bool { return false }
	}
	s := &Server{
		queryRetention: d.QueryRetention, db: d.DB, pipeline: d.Pipeline, now: now, log: lg, online: online,
		uiDir: d.UIDir, allowNonLoopbackCallbacks: d.AllowNonLoopbackCallbacks,
	}
	if err := s.ensureSchema(); err != nil {
		panic(err)
	}
	return s
}

// adminCSPHeader 为管理面响应统一 CSP（L-1）：default-src 'none' 兜底禁外联，
// script/style 同时放行内联（旧版单文件 admin/index.html）与**同源文件**（打包型管理台
// admin-next/dist：外链 <script type="module" src="./assets/*.js"> 与 <link rel="stylesheet">），
// connect-src 'self' 放行管理台自身同源 fetch() 数据面（RC 复核 RELEASE_BLOCKER①：缺
// connect-src 会经回落拦截全部同源数据请求，真实浏览器实证 FETCH_BLOCKED）。
// 外联仍全禁（无 http(s) 源）。
//
// 2026-11-26（admin-next 无头浏览器 E2E 发现）：此前 script-src/style-src 只有 'unsafe-inline'，
// 浏览器拒绝加载 admin-next 的外链 JS/CSS → 用服务端 -admin-ui 伺服 admin-next 时页面**整体空白**
// （构建、类型检查全绿也看不出来）。'self' 只放行本服务端自己发出的文件，信任面与内联等价。
const adminCSPHeader = "default-src 'none'; script-src 'unsafe-inline' 'self'; style-src 'unsafe-inline' 'self'; connect-src 'self'"

// withCSP 为管理面统一响应中间件（L-1）：头在写响应前设置，覆盖 200/302/4xx/5xx
// 全部响应。Register 经包内 amux 整体包出，/api/v1/admin/* 与 /admin/ 全覆盖。
func withCSP(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Security-Policy", adminCSPHeader)
		next.ServeHTTP(w, r)
	})
}

// Register 把管理端路由挂到 mux（Go 1.22 方法+路径模式）。
// 集成方在 server 主装配处调用一次；未挂载时本包端点不可达（默认不暴露）。
func (s *Server) Register(mux *http.ServeMux) {
	// L-1：路由先挂包内 amux（pattern 与行为不变），再整体经 withCSP 包出——
	// 管理面所有响应（含 404/405）统一带 CSP，后续新增路由自动继承。
	amux := http.NewServeMux()
	amux.HandleFunc("GET /api/v1/admin/robots", s.handleRobotRegistry)
	amux.HandleFunc("POST /api/v1/admin/robots", s.handleRobotRegistry)
	amux.HandleFunc("POST /api/v1/admin/robots/{robotId}/binding", s.handleRobotBinding)
	amux.HandleFunc("DELETE /api/v1/admin/robots/{robotId}/binding", s.handleRobotBinding)
	// —— v0.1 最小面（原四端点 + 审批/令牌生命周期，行为不变）——
	amux.HandleFunc("POST /api/v1/admin/pairing-codes", s.handlePairingCodes)
	amux.HandleFunc("GET /api/v1/admin/devices", s.handleDevices)
	amux.HandleFunc("GET /api/v1/admin/commands", s.handleCommands)
	amux.HandleFunc("GET /api/v1/admin/approvals", s.handleApprovals)
	amux.HandleFunc("POST /api/v1/admin/approvals/{approvalId}/decision", s.handleApprovalDecision)
	// E15 人工裁决（2026-11-23 R15）：execution_unknown→failed，approver 身份车道。
	amux.HandleFunc("POST /api/v1/admin/commands/{commandId}/resolve", s.handleCommandResolve)
	amux.HandleFunc("/api/v1/admin/robots/{robotId}/openapi-tokens", s.handleOpenAPITokens)
	// —— W-P0 完整管理后台数据面（console.go）——
	amux.HandleFunc("GET /api/v1/admin/overview", s.handleOverview)
	amux.HandleFunc("POST /api/v1/admin/devices/{deviceId}/{action}", s.handleDeviceAction)
	amux.HandleFunc("POST /api/v1/admin/commands", s.handleCommandSubmit)
	amux.HandleFunc("GET /api/v1/admin/commands/{commandId}", s.handleCommandDetail)
	amux.HandleFunc("GET /api/v1/admin/queue", s.handleQueueList)
	// P3-CANCEL-QUEUE 对账读回：清队记录投影（admin_queue_cleared 审计单一事实源）。
	amux.HandleFunc("GET /api/v1/admin/queue/clears", s.handleQueueClearsList)
	amux.HandleFunc("DELETE /api/v1/admin/queue", s.handleQueueClear)
	amux.HandleFunc("DELETE /api/v1/admin/queue/{commandId}", s.handleQueueRemove)
	amux.HandleFunc("POST /api/v1/admin/queue/{commandId}/priority", s.handleQueuePriority)
	amux.HandleFunc("/api/v1/admin/callbacks", s.handleCallbacks)
	amux.HandleFunc("GET /api/v1/admin/catalog", s.handleCatalog)
	amux.HandleFunc("POST /api/v1/admin/callbacks/test", s.handleCallbackTest)
	amux.HandleFunc("GET /api/v1/admin/callbacks/logs", s.handleCallbackLogs)
	// W4 缺口 B3：服务端构建身份（version/revision/buildTime；未注入 = unknown）。
	amux.HandleFunc("GET /api/v1/admin/server-version", s.handleServerVersion)
	amux.HandleFunc("GET /api/v1/admin/logs/executions", s.handleExecutionLogs)
	amux.HandleFunc("GET /api/v1/admin/logs/audit", s.handleAuditLogs)
	// 审计导出（审计导出车道，2026-11-05）：jsonl/csv 分页流式全量导出。
	amux.HandleFunc("GET /api/v1/admin/audit/export", s.handleAuditExport)
	amux.HandleFunc("GET /api/v1/admin/settings", s.handleSettings)
	amux.HandleFunc("GET /api/v1/admin/settings/query-retention", s.handleQueryRetentionSettings)
	amux.HandleFunc("PUT /api/v1/admin/settings/query-retention", s.handleQueryRetentionSettings)
	amux.HandleFunc("GET /api/v1/admin/commands/{commandId}/query-result", s.handleQueryRetentionRecord)
	amux.HandleFunc("GET /api/v1/admin/commands/{commandId}/query-items", s.handleMultiQueryItems)
	amux.HandleFunc("GET /api/v1/admin/message-observations", s.handleCaptureRead)
	amux.HandleFunc("GET /api/v1/admin/message-observations/{eventId}/body", s.handleCaptureRead)
	amux.HandleFunc("GET /api/v1/admin/message-observations/grants/context", s.handleCaptureGrantContext)
	amux.HandleFunc("GET /api/v1/admin/message-observations/grants", s.handleCaptureGrants)
	amux.HandleFunc("POST /api/v1/admin/message-observations/grants", s.handleCaptureGrantCreate)
	amux.HandleFunc("DELETE /api/v1/admin/message-observations/grants/{grantId}", s.handleCaptureGrantRevoke)
	amux.HandleFunc("GET /api/v1/admin/commands/{commandId}/query-items/{itemIndex}", s.handleMultiQueryItems)
	amux.HandleFunc("GET /api/v1/admin/commands/{commandId}/query-result/body", s.handleQueryRetentionRecord)
	amux.HandleFunc("PUT /api/v1/admin/settings/guard", s.handleGuardSettings)
	amux.HandleFunc("PUT /api/v1/admin/settings/encryption", s.handleEncryptionSettings)
	amux.HandleFunc("PUT /api/v1/admin/settings/event-callbacks", s.handleEventCallbackSettings)
	// SR-11 外链资源域名白名单管理面（file_domains.go；R15-FILE-DOMAIN）：GET 列表 /
	// PUT 整体替换（幂等）+ 审计 file_domain_allowlist。
	amux.HandleFunc("GET /api/v1/admin/settings/file-domains", s.handleFileDomains)
	amux.HandleFunc("PUT /api/v1/admin/settings/file-domains", s.handleFileDomains)
	amux.HandleFunc("POST /api/v1/admin/breaker/reset", s.handleBreakerReset)
	amux.HandleFunc("PUT /api/v1/admin/settings/breaker", s.handleBreakerSettings) // S5 熔断参数调整
	amux.HandleFunc("GET /api/v1/admin/risk/{type}", s.handleRiskQuery)
	amux.HandleFunc("/api/v1/admin/whitelist", s.handleWhitelist)
	amux.HandleFunc("GET /api/v1/admin/tokens", s.handleTokensList)
	// —— T3.7 批量执行合同（batches_admin.go：建批/列表/聚合读/行编辑/逐行提交/取消）——
	// W5-T1（M3-1）：+DELETE 行（I-2 删未提交草稿行，owner 审计同事务）；
	// PUT/DELETE 行可携 If-Match: <draftRevision>（I-3 乐观锁，409 快照同模式）。
	amux.HandleFunc("GET /api/v1/admin/batches", s.handleBatchesList)
	amux.HandleFunc("POST /api/v1/admin/batches", s.handleBatches)
	amux.HandleFunc("GET /api/v1/admin/batches/{batchId}", s.handleBatchGet)
	amux.HandleFunc("PUT /api/v1/admin/batches/{batchId}/rows/{childKey}", s.handleBatchRowPut)
	amux.HandleFunc("DELETE /api/v1/admin/batches/{batchId}/rows/{childKey}", s.handleBatchRowDelete)
	amux.HandleFunc("POST /api/v1/admin/batches/{batchId}/submit", s.handleBatchSubmit)
	amux.HandleFunc("POST /api/v1/admin/batches/{batchId}/cancel", s.handleBatchCancel)
	// —— T3.10 配置三态收敛（config_state_admin.go：POST settings/{domain}/reconcile）——
	amux.HandleFunc("POST /api/v1/admin/settings/{domain}/reconcile", s.handleConfigReconcile)
	// —— M3-4 设备域试点（WAVE5-T2a）：设备运行时段期望值保存（desired+1；
	// 设备域三态块投影 = 既有 GET /api/v1/admin/settings 的 deviceConfigs 节）——
	amux.HandleFunc("PUT /api/v1/admin/settings/device/{deviceId}/runtime-window", s.handleDeviceRuntimeWindowPut)
	// —— W-ops cron 定时任务管理面（cron_admin.go：列表/创建/更新/预览/启停/删除）——
	amux.HandleFunc("GET /api/v1/admin/cron-jobs", s.handleCronJobList)
	amux.HandleFunc("POST /api/v1/admin/cron-jobs", s.handleCronJobCreate)
	amux.HandleFunc("GET /api/v1/admin/cron-jobs/creation", s.handleCronCreation)
	amux.HandleFunc("GET /api/v1/admin/cron-jobs/preview", s.handleCronJobPreview)
	// PUT 更新（W4 L5a，I-11 硬前置：部分更新 + timezone + 乐观锁并发防护）。
	amux.HandleFunc("PUT /api/v1/admin/cron-jobs/{jobId}", s.handleCronJobUpdate)
	amux.HandleFunc("POST /api/v1/admin/cron-jobs/{jobId}/enabled", s.handleCronJobEnabled)
	amux.HandleFunc("DELETE /api/v1/admin/cron-jobs/{jobId}", s.handleCronJobDelete)
	// M3-3（W4 L5a）：token 轮换端点（token_rotate.go；只读投影 = 既有 GET
	// /api/v1/admin/tokens，readonly 面经 requireReadonly 放行）。
	amux.HandleFunc("POST /api/v1/admin/tokens/{tokenHashPrefix}/rotate", s.handleTokenRotate)
	if s.uiDir != "" {
		// GET /admin → /admin/（相对解析）；/admin/ 下静态文件（index.html 等）。
		amux.HandleFunc("GET /admin", func(w http.ResponseWriter, r *http.Request) {
			http.Redirect(w, r, "/admin/", http.StatusFound)
		})
		amux.Handle("GET /admin/", http.StripPrefix("/admin/", http.FileServer(http.Dir(s.uiDir))))
	}
	// requestId 中间件（requestId 车道，2026-11-05）：管理面全部响应回显
	// X-Request-Id、访问日志行携带 rid；与 CSP 中间件串联（requestId 在外——
	// CSP 语义不变）。嵌套安全：生产装配 api.NewServeMux 全局面已包一层，此处
	// 内层复用外层 rid 且不重复记访问日志（独立挂载 admin 时本层兜底）。
	// readonlyWriteGate（M3-3）在最内层：非 GET 携 active readonly 令牌 →
	// 403 READONLY_SCOPE 平级面统一写拒（CSP/rid 照常出）。
	amuxWrapped := httpx.RequestID(s.log, withCSP(s.readonlyWriteGate(amux)))
	mux.Handle("/api/v1/admin/", amuxWrapped)
	mux.Handle("/admin", amuxWrapped)
	mux.Handle("/admin/", amuxWrapped)
}

// handleOpenAPITokens 兼容面令牌生命周期路由（方法守卫内派发；W-M5 日常使用
// 闭环：签发 → 只读列表 → 吊销旋转）。
func (s *Server) handleOpenAPITokens(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodPost:
		s.handleOpenAPITokenIssue(w, r)
	case http.MethodGet:
		s.handleOpenAPITokenList(w, r)
	case http.MethodDelete:
		s.handleOpenAPITokenRevoke(w, r)
	default:
		w.Header().Set("Allow", "GET, POST, DELETE")
		(&adminError{http.StatusMethodNotAllowed, "METHOD", "仅 GET/POST/DELETE"}).write(w)
	}
}

// ---- 错误与 JSON 辅助（与 api 包同型，包内独立避免反向依赖） ----

type adminError struct {
	Status  int
	Code    string
	Message string
}

func (e *adminError) write(w http.ResponseWriter) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(e.Status)
	_ = json.NewEncoder(w).Encode(map[string]string{"error": e.Code, "message": e.Message})
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

// storeError 为 STORE 错误统一出口（L-2）：原始 err 只进服务端日志（保留排障
// 细节），对外固定文案——表结构/路径/驱动等存储细节不出网。错误码仍为 STORE
// （运维可分类），仅 message 固定。
func (s *Server) storeError(w http.ResponseWriter, err error) {
	s.log.Printf("admin: STORE 错误（原文仅入日志）: %v", err)
	(&adminError{http.StatusInternalServerError, "STORE", "存储错误（详情见服务端日志）"}).write(w)
}

// Recheck failures are authentication failures, not successful HTTP authorization.
// Store details remain governed by the existing fixed external STORE response.
func (s *Server) writeAdminMutationError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, sqlite.ErrAdminMutationUnauthorized):
		(&adminError{http.StatusUnauthorized, "INVALID_TOKEN", "管理令牌无效或已吊销"}).write(w)
	case errors.Is(err, sqlite.ErrNotFound):
		(&adminError{http.StatusNotFound, "NOT_FOUND", "目标绑定不存在；PUT 不创建新绑定"}).write(w)
	default:
		s.storeError(w, err)
	}
}

func sha256Hex(s string) string {
	sum := sha256.Sum256([]byte(s))
	return hex.EncodeToString(sum[:])
}

// ---- 鉴权（Bearer token，api_tokens 表 + scope=robot_id 保留值，仅存 hash） ----

// authenticateBearer 为 Bearer 公共前置（缺失/不存在/已吊销/已过期 → 401
// INVALID_TOKEN 统一口径，写响应即返回 nil；过期惰性审计同 T3.9 §3.4）。
// requireScope/requireReadonly 共用，语义拆分自原 requireScope（行为不变）。
func (s *Server) authenticateBearer(w http.ResponseWriter, r *http.Request) *sqlite.APIToken {
	auth := r.Header.Get("Authorization")
	raw, ok := strings.CutPrefix(auth, "Bearer ")
	if !ok || strings.TrimSpace(raw) == "" {
		(&adminError{http.StatusUnauthorized, "INVALID_TOKEN", "缺少 Authorization: Bearer <token>（管理面强制鉴权）"}).write(w)
		return nil
	}
	t, found, err := s.db.GetAPIToken(r.Context(), sha256Hex(raw))
	if err != nil {
		s.storeError(w, err)
		return nil
	}
	if !found || t.Status != "active" {
		(&adminError{http.StatusUnauthorized, "INVALID_TOKEN", "token 无效或已吊销"}).write(w)
		return nil
	}
	if now := s.now().UTC(); t.Expired(now) {
		// 惰性过期审计（T3.9 §3.4：不加后台 sweeper；每令牌仅首次拒用登记
		// ——以既有审计行为准去重，防持续探测刷屏）。
		prefix := t.TokenHash
		if len(prefix) > 8 {
			prefix = prefix[:8]
		}
		s.insertTokenExpiredAuditOnce(r.Context(), prefix, &t, now)
		(&adminError{http.StatusUnauthorized, "INVALID_TOKEN", "token 已过期（issue 时设定的有效期已届满；轮换/重签发后使用新令牌）"}).write(w)
		return nil
	}
	return &t
}

// requireScope 统一 Bearer scope 鉴权（requireAdmin/requireApprover/
// requireAdminSubmit 单一来源，防三处语义漂移）：
//   - 缺失 / 不存在 / 已吊销 / 已过期 → 401 INVALID_TOKEN（统一不分类，防探测
//     面分类；过期仅 message 注明，不新增可探测分类码——T3.9 M2 过期门）；
//   - 命中且 active 且 scope 匹配 → 放行（TouchAPIToken 留 last_used）；
//   - 命中且 active 但为他面保留 scope（admin/approver）且 forbiddenCode 非空
//     → 403 forbiddenCode（越权显式化，P0-3 scope 隔离：决议面拒 admin、
//     提交面拒 approver）；业务 robot 令牌维持统一 401（CR ADM-1 口径不变）；
//   - forbiddenCode 为空 = 旧语义（scope 不符并入 401）——既有管理端点不因
//     本车道改行为，仅决议/提交两处严格化。
//
// scope 判定（T3.9 M1）改读 EffectiveScope（scope 列优先、回落 robot_id 保留
// 值编码——双读），admin/approver/业务 token 全部现状口径不变。
func (s *Server) requireScope(w http.ResponseWriter, r *http.Request, scope, forbiddenCode, forbiddenMsg string) *sqlite.APIToken {
	t := s.authenticateBearer(w, r)
	if t == nil {
		return nil
	}
	if effective := t.EffectiveScope(); effective == scope {
		_ = s.db.TouchAPIToken(r.Context(), t.TokenHash, s.now().UTC())
		return t
	}
	if forbiddenCode != "" {
		if eff := t.EffectiveScope(); eff == adminScopeRobotID || eff == approverScopeRobotID {
			(&adminError{http.StatusForbidden, forbiddenCode, forbiddenMsg}).write(w)
			return nil
		}
	}
	(&adminError{http.StatusUnauthorized, "INVALID_TOKEN", "token 无效、已吊销或非本面令牌"}).write(w)
	return nil
}

// insertTokenExpiredAuditOnce api_token_expired 每令牌仅登记一次（subject=
// hash 前 8 位；持续过期使用不重复刷屏——审计留痕以存在性去重）。
func (s *Server) insertTokenExpiredAuditOnce(ctx context.Context, prefix string, t *sqlite.APIToken, now time.Time) {
	rows, err := s.db.QueryDump(ctx, `SELECT count(*) FROM audit_log WHERE kind='api_token_expired' AND subject=?`, prefix)
	if err != nil || len(rows) != 1 || rows[0][0] != "0" {
		return // 已登记（或读失败保守跳过——审计非门禁，不阻断 401 语义）
	}
	_ = s.db.InsertAudit(ctx, nil, "api_token_expired", prefix,
		fmt.Sprintf("scope=%s robot=%s expiredMs=%d（过期拒用，惰性登记）", t.EffectiveScope(), t.RobotID, t.ExpiresMs.Int64), now)
}

// requireAdmin 校验 Bearer 令牌为 admin scope（既有端点旧语义：scope 不符并入
// 401，防探测面分类）。
func (s *Server) requireAdmin(w http.ResponseWriter, r *http.Request) *sqlite.APIToken {
	return s.requireScope(w, r, adminScopeRobotID, "", "")
}

// requireApprover 校验 Bearer 令牌为 approver scope（P0-3 决议面专用）：命中且
// active 的 admin 令牌 → 403 APPROVER_SCOPE_REQUIRED——管理令牌结构性失去决议
// 权（消灭自批）；决议只认 IssueApproverToken 签发的独立令牌。
func (s *Server) requireApprover(w http.ResponseWriter, r *http.Request) *sqlite.APIToken {
	return s.requireScope(w, r, approverScopeRobotID, "APPROVER_SCOPE_REQUIRED",
		"决议须 approver scope 令牌（-issue-approver-token 签发）；管理面令牌不得决议（P0-3 结构性消灭自批）")
}

// requireAdminSubmit 指令提交面鉴权（P0-3 scope 隔离另一向）：approver 决议
// 令牌 → 403 ADMIN_SCOPE_REQUIRED，决议身份不得操作指令管线；业务 robot 令牌
// 仍 401。
func (s *Server) requireAdminSubmit(w http.ResponseWriter, r *http.Request) *sqlite.APIToken {
	return s.requireScope(w, r, adminScopeRobotID, "ADMIN_SCOPE_REQUIRED",
		"指令提交须管理面令牌；approver 决议令牌不得进入提交管线（P0-3 scope 隔离）")
}

// IssueAdminToken 签发管理面令牌（随机 256-bit hex，仅存 SHA-256 hash，原始值
// 一次返回）。v0.1 无 CLI 面：运维经一次 SQL 落 hash 或由集成方在装配处调用
// （admin/README「首个管理令牌」）；W-M5 RBAC 车道接管完整生命周期。
func (s *Server) IssueAdminToken(ctx context.Context) (string, error) {
	return s.issueScopedToken(ctx, adminScopeRobotID, "admin_token_issued", "管理面令牌签发（仅存 hash）")
}

// IssueApproverToken 签发审批决议令牌（approver scope；P0-3：决议面独立身份，
// 与管理令牌分持——决议人安全身份 = "approver-token:" + hash 前 16 hex，admin
// 令牌在决议面 403 结构性消灭自批）。签发纪律与 IssueAdminToken 同源。
func (s *Server) IssueApproverToken(ctx context.Context) (string, error) {
	return s.issueScopedToken(ctx, approverScopeRobotID, "approver_token_issued", "审批决议令牌签发（approver scope，仅存 hash）")
}

// issueScopedToken 为 scope 令牌签发单一来源（随机 256-bit hex，仅存 SHA-256
// hash，原始值一次返回；签发入审计 SR-12）。
func (s *Server) issueScopedToken(ctx context.Context, scope, auditKind, auditMsg string) (string, error) {
	raw, err := wire.RandomHex(32)
	if err != nil {
		return "", err
	}
	now := s.now().UTC()
	if err := s.db.InsertAPIToken(ctx, sha256Hex(raw), scope, "default", now); err != nil {
		return "", err
	}
	if err := s.db.InsertAudit(ctx, nil, auditKind, scope, auditMsg, now); err != nil {
		return "", err
	}
	s.log.Printf("admin: 签发 scope 令牌（robot_id=%s，仅存 hash）", scope)
	return raw, nil
}

// scopedIdentity 以令牌 hash 前 16 hex 构造不可伪造的安全身份串（自由文本仅作
// 展示后缀拼入，P0-3：身份 = 令牌，非请求体可声明字段）。hash 不足 16 位（手工
// 落库的畸形行）取全长，不 panic。
func scopedIdentity(prefix, tokenHash, display string) string {
	h := tokenHash
	if len(h) > 16 {
		h = h[:16]
	}
	id := prefix + h
	if display != "" {
		id += " (" + display + ")"
	}
	return id
}

// ---- POST /api/v1/admin/pairing-codes ----

type pairingCodeResponse struct {
	PairingCode string `json:"pairingCode"`
	ExpiresAt   int64  `json:"expiresAt"`
	TTLSeconds  int    `json:"ttlSeconds"`
}

// handlePairingCodes 签发配对码（替代 DB 手工 INSERT 引导）。派生与
// api.Server.CreatePairingCode 同式（随机字节 mod 10 → 6 位数字），落
// pairing_codes 表（仅 SHA-256 hash），由 /api/v2/pair 的
// ConsumePairingCode 原子消费（单次有效 + TTL 10min，spec §5.1.1）。
func (s *Server) handlePairingCodes(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	// 请求体无参数（TTL 冻结 10min 不可配）：空体放行；非空须为合法 JSON 对象
	// 且不含未定义字段（空结构体 + DisallowUnknownFields——map 解码不触发
	// 未知字段拒绝，故不用 map）。
	if body, _ := io.ReadAll(http.MaxBytesReader(w, r.Body, 4<<10)); len(bytes.TrimSpace(body)) > 0 {
		var extra struct{}
		dec := json.NewDecoder(bytes.NewReader(body))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&extra); err != nil {
			(&adminError{http.StatusBadRequest, "INVALID_BODY", "请求体须为空或无字段 JSON 对象（本端点无参数）"}).write(w)
			return
		}
	}
	// 随机源失败直接透传，绝不兜底固定值（AUD-M2-04 纪律）。
	hexStr, err := wire.RandomHex(6)
	if err != nil {
		(&adminError{http.StatusInternalServerError, "KEYGEN", err.Error()}).write(w)
		return
	}
	raw, err := hex.DecodeString(hexStr)
	if err != nil {
		(&adminError{http.StatusInternalServerError, "KEYGEN", err.Error()}).write(w)
		return
	}
	digits := make([]byte, 6)
	for i := 0; i < 6; i++ {
		digits[i] = byte('0') + raw[i]%10
	}
	code := string(digits)
	now := s.now().UTC()
	expires := now.Add(pairingCodeTTL)
	// H-1（安全审计 TOP5）：签发新码即把全部未使用旧码置 used（单活动码语义，
	// 压缩爆破面；与 api.Server.CreatePairingCode 同一 store 方法，防语义漂移）。
	if _, err := s.db.InvalidateUnusedPairingCodes(r.Context(), now); err != nil {
		s.storeError(w, err)
		return
	}
	if err := s.db.CreatePairingCode(r.Context(), sha256Hex(code), expires); err != nil {
		s.storeError(w, err)
		return
	}
	if err := s.db.InsertAudit(r.Context(), nil, "admin_pairing_code_issued", adminScopeRobotID,
		fmt.Sprintf("配对码签发（仅存 hash，TTL %s，单次有效；未使用旧码已一并置 used，H-1 单活动码）", pairingCodeTTL), now); err != nil {
		s.storeError(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, pairingCodeResponse{
		PairingCode: code,
		ExpiresAt:   expires.UnixMilli(),
		TTLSeconds:  int(pairingCodeTTL / time.Second),
	})
}

// ---- GET /api/v1/admin/devices ----

type deviceItem struct {
	ClientVersion             string `json:"clientVersion"`
	ClientVersionReportedAtMs int64  `json:"clientVersionReportedAtMs"`
	// WecomVersion 为 301 环境快照汇聚的企微版本（W2C CAP-VERSION）：hello
	// 无承载字段（已登记缺口），唯一来源=直投 301 载荷顶层 workVersion。
	WecomVersion             string `json:"wecomVersion"`
	WecomVersionReportedAtMs int64  `json:"wecomVersionReportedAtMs"`
	DeviceID                 string `json:"deviceId"`
	RobotID                  string `json:"robotId"`
	DeviceName               string `json:"deviceName"`
	Status                   string `json:"status"`
	TokenVersion             int64  `json:"tokenVersion"`
	Epoch                    int64  `json:"epoch"`
	PairedAtMs               int64  `json:"pairedAtMs"`
	UpdatedAtMs              int64  `json:"updatedAtMs"`
	Online                   bool   `json:"online"`
	LastSessionMs            int64  `json:"lastSessionMs"`
}

// handleDevices 设备列表 + 在线状态（online 经 Deps.Online 探测；nil = 未接线
// 恒 false）。robotId 为空表示当前无兼容面绑定（新配对未绑定、显式解绑或身份变更均可能）；
// 同身份重配对保留已有绑定，不会新增绑定。
// 如实展示不代填。lastSessionMs = 最近一次会话痕迹（device_sessions 的
// opened_at/created_at 最大值，≈最近 hello）——devices 表无逐帧心跳列，
// 此为最近活跃证据的诚实口径（型号/系统版本字段配对面未上报，UI 如实标未上报）。
func (s *Server) handleDevices(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	rows, err := s.db.QueryDump(r.Context(), `
SELECT d.device_id, COALESCE(d.robot_id,''), d.device_name, d.status, d.token_version, d.epoch, d.paired_at, d.updated_at, COALESCE(v.client_version,''), COALESCE(v.reported_at,0), COALESCE(v.wecom_version,''), COALESCE(v.wecom_reported_at,0)
FROM devices d LEFT JOIN device_client_reports v ON v.device_id=d.device_id AND v.token_version=d.token_version AND v.paired_at=d.paired_at AND v.identity_key=d.ed25519_public_key ORDER BY d.paired_at`)
	if err != nil {
		s.storeError(w, err)
		return
	}
	items := make([]deviceItem, 0, len(rows))
	for _, row := range rows {
		d := deviceItem{
			DeviceID:      row[0],
			RobotID:       row[1],
			DeviceName:    row[2],
			Status:        row[3],
			Online:        s.online(row[0]),
			LastSessionMs: s.lastSessionMs(r.Context(), row[0]),
		}
		d.TokenVersion, _ = strconv.ParseInt(row[4], 10, 64)
		d.Epoch, _ = strconv.ParseInt(row[5], 10, 64)
		d.PairedAtMs, _ = strconv.ParseInt(row[6], 10, 64)
		d.UpdatedAtMs, _ = strconv.ParseInt(row[7], 10, 64)
		d.ClientVersion = row[8]
		if d.ClientVersion != "" {
			d.ClientVersionReportedAtMs, _ = strconv.ParseInt(row[9], 10, 64)
		}
		d.WecomVersion = row[10]
		if d.WecomVersion != "" {
			d.WecomVersionReportedAtMs, _ = strconv.ParseInt(row[11], 10, 64)
		}
		items = append(items, d)
	}
	writeJSON(w, http.StatusOK, map[string]any{"devices": items, "count": len(items)})
}

// ---- GET /api/v1/admin/commands（指令审计流，含 dryRun 标记） ----

type commandItem struct {
	CommandID     string `json:"commandId"`
	Target        string `json:"target"`
	CommandType   int    `json:"type"`
	State         string `json:"state"`
	RiskClass     string `json:"riskClass"`
	DryRun        bool   `json:"dryRun"`
	CreatedAtMs   int64  `json:"createdAtMs"`
	TerminalAtMs  int64  `json:"terminalAtMs"`
	TerminalState string `json:"terminalState"`
	// exec 失败原因汇总（W4 缺口 B1；F06 语义修订）：列表一次批量取回，消除
	// 后台工作台为失败原因逐条调详情的 N+1。errorCode = 最新一条 exec_result
	// 回执载荷里设备执行码的**原值映射**：非 0 → 该码；0（成功）与无回执 →
	// null（后成功覆盖前失败，不残留旧失败码，不伪造）；lastError = 该指令
	// 全部 outbox 行里最新一条非空回调投递错误（含取消回执 101018 的投递
	// 错误）。
	ErrorCode *int   `json:"errorCode"`
	LastError string `json:"lastError"`
}

// handleCommands 指令审计流（commands 表只读投影，时间倒序）。
// 查询参数：limit（默认 50，1..500）、offset（分页，默认 0）、state（可选精确
// 过滤）、type（可选精确过滤）、target（可选）。dryRun=FR-54 干跑标记：同引擎
// 同路径仅产出报告，绝不下发设备。
func (s *Server) handleCommands(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	q := r.URL.Query()
	limit := 50
	if v := q.Get("limit"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > 500 {
			(&adminError{http.StatusBadRequest, "INVALID_LIMIT", "limit 须为 1..500 整数"}).write(w)
			return
		}
		limit = n
	}
	offset := 0
	if v := q.Get("offset"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 0 {
			(&adminError{http.StatusBadRequest, "INVALID_OFFSET", "offset 须为 ≥0 整数"}).write(w)
			return
		}
		offset = n
	}
	var conds []string
	var args []any
	if st := q.Get("state"); st != "" {
		conds = append(conds, "state = ?")
		args = append(args, st)
	}
	if tg := q.Get("target"); tg != "" {
		conds = append(conds, "target = ?")
		args = append(args, tg)
	}
	if tv := q.Get("type"); tv != "" {
		n, err := strconv.Atoi(tv)
		if err != nil {
			(&adminError{http.StatusBadRequest, "INVALID_TYPE", "type 须为整数"}).write(w)
			return
		}
		conds = append(conds, "command_type = ?")
		args = append(args, n)
	}
	where := ""
	if len(conds) > 0 {
		where = ` WHERE ` + strings.Join(conds, " AND ")
	}
	s.writeCommandPage(w, r, s.db.QueryDump, where, args, limit, offset)
}

// writeCommandPage keeps COUNT and list errors on the same sanitized response path.
func (s *Server) writeCommandPage(w http.ResponseWriter, r *http.Request, queryDump func(context.Context, string, ...any) ([][]string, error), where string, args []any, limit, offset int) {
	total, err := commandTotal(r.Context(), queryDump, where, args...)
	if err != nil {
		s.storeError(w, err)
		return
	}
	query := `
SELECT command_id, target, command_type, state, risk_class, dry_run, created_at, terminal_at, terminal_state
FROM commands` + where + ` ORDER BY created_at DESC, command_id LIMIT ? OFFSET ?`
	args = append(args, limit, offset)
	rows, err := queryDump(r.Context(), query, args...)
	if err != nil {
		s.storeError(w, err)
		return
	}
	items := make([]commandItem, 0, len(rows))
	for _, row := range rows {
		c := commandItem{CommandID: row[0], Target: row[1], State: row[3], RiskClass: row[4], DryRun: row[5] == "1"}
		c.CommandType, _ = strconv.Atoi(row[2])
		c.CreatedAtMs, _ = strconv.ParseInt(row[6], 10, 64)
		c.TerminalAtMs, _ = strconv.ParseInt(row[7], 10, 64) // NULL → "" → 0
		c.TerminalState = row[8]
		items = append(items, c)
	}
	// 汇总是恰好一次的批量查询（W4 缺口 B1）：只查本页 commandId，绝不逐条
	// 回表。行按 outbox.id 升序遍历，后行覆盖前行 = 「最新」口径。
	if len(items) > 0 {
		index := make(map[string]int, len(items))
		placeholders := make([]string, len(items))
		args := make([]any, len(items))
		for i, it := range items {
			index[it.CommandID] = i
			placeholders[i] = "?"
			args[i] = it.CommandID
		}
		orows, oerr := queryDump(r.Context(), `SELECT command_id, kind, COALESCE(last_error,''), payload FROM outbox WHERE command_id IN (`+strings.Join(placeholders, ",")+`) ORDER BY id ASC`, args...)
		if oerr != nil {
			s.storeError(w, oerr)
			return
		}
		for _, row := range orows {
			i, ok := index[row[0]]
			if !ok {
				continue
			}
			if row[2] != "" {
				items[i].LastError = row[2]
			}
			if row[1] == "exec_result" {
				var payload struct {
					ErrorCode *int `json:"errorCode"`
				}
				// F06：最新一条 exec_result 的码原值口径——携带数字码的行参
				// 与「最新」竞争（升序遍历后行覆盖），成功码 0 显式清空此前
				// 失败码（→ null），不携带码/解析失败的行不改变已有值。
				if json.Unmarshal([]byte(row[3]), &payload) == nil && payload.ErrorCode != nil {
					items[i].ErrorCode = nil
					if *payload.ErrorCode != 0 {
						code := *payload.ErrorCode
						items[i].ErrorCode = &code
					}
				}
			}
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"commands": items, "count": len(items), "total": total, "limit": limit, "offset": offset})
}

// commandTotal refuses missing or malformed COUNT evidence rather than inventing zero.
func commandTotal(ctx context.Context, query func(context.Context, string, ...any) ([][]string, error), where string, args ...any) (int, error) {
	rows, err := query(ctx, `SELECT COUNT(*) FROM commands`+where, args...)
	if err != nil {
		return 0, err
	}
	if len(rows) != 1 || len(rows[0]) != 1 {
		return 0, fmt.Errorf("invalid command count shape")
	}
	total, err := strconv.Atoi(rows[0][0])
	if err != nil || total < 0 {
		return 0, fmt.Errorf("invalid command count value")
	}
	return total, nil
}

// ---- GET /api/v1/admin/approvals ----

type approvalItem struct {
	ApprovalID  string `json:"approvalId"`
	Tenant      string `json:"tenant"`
	Actor       string `json:"actor"`
	Target      string `json:"target"`
	CommandType int    `json:"type"`
	RiskClass   string `json:"riskClass"`
	Status      string `json:"status"`
	Approver    string `json:"approver"`
	Reason      string `json:"reason"`
	Recurring   bool   `json:"recurring"`
	CreatedAtMs int64  `json:"createdAtMs"`
	DecidedAtMs int64  `json:"decidedAtMs"`
}

// handleApprovals 审批列表（默认 pending；?status= 过滤，pending|approved|rejected|consumed）。
// 支撑 UI 审批按钮的数据面（四端点之外的最小必要增量，README 记录理由）。
func (s *Server) handleApprovals(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	status := r.URL.Query().Get("status")
	if status == "" {
		status = "pending"
	}
	switch status {
	case "pending", "approved", "rejected", "consumed":
	default:
		(&adminError{http.StatusBadRequest, "INVALID_STATUS", "status 须为 pending|approved|rejected|consumed"}).write(w)
		return
	}
	list, err := s.db.ApprovalsByStatus(r.Context(), status)
	if err != nil {
		s.storeError(w, err)
		return
	}
	items := make([]approvalItem, 0, len(list))
	for _, a := range list {
		items = append(items, approvalItem{
			ApprovalID: a.ApprovalID, Tenant: a.Tenant, Actor: a.Actor, Target: a.Target,
			CommandType: a.CommandType, RiskClass: a.RiskClass, Status: a.Status,
			Approver: a.Approver, Reason: a.Reason, Recurring: a.Recurring,
			CreatedAtMs: a.CreatedAt.UnixMilli(),
			DecidedAtMs: decidedMs(a.DecidedAt),
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{"approvals": items, "status": status, "count": len(items)})
}

// decidedMs 把 DecidedAt（sql.NullTime）转为毫秒；未决议（NULL）→ 0。
func decidedMs(t sql.NullTime) int64 {
	if !t.Valid {
		return 0
	}
	return t.Time.UnixMilli()
}

// ---- POST /api/v1/admin/approvals/{approvalId}/decision ----

type decisionRequest struct {
	Approver string `json:"approver"`
	Decision string `json:"decision"` // approve | reject
	Reason   string `json:"reason"`
}

// handleApprovalDecision 审批决议（L2 approver 面，P0-3 审批身份车道）。鉴权 =
// requireApprover（只认 approver scope 令牌；admin 令牌决议=403
// APPROVER_SCOPE_REQUIRED，结构性消灭「管理令牌自批」）。决议人安全身份 =
// "approver-token:" + 令牌 hash 前 16 hex，请求体自由文本 approver 降级为展示
// 后缀拼入该串（身份来自令牌而非请求体可声明字段）；actor 侧对称改造见
// handleCommandSubmit（"admin-token:" + hash 前 16），两侧前缀恒异 →
// DecideApproval 的 approver≠actor 文本比较天然成立，FR-53 独立 approver 语义
// 保持。决议语义全部复用 scheduler.DecideApproval（guard.go）：仅 pending 可
// 决议（重复决议 409，本 handler 预检映射 + 服务端原子 UPDATE 兜底）、决议入
// 审计（SR-12）。
func (s *Server) handleApprovalDecision(w http.ResponseWriter, r *http.Request) {
	tok := s.requireApprover(w, r)
	if tok == nil {
		return
	}
	approvalID := r.PathValue("approvalId")
	if approvalID == "" {
		(&adminError{http.StatusBadRequest, "INVALID_APPROVAL_ID", "approvalId 不能为空"}).write(w)
		return
	}
	var req decisionRequest
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY", "请求体解析失败/含未定义字段（须为 {approver, decision, reason}）"}).write(w)
		return
	}
	req.Approver = strings.TrimSpace(req.Approver)
	req.Reason = strings.TrimSpace(req.Reason)
	// 自由文本 approver 可选（留空=仅以令牌身份留痕）；填写时仅作展示后缀，≤64 字符。
	if len(req.Approver) > 64 {
		(&adminError{http.StatusBadRequest, "INVALID_APPROVER", "approver 留空=仅以决议令牌身份留痕；填写时 ≤64 字符（展示后缀）"}).write(w)
		return
	}
	if len(req.Reason) > 512 {
		(&adminError{http.StatusBadRequest, "INVALID_REASON", "reason ≤512 字符"}).write(w)
		return
	}
	var approve bool
	switch req.Decision {
	case "approve":
		approve = true
	case "reject":
		approve = false
	default:
		(&adminError{http.StatusBadRequest, "INVALID_DECISION", "decision 须为 approve|reject"}).write(w)
		return
	}
	approver := scopedIdentity("approver-token:", tok.TokenHash, req.Approver)
	// 预检映射 404/409（决议原子性仍由 DecideApproval 的条件 UPDATE 保证）。
	a, ok, err := s.db.GetApproval(r.Context(), approvalID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok {
		(&adminError{http.StatusNotFound, "APPROVAL_NOT_FOUND", "审批 " + approvalID + " 不存在"}).write(w)
		return
	}
	if a.Status != "pending" {
		(&adminError{http.StatusConflict, "APPROVAL_ALREADY_DECIDED",
			fmt.Sprintf("审批 %s 状态=%s（仅 pending 可决议；重复决议拒绝）", approvalID, a.Status)}).write(w)
		return
	}
	if err := s.pipeline.DecideApproval(r.Context(), approvalID, approver, approve, req.Reason); err != nil {
		var ge *scheduler.GuardError
		if errors.As(err, &ge) {
			// 自批拒绝（APPROVER_CONFLICT）等门冲突 → 403。
			(&adminError{http.StatusForbidden, ge.Code, ge.Msg}).write(w)
			return
		}
		(&adminError{http.StatusInternalServerError, "DECIDE", err.Error()}).write(w)
		return
	}
	status := "rejected"
	if approve {
		status = "approved"
	}
	s.log.Printf("admin: 审批 %s 决议 %s（approver=%s actor=%s）", approvalID, status, approver, a.Actor)
	writeJSON(w, http.StatusOK, map[string]any{
		"approvalId": approvalID, "status": status, "approver": approver, "actor": a.Actor,
	})
}

// ---- POST /api/v1/admin/commands/{commandId}/resolve（E15 人工裁决） ----

type resolveRequest struct {
	Resolution string `json:"resolution"` // 仅 "failed"（规格 §F09：无持久证据不得定性成功）
	Approver   string `json:"approver"`   // 可选展示后缀（≤64；身份=令牌派生）
	Basis      string `json:"basis"`      // 裁决依据/证据引用（必填 ≤512，入审计与事件 detail）
}

// handleCommandResolve 落 E15（权威件 protocol/state-transitions.csv:16：
// execution_unknown→failed「运维人工裁决（仅当持久证据穷尽后；裁决记录入审计）；
// 落终态+审计（裁决人/依据）；解除同类冻结」）。调度器 ManualResolve 自 T3.2
// 在册，本路由是其管理面入口——此前缺口：FR-53 冻结（同风险级存在
// execution_unknown 即拒新 L1/L2）后**无合规解冻出口**，派发进死 socket 的指令
// 永无端侧证据，冻结永续（2026-11-23 事故，abatch/incident-2026-11-23-freeze.md
// 遗留②）。
//
// 门（全部 fail-closed）：
//   - 鉴权=只认 approver scope 令牌（与审批决议同一身份车道；admin 令牌 403
//     APPROVER_SCOPE_REQUIRED——裁决人≠申请主体结构性成立）；
//   - 仅 execution_unknown 可裁决（409 STATE_NOT_UNKNOWN）；
//   - 持久证据穷尽：outbox 存在该指令任何结果行即拒（409 EVIDENCE_PRESENT——
//     有证据须走 E12/E14 结果对账，不得人工定性；含「迟到证据已落库但状态机
//     未消费」形态，该形态另案修复，不借 E15 掩盖）；
//   - resolution 仅 failed（400 INVALID_RESOLUTION）；basis 必填 ≤512。
//
// 副作用：落终态 failed（不计熔断样本——非真实执行终态）+ 事件 detail（裁决人/
// 依据）+ 审计 admin_manual_resolve；无 outbox 回调（权威件未定义）。竞态窗口
// （预检与裁决之间到达结果帧）由状态机非法迁移兜底（409），不伪造成败。
func (s *Server) handleCommandResolve(w http.ResponseWriter, r *http.Request) {
	tok := s.requireApprover(w, r)
	if tok == nil {
		return
	}
	commandID := r.PathValue("commandId")
	if commandID == "" {
		(&adminError{http.StatusBadRequest, "INVALID_COMMAND_ID", "commandId 不能为空"}).write(w)
		return
	}
	var req resolveRequest
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY", "请求体解析失败/含未定义字段（须为 {resolution, approver?, basis}）"}).write(w)
		return
	}
	req.Approver = strings.TrimSpace(req.Approver)
	req.Basis = strings.TrimSpace(req.Basis)
	if req.Resolution != "failed" {
		(&adminError{http.StatusBadRequest, "INVALID_RESOLUTION", "E15 仅允许 resolution=failed（无持久证据不得定性成功，规格 §F09）"}).write(w)
		return
	}
	if len(req.Approver) > 64 {
		(&adminError{http.StatusBadRequest, "INVALID_APPROVER", "approver 留空=仅以裁决令牌身份留痕；填写时 ≤64 字符（展示后缀）"}).write(w)
		return
	}
	if req.Basis == "" || len(req.Basis) > 512 {
		(&adminError{http.StatusBadRequest, "INVALID_BASIS", "basis 必填且 ≤512 字符（裁决依据/证据引用，入审计）"}).write(w)
		return
	}
	ctx := r.Context()
	cmd, ok, err := s.db.GetCommand(ctx, commandID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok {
		(&adminError{http.StatusNotFound, "COMMAND_NOT_FOUND", "指令 " + commandID + " 不存在"}).write(w)
		return
	}
	if cmd.State != "execution_unknown" {
		(&adminError{http.StatusConflict, "STATE_NOT_UNKNOWN",
			fmt.Sprintf("指令 %s state=%s（E15 仅 execution_unknown 可人工裁决）", commandID, cmd.State)}).write(w)
		return
	}
	rows, err := s.db.QueryDump(ctx, `SELECT COUNT(*) FROM outbox WHERE command_id = ?`, commandID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if len(rows) == 1 && atoiDefault(rows[0][0]) > 0 {
		(&adminError{http.StatusConflict, "EVIDENCE_PRESENT",
			fmt.Sprintf("指令 %s 已有 %s 条持久结果证据（outbox）——须走 E12/E14 结果对账，不得人工裁决", commandID, rows[0][0])}).write(w)
		return
	}
	// 可靠面收件箱中该指令的结果记录（已接纳未消费的持久证据）同样算证据（2026-11-25 审计补缺）。
	// 表不存在（未开可靠面）或查询失败=按 0 处理并留日志，不因此放宽 outbox 门。
	if irows, ierr := s.db.QueryDump(ctx, `SELECT COUNT(*) FROM reliable_inbox_v1 WHERE payload LIKE ? AND payload LIKE '%"purpose":"result"%'`, "%"+commandID+"%"); ierr == nil && len(irows) == 1 && atoiDefault(irows[0][0]) > 0 {
		(&adminError{http.StatusConflict, "EVIDENCE_PRESENT",
			fmt.Sprintf("指令 %s 在可靠收件箱已有 %s 条结果记录——须走结果对账，不得人工裁决", commandID, irows[0][0])}).write(w)
		return
	} else if ierr != nil {
		s.log.Printf("admin: E15 可靠收件箱核查跳过（%v）", ierr)
	}
	adjudicator := scopedIdentity("approver-token:", tok.TokenHash, req.Approver)
	if err := s.pipeline.ManualResolve(ctx, commandID, req.Resolution, adjudicator, req.Basis); err != nil {
		(&adminError{http.StatusConflict, "RESOLVE_REJECTED", err.Error()}).write(w)
		return
	}
	now := s.now().UTC()
	_ = s.db.InsertAudit(ctx, nil, "admin_manual_resolve", commandID,
		fmt.Sprintf("E15 人工裁决 type=%d risk=%s 裁决=%s 裁决人=%s 依据=%s",
			cmd.CommandType, cmd.RiskClass, req.Resolution, adjudicator, req.Basis), now)
	s.log.Printf("admin: 指令 %s E15 人工裁决 %s（adjudicator=%s basis=%q）", commandID, req.Resolution, adjudicator, req.Basis)
	writeJSON(w, http.StatusOK, map[string]any{
		"commandId": commandID, "edge": "E15", "state": "failed", "terminalState": "failed",
		"adjudicator": adjudicator,
	})
}

// ---- /api/v1/admin/robots/{robotId}/openapi-tokens（兼容面令牌生命周期） ----
//
// 管理后台日常使用闭环（W-M5）：配对设备 → 此处签发 robot 兼容面令牌 → 用户持
// Bearer token 打 /openapi/v1/* 全量面。签发纪律与 api.IssueOpenAPIToken 同源：
// 随机 256-bit hex、仅存 SHA-256 hash、原始值一次返回；保留名 admin 硬拒
//（CR ADM-1：不得为名叫 admin 的 v1 robot 铸出第二个 admin-scope 令牌）。

type openapiTokenResponse struct {
	Token     string `json:"token"` // 原始值仅此一次返回（仅存 hash）
	RobotID   string `json:"robotId"`
	Tenant    string `json:"tenant"`
	CreatedMs int64  `json:"createdMs"`
}

// openapiTokenExpiryCapMs 签发有效期上限（T3.9 §3.4 上限建议 180d，开放
// 问题 3 渐进：缺省不过期=现状兼容，显式设置时封顶）。
const openapiTokenExpiryCapMs = int64(180 * 24 * time.Hour / time.Millisecond)

// handleOpenAPITokenIssue POST /api/v1/admin/robots/{robotId}/openapi-tokens
// body 可选 {"tenant":"...","scope":"robot|readonly","expiresInMs":N}（T3.9 M2
// 扩展）；空体 / {} / tenant 留空 → 回落 default（CR ADM-1）。scope 缺省
// robot（现状兼容）；admin/approver 只能走各自专用启动打印通道
// （IssueAdminToken/IssueApproverToken，P0-3 分持纪律），经本端点互铸 → 403。
// expiresInMs 缺省=不过期；>180d 拒绝。readonly 面（requireReadonly）=M3 卡，
// 本期签出的 readonly 令牌两面均拒（fail-closed，无安全面）。
func (s *Server) handleOpenAPITokenIssue(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	robotID := r.PathValue("robotId")
	if robotID == "" || robotID == adminScopeRobotID || robotID == approverScopeRobotID {
		(&adminError{http.StatusForbidden, "ROBOT_FORBIDDEN",
			"robotId 为空或保留名（admin=管理面 / approver=决议面）——不得签发兼容面令牌（CR ADM-1 / P0-3）"}).write(w)
		return
	}
	tenant := "default"
	scope := sqlite.TokenScopeRobot
	var expiresInMs int64
	scopeSet, expirySet := false, false // W6 F-2：候选装配下显式拒绝定制（防静默提权）
	if body, _ := io.ReadAll(http.MaxBytesReader(w, r.Body, 4<<10)); len(bytes.TrimSpace(body)) > 0 {
		var req struct {
			Tenant      string `json:"tenant"`
			Scope       string `json:"scope"`
			ExpiresInMs int64  `json:"expiresInMs"`
		}
		if err := json.Unmarshal(body, &req); err != nil {
			(&adminError{http.StatusBadRequest, "INVALID_BODY",
				"请求体须为 JSON 对象 {tenant?, scope?, expiresInMs?}（scope 缺省 robot；admin/approver 须走专用启动打印通道）"}).write(w)
			return
		}
		if t := strings.TrimSpace(req.Tenant); t != "" {
			tenant = t
		}
		if sc := strings.TrimSpace(req.Scope); sc != "" {
			scopeSet = true
			switch sc {
			case sqlite.TokenScopeRobot, sqlite.TokenScopeReadonly:
				scope = sc
			case sqlite.TokenScopeAdmin, sqlite.TokenScopeApprover:
				// P0-3 分持：admin/approver 令牌只经启动打印通道签发（分持纪律），
				// 不开放经本端点互铸——沿用保留名硬拒测试口径（403）。
				(&adminError{http.StatusForbidden, "SCOPE_FORBIDDEN",
					"scope=admin/approver 不得经本端点签发（P0-3 分持：仅启动打印通道 IssueAdminToken/IssueApproverToken）"}).write(w)
				return
			default:
				(&adminError{http.StatusBadRequest, "INVALID_SCOPE", "scope 须为 robot|readonly"}).write(w)
				return
			}
		}
		if req.ExpiresInMs < 0 || req.ExpiresInMs > openapiTokenExpiryCapMs {
			(&adminError{http.StatusBadRequest, "INVALID_EXPIRY",
				fmt.Sprintf("expiresInMs 须为 0..%d（缺省/0=不过期；上限 180d）", openapiTokenExpiryCapMs)}).write(w)
			return
		}
		expiresInMs = req.ExpiresInMs
		if req.ExpiresInMs != 0 {
			expirySet = true
		}
	}
	// W6 F-2：ImmutableRobotOwnership 候选装配下签发走
	// IssueAuthorizedAdminRobotToken（绑定校验链），不支持 scope/expiresInMs
	// 定制——显式拒绝（400 明示），绝不静默丢弃（否则请求 readonly 得全功能、
	// 请求有效期得永不过期 = 静默提权）。
	if s.db.ImmutableRobotOwnershipEnabled() && (scopeSet || expirySet) {
		(&adminError{http.StatusBadRequest, "ISSUE_PARAMS_UNSUPPORTED",
			"ImmutableRobotOwnership 候选装配下本端点不支持 scope/expiresInMs 定制（签发恒为 robot scope、不过期）；请去除该字段重试或退出候选装配"}).write(w)
		return
	}
	raw, err := wire.RandomHex(32)
	if err != nil {
		(&adminError{http.StatusInternalServerError, "KEYGEN", err.Error()}).write(w)
		return
	}
	now := s.now().UTC()
	if s.db.ImmutableRobotOwnershipEnabled() {
		auth := s.requireAdmin(w, r)
		if auth == nil {
			return
		}
		if e := s.db.IssueAuthorizedAdminRobotToken(r.Context(), auth.TokenHash, sha256Hex(raw), robotID, tenant, now); e != nil {
			s.registryError(w, e)
			return
		}
		// W6 F-2：响应回显实际签发参数（robot scope、不过期），不与请求意图混淆。
		writeJSON(w, http.StatusCreated, map[string]any{
			"token": raw, "robotId": robotID, "tenant": tenant,
			"scope": sqlite.TokenScopeRobot, "createdMs": now.UnixMilli(),
			"note": "ImmutableRobotOwnership 候选装配：签发恒 robot scope 且不过期（不支持定制）",
		})
		return
	}
	var expiresMs int64
	if expiresInMs > 0 {
		expiresMs = now.Add(time.Duration(expiresInMs) * time.Millisecond).UnixMilli()
	}
	if err := s.db.InsertAPITokenScoped(r.Context(), sha256Hex(raw), robotID, tenant, scope, expiresMs, now); err != nil {
		s.storeError(w, err)
		return
	}
	detail := fmt.Sprintf("令牌签发 tenant=%s scope=%s expiresMs=%d（仅存 hash，原始值一次返回）", tenant, scope, expiresMs)
	if err := s.db.InsertAudit(r.Context(), nil, "admin_openapi_token_issued", robotID, detail, now); err != nil {
		s.storeError(w, err)
		return
	}
	s.log.Printf("admin: 签发令牌 robot=%s tenant=%s scope=%s（仅存 hash）", robotID, tenant, scope)
	resp := map[string]any{"token": raw, "robotId": robotID, "tenant": tenant, "scope": scope, "createdMs": now.UnixMilli()}
	if expiresMs > 0 {
		resp["expiresMs"] = expiresMs
	}
	writeJSON(w, http.StatusCreated, resp)
}

// handleOpenAPITokenList GET /api/v1/admin/robots/{robotId}/openapi-tokens
// 只读投影：hash 前缀 12 hex + 状态/时间（原始值不可再生，永不出现在响应）。
func (s *Server) handleOpenAPITokenList(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	robotID := r.PathValue("robotId")
	rows, err := s.db.QueryDump(r.Context(), `
SELECT substr(token_hash,1,12), tenant, status, created_ms, COALESCE(last_used_ms,0)
FROM api_tokens WHERE robot_id = ? ORDER BY created_ms DESC`, robotID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	items := make([]map[string]any, 0, len(rows))
	for _, row := range rows {
		created, _ := strconv.ParseInt(row[3], 10, 64)
		used, _ := strconv.ParseInt(row[4], 10, 64)
		item := map[string]any{
			"hashPrefix": row[0], "tenant": row[1], "status": row[2], "createdMs": created,
		}
		if used > 0 {
			item["lastUsedMs"] = used
		}
		items = append(items, item)
	}
	writeJSON(w, http.StatusOK, map[string]any{"robotId": robotID, "tokens": items, "count": len(items)})
}

// handleOpenAPITokenRevoke DELETE /api/v1/admin/robots/{robotId}/openapi-tokens
// 吊销该 robot 全部 active 兼容面令牌（旋转令牌的运维路径；管理面令牌不受影响
// ——其 robot_id 为保留名 admin，不匹配业务 robotId）。
func (s *Server) handleOpenAPITokenRevoke(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	robotID := r.PathValue("robotId")
	if robotID == "" || robotID == adminScopeRobotID || robotID == approverScopeRobotID {
		(&adminError{http.StatusForbidden, "ROBOT_FORBIDDEN",
			"robotId 为空或保留名（admin=管理面 / approver=决议面）——兼容面吊销不适用于 scope 令牌"}).write(w)
		return
	}
	res, err := s.db.Exec(r.Context(),
		`UPDATE api_tokens SET status='revoked' WHERE robot_id = ? AND status='active'`, robotID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	revoked, _ := res.RowsAffected()
	now := s.now().UTC()
	if err := s.db.InsertAudit(r.Context(), nil, "admin_openapi_token_revoked", robotID,
		fmt.Sprintf("吊销 active 兼容面令牌 %d 枚", revoked), now); err != nil {
		s.storeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"robotId": robotID, "revoked": revoked})
}
