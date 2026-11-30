package admin

// SR-11 外链资源域名白名单管理面（R15-FILE-DOMAIN，2026-11-29）。
//
// 背景：调度器提交含 fileUrl 的指令（224/210/211/218/208/209…）时校验域名 ∈ 白名单
// （scheduler/guard.go checkFileURLDomains：默认零域=全拒，错误码 FILE_DOMAIN_NOT_ALLOWED，
// 精确或子域匹配）。白名单落 allowed_file_domains 表，此前**没有任何管理接口/旗标/界面
// 能登记**——生产上所有带 fileUrl 的指令都被拒且无法放行（真机验收只能直接写库）。
// 本文件只接线写表，不改 guard.go 的校验语义（单一事实源仍在调度器）。
//
//	GET /api/v1/admin/settings/file-domains
//	  → {"domains":[{"domain":"…","addedBy":"…","addedAtMs":…}],"count":n}（按域名排序；空=[]）
//	PUT /api/v1/admin/settings/file-domains   {"domains":["a.com","b.net"],"actor":"可选展示名"}
//	  → 整体替换语义（幂等，便于界面「保存」）：与现状不同时删除缺席的、插入新增的
//	    （addedBy=请求 actor 或 admin，at_ms=服务端时钟）；相同则不写、不审计。
//	    200 {"domains":[…],"count":n,"changed":bool,"added":[…],"removed":[…]}
//	  → 非法域名 400 INVALID_FILE_DOMAIN（小写、[a-z0-9.-]+、不含 scheme/端口/路径/
//	    空格、≤253、≤64 个；任一非法整体拒绝不半写）；请求体形状 400 INVALID_BODY。
//	  → 有变更时审计 file_domain_allowlist（subject=domains；detail=JSON
//	    {added,removed,actor,by,count}，by=管理令牌派生身份，不可由请求体伪造）。
//
// 鉴权：GET/PUT 均须管理令牌（requireAdmin，与其它设置读写同口径；readonly 面白名单
// 冻结在 GET /tokens，本面不扩）。

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"regexp"
	"sort"
	"strings"

	"cn.worktool.open/server/internal/store/sqlite"
)

const (
	// maxFileDomains 单次白名单上限（防无界写入；整体替换语义下即表上限）。
	maxFileDomains = 64
	// maxFileDomainLen 域名总长上限（RFC 1035 presenting form 253）。
	maxFileDomainLen = 253
	// maxFileLabelLen 单标签长度上限（RFC 1035）。
	maxFileLabelLen = 63
	// auditKindFileDomainAllowlist 白名单变更审计 kind。
	auditKindFileDomainAllowlist = "file_domain_allowlist"
)

// fileDomainRe 域名形态（与 admin-next src/views/fileDomains.ts domainProblem 同规则）：
// 只放小写字母、数字、点、连字符——scheme（://）、端口（:）、路径（/）、空格、
// 大写、下划线、中文等一律不匹配。
var fileDomainRe = regexp.MustCompile(`^[a-z0-9.-]+$`)
var actorRe = regexp.MustCompile(`^[A-Za-z0-9_.@-]*$`)

// validateFileDomain 单个域名形态校验（入参已 trim）。空串/超长/非法字符/首尾 . -/
// 空标签（连续点）/超长标签 → error（文案直接进 400 message）。
func validateFileDomain(domain string) error {
	switch {
	case domain == "":
		return errors.New("域名为空")
	case len(domain) > maxFileDomainLen:
		return fmt.Errorf("长度 %d 超过 %d", len(domain), maxFileDomainLen)
	case !fileDomainRe.MatchString(domain):
		return errors.New("须为小写域名（[a-z0-9.-]），不含 scheme/端口/路径/空格/大写字母")
	}
	if domain[0] == '.' || domain[0] == '-' || domain[len(domain)-1] == '.' || domain[len(domain)-1] == '-' {
		return errors.New("不能以 . 或 - 开头/结尾")
	}
	labels := strings.Split(domain, ".")
	for _, label := range labels {
		if label == "" {
			return errors.New("不能含空标签（连续的点）")
		}
		if len(label) > maxFileLabelLen {
			return fmt.Errorf("标签 %q 超过 %d 字符", label, maxFileLabelLen)
		}
	}
	// 2026-11-30 独立审计：单标签域名（如 "com"）会放行全部 *.com —— 一个手误等于关掉白名单。
	// 本机回环名 localhost 是 loopback 开发地址，例外放行。
	if len(labels) < 2 && domain != "localhost" {
		return errors.New("单标签域名会放行整个顶级域（至少两段，如 example.com）")
	}
	return nil
}

