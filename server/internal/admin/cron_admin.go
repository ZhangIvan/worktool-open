// cron 定时任务管理面（W-ops 审计项①）：把 internal/scheduler 已有 cron 内核
// （CreateCronJob/TickCron/启停）接到管理台——列表/创建（含 cron 表达式校验与
// next 触发预览）/启停/删除。复用 scheduler 公开导出面，不在本包重写调度语义；
// 写操作落审计（cron 内核侧已留痕 cron_job_created/enabled/disabled/deleted）。
//
// 纪律：
//   - 全部端点 requireAdmin（与 console.go 同面）；
//   - 创建走 scheduler.CreateCronJob（L2 须绑定常设审批、表达式 5 字段解析、
//     payload 与单发指令同一校验——全链复用，不旁路）；
//   - 管理面创建**不暴露 riskClass 入参**：CreateCronJob 的 RiskClass 空值 =
//     按类型分级（未登记类型 L2 fail-closed，FR-53 裁决②）——显式传级可把高危
//     类型强制降级绕过审批门，故本面恒空（请求体携带 riskClass 直接拒绝）。
package admin

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	"cn.worktool.open/server/internal/store/sqlite"
)

// cronPreviewLimitDefault/Max 为触发预览条数（创建响应与独立预览端点共用）。
const (
	cronPreviewLimitDefault = 5
	cronPreviewLimitMax     = 10
)

// adminCronJobRow 为 cron 任务列表投影（lastResult = 最近触发指令的终态投影）。
type adminCronJobRow struct {
	Admission   *sqlite.CronOccurrenceView `json:"admission,omitempty"`
	JobID       string                     `json:"jobId"`
	Name        string                     `json:"name"`
	Target      string                     `json:"target"`
	Type        int                        `json:"type"`
	CronExpr    string                     `json:"cronExpr"`
	RiskClass   string                     `json:"riskClass"`
	ApprovalID  string                     `json:"approvalId"`
	Enabled     bool                       `json:"enabled"`
	LastFireMs  int64                      `json:"lastFireMs"` // 0 = 从未触发
	LastCommand string                     `json:"lastCommandId"`
	// Timezone 为任务声明时区（T3.8；存量任务 'UTC' = 行为零变化）+ 该区本地
	// 墙钟投影（next_fire 存储恒绝对纪元毫秒，本地墙钟仅展示态）。
	Timezone      string `json:"timezone"`
	NextFireLocal string `json:"nextFireLocal"`
	// LastResult 为最近触发指令状态（终态名优先，未终态=state 原值；空=从未触发）。
	LastResult  string `json:"lastResult"`
	NextFireMs  int64  `json:"nextFireMs"`
	CreatedAtMs int64  `json:"createdAtMs"`
}

// cronJobRow 投影单条（lastResult 经 commands 表回查——cron_jobs 只存
// last_command_id，终态事实源在 commands；行缺失（指令被对账清理）→ 空串）。
func (s *Server) cronJobRow(ctx context.Context, job sqlite.CronJob) adminCronJobRow {
	row := adminCronJobRow{
		JobID: job.JobID, Name: job.Name, Target: job.Target, Type: job.CommandType,
		CronExpr: job.CronExpr, RiskClass: job.RiskClass, ApprovalID: job.ApprovalID,
		Enabled: job.Enabled, LastCommand: job.LastCommandID,
		Timezone: job.Timezone, NextFireMs: job.NextFireAt.UnixMilli(), CreatedAtMs: job.CreatedAt.UnixMilli(),
	}
	if row.Timezone == "" {
		row.Timezone = "UTC"
	}
	if loc, err := time.LoadLocation(row.Timezone); err == nil {
		row.NextFireLocal = job.NextFireAt.In(loc).Format(time.RFC3339)
	} else {
		row.NextFireLocal = job.NextFireAt.UTC().Format(time.RFC3339)
	}
	if job.LastFireAt.Valid {
		row.LastFireMs = job.LastFireAt.Time.UnixMilli()
	}
	if job.LastCommandID != "" {
		if cmd, ok, err := s.db.GetCommand(ctx, job.LastCommandID); err == nil && ok {
			row.LastResult = cmd.State
			if cmd.TerminalState.Valid && cmd.TerminalState.String != "" {
				row.LastResult = cmd.TerminalState.String
			}
		}
	}
	return row
}