// normalizeFileDomains 把请求体域名数组归一为去重后的合法集合（保持首次出现顺序）：
// 逐项 trim → 校验（任一非法整体拒绝）→ 去重。数量上限按请求数组长度判。
func normalizeFileDomains(raw []string) ([]string, error) {
	if len(raw) > maxFileDomains {
		return nil, fmt.Errorf("域名数量 %d 超过上限 %d", len(raw), maxFileDomains)
	}
	seen := make(map[string]bool, len(raw))
	out := make([]string, 0, len(raw))
	for i, r := range raw {
		d := strings.TrimSpace(r)
		if err := validateFileDomain(d); err != nil {
			return nil, fmt.Errorf("第 %d 项 %s 非法：%v", i+1, quoteShort(r), err)
		}
		if seen[d] {
			continue
		}
		seen[d] = true
		out = append(out, d)
	}
	return out, nil
}

// quoteShort 错误文案里回显的入参（截断到 64 字节，防超长载荷撑爆 400 message）。
func quoteShort(s string) string {
	if len(s) > 64 {
		s = s[:64] + "…"
	}
	return fmt.Sprintf("%q", s)
}

// fileDomainItem 为白名单一行投影（GET 与 PUT 响应共用）。
type fileDomainItem struct {
	Domain    string `json:"domain"`
	AddedBy   string `json:"addedBy"`
	AddedAtMs int64  `json:"addedAtMs"`
}

// fileDomainItems 行投影（make 保证空时序列化为 [] 而非 null）。
func fileDomainItems(rows []sqlite.AllowedFileDomain) []fileDomainItem {
	items := make([]fileDomainItem, 0, len(rows))
	for _, r := range rows {
		items = append(items, fileDomainItem{Domain: r.Domain, AddedBy: r.AddedBy, AddedAtMs: r.AtMs})
	}
	return items
}

// handleFileDomains 路由派发（GET 列表 / PUT 整体替换；其它方法 405）。
func (s *Server) handleFileDomains(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		s.handleFileDomainsList(w, r)
	case http.MethodPut:
		s.handleFileDomainsPut(w, r)
	default:
		w.Header().Set("Allow", "GET, PUT")
		(&adminError{http.StatusMethodNotAllowed, "METHOD", "仅 GET/PUT"}).write(w)
	}
}

// handleFileDomainsList GET /api/v1/admin/settings/file-domains：全部白名单行（按域名排序）。
func (s *Server) handleFileDomainsList(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	rows, err := s.db.ListAllowedFileDomains(r.Context())
	if err != nil {
		s.storeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"domains": fileDomainItems(rows), "count": len(rows)})
}