// handleCronJobList GET /api/v1/admin/cron-jobs：全部任务列表（enabled /
// last_result / next_fire 逐条投影）。
func (s *Server) handleCronJobList(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	jobs, err := s.pipeline.CronJobs(r.Context())
	if err != nil {
		s.storeError(w, err)
		return
	}
	occurrences, err := s.db.OpenCronOccurrences(r.Context())
	if err != nil {
		s.storeError(w, err)
		return
	}
	byJob := map[string]*sqlite.CronOccurrenceView{}
	for i := range occurrences {
		byJob[occurrences[i].JobID] = &occurrences[i]
	}
	items := make([]adminCronJobRow, 0, len(jobs))
	for _, j := range jobs {
		row := s.cronJobRow(r.Context(), j)
		row.Admission = byJob[j.JobID]
		items = append(items, row)
	}
	writeJSON(w, http.StatusOK, map[string]any{"jobs": items, "count": len(items), "occurrences": occurrences})
}

// adminCronJobCreateRequest 创建请求（payload 优先；否则 {type, ...params} 合成，
// 与 handleCommandSubmit 同式；无 riskClass——见包注释纪律）。Timezone 可选
// （T3.8：空 = UTC 现状兼容；仅命名 IANA 时区，Local/乱串 400）。
type adminCronJobCreateRequest struct {
	Name       string          `json:"name"`
	Target     string          `json:"target"`
	Type       int             `json:"type"`
	Params     map[string]any  `json:"params"`
	Payload    json.RawMessage `json:"payload"`
	CronExpr   string          `json:"cronExpr"`
	ApprovalID string          `json:"approvalId"`
	Actor      string          `json:"actor"`
	Timezone   string          `json:"timezone"`
	// RawMessage distinguishes ABSENT (legacy) from null/empty/invalid (reject).
	IdempotencyKey json.RawMessage `json:"idempotencyKey"`
}

// handleCronJobCreate POST /api/v1/admin/cron-jobs：创建任务。cron 表达式先本地
// 解析（400 快败 + next 触发预览），再走 scheduler.CreateCronJob（L2 审批门/
// payload 校验/审计全链复用）。
func (s *Server) handleCronJobCreate(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	admin := s.requireAdmin(w, r)
	if admin == nil {
		return
	}
	var req adminCronJobCreateRequest
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY",
			"请求体解析失败/含未定义字段（须为 {name,target,type,params|payload,cronExpr,approvalId,actor,timezone?,idempotencyKey?}；不支持 riskClass——恒按类型分级）"}).write(w)
		return
	}
	keyed := len(req.IdempotencyKey) != 0
	var creationKey string
	if keyed {
		if err := json.Unmarshal(req.IdempotencyKey, &creationKey); err != nil {
			s.writeCronCreationError(w, sqlite.ErrCronCreationKeyInvalid)
			return
		}
		if _, err := sqlite.ParseCronCreationKey(creationKey); err != nil {
			s.writeCronCreationError(w, err)
			return
		}
	}
	req.Name = strings.TrimSpace(req.Name)
	req.Target = strings.TrimSpace(req.Target)
	req.CronExpr = strings.TrimSpace(req.CronExpr)
	req.ApprovalID = strings.TrimSpace(req.ApprovalID)
	req.Actor = strings.TrimSpace(req.Actor)
	if req.Actor == "" {
		req.Actor = "admin"
	}
	if req.Name == "" || len(req.Name) > 128 {
		(&adminError{http.StatusBadRequest, "INVALID_NAME", "name 必填且 ≤128 字符"}).write(w)
		return
	}
	if req.Target == "" {
		(&adminError{http.StatusBadRequest, "INVALID_TARGET", "target 必填（deviceId 或 v1:robotId）"}).write(w)
		return
	}
	if req.CronExpr == "" {
		(&adminError{http.StatusBadRequest, "INVALID_CRON_EXPR", "cronExpr 必填（5 字段：min hour dom mon dow）"}).write(w)
		return
	}
	now := s.now().UTC()
	preview, err := scheduler.PreviewCronNexts(req.CronExpr, now, cronPreviewLimitDefault)
	if err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_CRON_EXPR", err.Error()}).write(w)
		return
	}
	// 载荷合成：payload 优先（须为对象）；否则 {type:N, ...params}。
	payload := ""
	if len(req.Payload) > 0 {
		payload = string(req.Payload)
	} else {
		obj := map[string]any{"type": req.Type}
		for k, v := range req.Params {
			obj[k] = v
		}
		raw, merr := json.Marshal(obj)
		if merr != nil {
			(&adminError{http.StatusBadRequest, "INVALID_PAYLOAD", "params 序列化失败: " + merr.Error()}).write(w)
			return
		}
		payload = string(raw)
	}
	in := scheduler.CronJobInput{
		Name: req.Name, Tenant: "default", Actor: req.Actor, Target: req.Target,
		CommandType: req.Type, Payload: payload, CronExpr: req.CronExpr,
		ApprovalID: req.ApprovalID, Timezone: strings.TrimSpace(req.Timezone),
	}
	var job sqlite.CronJob
	var creation sqlite.CronCreationResult
	if keyed {
		creation, err = s.pipeline.CreateIdempotentAuthorizedAdminCronJob(r.Context(), in, admin.TokenHash, creationKey)
	} else {
		job, err = s.pipeline.CreateAuthorizedAdminCronJob(r.Context(), in, admin.TokenHash)
	}
	if err != nil {
		if keyed && s.writeCronCreationError(w, err) {
			return
		}
		if errors.Is(err, sqlite.ErrAdminMutationUnauthorized) {
			s.writeAdminMutationError(w, err)
			return
		}
		var ge *scheduler.GuardError
		if errors.As(err, &ge) {
			// 创建面语义：缺常设审批/参数指纹不一致=创建被拒（非「待审批」流转——
			// cron 任务没有提交即待审批的中继态），统一 403/403 + 门码。
			status := http.StatusForbidden
			if ge.Code == scheduler.ErrCodeApprovalMismatch {
				status = http.StatusConflict
			}
			(&adminError{status, ge.Code, ge.Msg}).write(w)
			return
		}
		// Only validation errors are caller input failures; transaction errors use the fixed STORE response.
		var inputErr *scheduler.CronInputError
		if errors.As(err, &inputErr) {
			(&adminError{http.StatusBadRequest, "INVALID_CRON_INPUT", inputErr.Error()}).write(w)
		} else {
			s.writeAdminMutationError(w, err)
		}
		return
	}

	if keyed {
		s.writeCronCreation(w, r, http.StatusCreated, creation)
		return
	}
	previewMs := make([]int64, 0, len(preview))
	previewUTC := make([]string, 0, len(preview))
	for _, t := range preview {
		previewMs = append(previewMs, t.UnixMilli())
		previewUTC = append(previewUTC, t.UTC().Format(time.RFC3339))
	}
	row := s.cronJobRow(r.Context(), job)
	writeJSON(w, http.StatusCreated, map[string]any{
		"job": row, "nextFireMs": row.NextFireMs,
		"previewMs": previewMs, "previewUtc": previewUTC,
	})
}

// handleCronJobPreview GET /api/v1/admin/cron-jobs/preview?expr=&limit=：表达式
// 预检 + next 触发预览（创建表单先用，不落库）。
func (s *Server) handleCronJobPreview(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	expr := strings.TrimSpace(r.URL.Query().Get("expr"))
	if expr == "" {
		(&adminError{http.StatusBadRequest, "INVALID_CRON_EXPR", "须带 ?expr=（5 字段 cron 表达式）"}).write(w)
		return
	}
	limit := cronPreviewLimitDefault
	if v := r.URL.Query().Get("limit"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 1 && n <= cronPreviewLimitMax {
			limit = n
		}
	}
	preview, err := scheduler.PreviewCronNexts(expr, s.now().UTC(), limit)
	if err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_CRON_EXPR", err.Error()}).write(w)
		return
	}
	nextMs := make([]int64, 0, len(preview))
	nextUTC := make([]string, 0, len(preview))
	for _, t := range preview {
		nextMs = append(nextMs, t.UnixMilli())
		nextUTC = append(nextUTC, t.UTC().Format(time.RFC3339))
	}
	writeJSON(w, http.StatusOK, map[string]any{"cronExpr": expr, "previewMs": nextMs, "previewUtc": nextUTC, "count": len(nextMs)})
}