// handleFileDomainsPut PUT /api/v1/admin/settings/file-domains：整体替换（幂等）。
// 读现状 → 算差集 → 同事务删除缺席 + 插入新增 + 审计 → 提交；无差集直接回 200 不写。
// 任一域名非法 → 400 且一个字节都不写（整体拒绝，不半应用）。
func (s *Server) handleFileDomainsPut(w http.ResponseWriter, r *http.Request) {
	tok := s.requireAdmin(w, r)
	if tok == nil {
		return
	}
	var req struct {
		Domains []string `json:"domains"`
		Actor   string   `json:"actor"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil || req.Domains == nil || dec.More() {
		(&adminError{http.StatusBadRequest, "INVALID_BODY",
			`请求体须为 {"domains":["a.com",…],"actor":"可选"}（domains 必填，可为空数组=清空白名单）`}).write(w)
		return
	}
	actor := strings.TrimSpace(req.Actor)
	// 2026-11-30 独立审计：actor 会进 addedBy 与服务端日志行，限字符集防日志注入。
	if len(actor) > 64 || !actorRe.MatchString(actor) {
		(&adminError{http.StatusBadRequest, "INVALID_BODY", "actor ≤64 字符，仅 [A-Za-z0-9_.@-]（展示用）"}).write(w)
		return
	}
	if actor == "" {
		actor = "admin"
	}
	domains, err := normalizeFileDomains(req.Domains)
	if err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_FILE_DOMAIN", err.Error()}).write(w)
		return
	}
	ctx := r.Context()
	tx, err := s.db.Tx(ctx)
	if err != nil {
		s.storeError(w, err)
		return
	}
	defer tx.Rollback()
	current, err := s.db.ListAllowedFileDomainsTx(ctx, tx)
	if err != nil {
		s.storeError(w, err)
		return
	}
	want := make(map[string]bool, len(domains))
	for _, d := range domains {
		want[d] = true
	}
	have := make(map[string]bool, len(current))
	for _, c := range current {
		have[c.Domain] = true
	}
	added, removed := []string{}, []string{}
	for _, d := range domains {
		if !have[d] {
			added = append(added, d)
		}
	}
	for _, c := range current {
		if !want[c.Domain] {
			removed = append(removed, c.Domain)
		}
	}
	after := make([]sqlite.AllowedFileDomain, 0, len(domains))
	for _, c := range current {
		if want[c.Domain] {
			after = append(after, c)
		}
	}
	if len(added) == 0 && len(removed) == 0 {
		_ = tx.Rollback()
		writeJSON(w, http.StatusOK, map[string]any{
			"domains": fileDomainItems(after), "count": len(after), "changed": false, "added": added, "removed": removed,
		})
		return
	}
	now := s.now().UTC()
	for _, d := range removed {
		if err := s.db.DeleteAllowedFileDomainTx(ctx, tx, d); err != nil {
			s.storeError(w, err)
			return
		}
	}
	for _, d := range added {
		if err := s.db.PutAllowedFileDomainTx(ctx, tx, d, actor, now); err != nil {
			s.storeError(w, err)
			return
		}
		after = append(after, sqlite.AllowedFileDomain{Domain: d, AddedBy: actor, AtMs: now.UnixMilli()})
	}
	detail, _ := json.Marshal(map[string]any{
		"added": added, "removed": removed, "actor": actor,
		// by = 管理令牌派生身份（"admin-token:" + hash 前 16）：请求体 actor 只是展示后缀，
		// 审计里的操作者不可由请求体伪造——与提交面/决议面同纪律（P0-3）。
		"by":    scopedIdentity("admin-token:", tok.TokenHash, ""),
		"count": len(domains),
	})
	if err := s.db.InsertAudit(ctx, tx, auditKindFileDomainAllowlist, "domains", string(detail), now); err != nil {
		s.storeError(w, err)
		return
	}
	if err := tx.Commit(); err != nil {
		s.storeError(w, err)
		return
	}
	sort.Slice(after, func(i, j int) bool { return after[i].Domain < after[j].Domain })
	s.log.Printf("admin: file_domain_allowlist 变更（added=%d removed=%d count=%d actor=%s）", len(added), len(removed), len(after), actor)
	writeJSON(w, http.StatusOK, map[string]any{
		"domains": fileDomainItems(after), "count": len(after), "changed": true, "added": added, "removed": removed,
	})
}