// handleCronJobEnabled POST /api/v1/admin/cron-jobs/{jobId}/enabled：启停
// （body {enabled: bool}；审计由 scheduler.SetCronJobEnabled 落 cron_job_enabled/
// disabled）。
func (s *Server) handleCronJobEnabled(w http.ResponseWriter, r *http.Request) {
	admin := s.requireAdmin(w, r)
	if admin == nil {
		return
	}
	jobID := r.PathValue("jobId")
	var req struct {
		Enabled *bool `json:"enabled"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil || req.Enabled == nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY", "请求体须为 {enabled: true|false}"}).write(w)
		return
	}
	ctx := r.Context()
	if err := s.pipeline.SetAuthorizedAdminCronJobEnabled(ctx, jobID, *req.Enabled, "admin", admin.TokenHash); err != nil {
		if errors.Is(err, sqlite.ErrNotFound) {
			(&adminError{http.StatusNotFound, "CRON_JOB_NOT_FOUND", "定时任务 " + jobID + " 不存在"}).write(w)
			return
		}
		s.writeAdminMutationError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"jobId": jobID, "enabled": *req.Enabled})
}

// handleCronJobDelete DELETE /api/v1/admin/cron-jobs/{jobId}：删除任务（审计
// cron_job_deleted；历史触发指令行保留）。
func (s *Server) handleCronJobDelete(w http.ResponseWriter, r *http.Request) {
	admin := s.requireAdmin(w, r)
	if admin == nil {
		return
	}
	jobID := r.PathValue("jobId")
	if err := s.pipeline.DeleteAuthorizedAdminCronJob(r.Context(), jobID, "admin", admin.TokenHash); err != nil {
		if errors.Is(err, sqlite.ErrNotFound) {
			(&adminError{http.StatusNotFound, "CRON_JOB_NOT_FOUND", "定时任务 " + jobID + " 不存在"}).write(w)
			return
		}
		s.writeAdminMutationError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"jobId": jobID, "deleted": true})
}

// adminCronJobUpdateRequest 更新请求（W4 L5a，I-11）：部分更新语义——仅传
// 变更字段（nil/缺省 = 不改，置空必填值 400）；无 riskClass（恒按类型分级，
// 与创建面同纪律）。expectedNextFireMs 为可选乐观锁令牌（客户端读到的行版本
// next_fire 毫秒；失配 409——防编辑与 TickCron/并发编辑交错丢更）。
type adminCronJobUpdateRequest struct {
	Name       *string         `json:"name"`
	Target     *string         `json:"target"`
	Type       *int            `json:"type"`
	Params     map[string]any  `json:"params"`
	Payload    json.RawMessage `json:"payload"`
	CronExpr   *string         `json:"cronExpr"`
	ApprovalID *string         `json:"approvalId"`
	Timezone   *string         `json:"timezone"`

	ExpectedNextFireMs int64 `json:"expectedNextFireMs"`
}

// handleCronJobUpdate PUT /api/v1/admin/cron-jobs/{jobId}：更新任务。载荷合成
// 与创建同式（payload 优先；否则 {type:N, ...params}——type 未传时取现行
// type）；timezone 经 v9 校验门（IANA 命名区，拒 Local/乱串）；调度面字段
// （cronExpr/timezone）变更时 next_fire 按新表达式新区重算；审计
// cron_job_updated + admin_cron_job_updated。
func (s *Server) handleCronJobUpdate(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	admin := s.requireAdmin(w, r)
	if admin == nil {
		return
	}
	jobID := r.PathValue("jobId")
	var req adminCronJobUpdateRequest
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY",
			"请求体解析失败/含未定义字段（须为 {name?,target?,type?,params?|payload?,cronExpr?,approvalId?,timezone?,expectedNextFireMs?}；不支持 riskClass——恒按类型分级）"}).write(w)
		return
	}
	patch := scheduler.CronJobPatch{}
	if req.Name != nil {
		v := strings.TrimSpace(*req.Name)
		if v == "" || len(v) > 128 {
			(&adminError{http.StatusBadRequest, "INVALID_NAME", "name 传值必填且 ≤128 字符（置空非部分更新语义；清空须删除任务）"}).write(w)
			return
		}
		patch.Name = &v
	}
	if req.Target != nil {
		v := strings.TrimSpace(*req.Target)
		if v == "" {
			(&adminError{http.StatusBadRequest, "INVALID_TARGET", "target 传值必填（deviceId 或 v1:robotId）"}).write(w)
			return
		}
		patch.Target = &v
	}
	if req.Type != nil {
		v := *req.Type
		patch.CommandType = &v
	}
	if req.CronExpr != nil {
		v := strings.TrimSpace(*req.CronExpr)
		if v == "" {
			(&adminError{http.StatusBadRequest, "INVALID_CRON_EXPR", "cronExpr 传值必填（5 字段：min hour dom mon dow；置空非部分更新语义）"}).write(w)
			return
		}
		patch.CronExpr = &v
	}
	if req.ApprovalID != nil {
		v := strings.TrimSpace(*req.ApprovalID)
		patch.ApprovalID = &v
	}
	if req.Timezone != nil {
		v := strings.TrimSpace(*req.Timezone)
		if _, err := scheduler.ValidateCronTimezone(v); err != nil {
			(&adminError{http.StatusBadRequest, "INVALID_TIMEZONE",
				"timezone 须为命名 IANA 时区（如 Asia/Shanghai）+ UTC；拒 Local（随宿主机漂移不可复现）与不可加载乱串（v9 语义）"}).write(w)
			return
		}
		patch.Timezone = &v
	}
	if req.ExpectedNextFireMs < 0 {
		(&adminError{http.StatusBadRequest, "INVALID_EXPECTED_NEXT", "expectedNextFireMs 须为 ≥0 毫秒（0=不带乐观锁令牌）"}).write(w)
		return
	}
	// 载荷合成：payload 优先（原文透传，校验在 scheduler）；否则 params 合成
	// {type:effType, ...params}——effType = 传入 type 或现行 type（需读行）。
	if len(req.Payload) > 0 {
		v := string(req.Payload)
		patch.Payload = &v
	} else if req.Params != nil {
		effType := 0
		if req.Type != nil {
			effType = *req.Type
		} else if cur, ok, err := s.pipeline.GetCronJob(r.Context(), jobID); err != nil {
			s.storeError(w, err)
			return
		} else if !ok {
			(&adminError{http.StatusNotFound, "CRON_JOB_NOT_FOUND", "定时任务 " + jobID + " 不存在"}).write(w)
			return
		} else {
			effType = cur.CommandType
		}
		obj := map[string]any{"type": effType}
		for k, v := range req.Params {
			obj[k] = v
		}
		raw, merr := json.Marshal(obj)
		if merr != nil {
			(&adminError{http.StatusBadRequest, "INVALID_PAYLOAD", "params 序列化失败: " + merr.Error()}).write(w)
			return
		}
		v := string(raw)
		patch.Payload = &v
	}
	job, changed, err := s.pipeline.UpdateAuthorizedAdminCronJob(r.Context(), jobID, patch, req.ExpectedNextFireMs, admin.TokenHash)
	if err != nil {
		switch {
		case errors.Is(err, sqlite.ErrNotFound):
			(&adminError{http.StatusNotFound, "CRON_JOB_NOT_FOUND", "定时任务 " + jobID + " 不存在"}).write(w)
		case errors.Is(err, scheduler.ErrCronJobConcurrentUpdate):
			(&adminError{http.StatusConflict, "CRON_JOB_CONFLICT",
				"任务行已被并发修改（TickCron 触发推进/并发编辑）；请重读任务后携新 expectedNextFireMs 重试"}).write(w)
		default:
			var ge *scheduler.GuardError
			if errors.As(err, &ge) {
				status := http.StatusForbidden
				if ge.Code == scheduler.ErrCodeApprovalMismatch {
					status = http.StatusConflict
				}
				(&adminError{status, ge.Code, ge.Msg}).write(w)
				return
			}
			var inputErr *scheduler.CronInputError
			if errors.As(err, &inputErr) {
				(&adminError{http.StatusBadRequest, "INVALID_CRON_INPUT", inputErr.Error()}).write(w)
				return
			}
			s.writeAdminMutationError(w, err)
		}
		return
	}
	row := s.cronJobRow(r.Context(), job)
	s.log.Printf("admin: 更新定时任务 %s fields=%v（乐观锁令牌=%t）", jobID, changed, req.ExpectedNextFireMs > 0)
	writeJSON(w, http.StatusOK, map[string]any{
		"job": row, "nextFireMs": row.NextFireMs, "changed": changed,
	})
}
