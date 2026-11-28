// 批量执行合同管理面（T3.7，docs/17-ITERATION-DESIGN.md §1；M1+M2）：
// 建批/行编辑/批次聚合读/逐行提交/批次取消。语义边界（v3 规格 §13.1）：
// 一批（batchId）聚合多行（childKey），每行一条独立指令、独立受理、独立回执；
// **不做**跨设备原子串行、不承诺整批全成/全败——部分失败不回滚已受理行。
// 行幂等：每行经统一管线 Submit，幂等四元组 = tenant|batch-original-actor|batch.row|batchId:childKey
// ——同一行携原 childKey 重试 = 幂等重放返回原 commandId，变参 409；
// 受理后行载荷不可变（改参须删旧增新换 childKey，防审批后偷换参数）。
package admin

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"

	"cn.worktool.open/server/internal/scheduler"
	sqlitestore "cn.worktool.open/server/internal/store/sqlite"
	"cn.worktool.open/server/internal/wire"
)

// batchRowsCap 单批行数上限（与兼容面 compatMaxList=100 同尺；防单请求爆库）。
const batchRowsCap = 100

// batchChildKeyPattern 行键格式（客户端生成：字母数字._- 1..128——足够承载
// UUID/自增行号，拒空白与分隔符注入幂等键段）。
var batchChildKeyMax = 128

// batchRowDraft 为 rows_json 草稿行（提交方原样登记；行可含待补字段——字段
// 校验按 catalog required 在提交门链统一执行，建批不预判）。
type batchRowDraft struct {
	ChildKey   string          `json:"childKey"`
	Target     string          `json:"target"`
	Type       int             `json:"type"`
	Params     map[string]any  `json:"params,omitempty"`
	Payload    json.RawMessage `json:"payload,omitempty"`
	ApprovalID string          `json:"approvalId,omitempty"`
	DryRun     bool            `json:"dryRun,omitempty"`
	// Receipt 为受理回执指针（提交后追加；权威载荷/状态在 commands 行，
	// 此处只留 commandId/approvalId 指针 + 提交时刻证据，不复制正文）。
	Receipt *batchRowReceipt `json:"receipt,omitempty"`
}

// batchRowReceipt 为行受理回执指针（断网/刷新后凭 batchId+childKey 找回同批次
// 与子任务；state 为提交时口径，现行态以 GET 批次聚合读为准）。
type batchRowReceipt struct {
	CommandID   string `json:"commandId,omitempty"`
	State       string `json:"state"`
	ApprovalID  string `json:"approvalId,omitempty"`
	Replay      bool   `json:"replay,omitempty"`
	SubmittedMs int64  `json:"submittedMs"`
}

// handleBatches POST /api/v1/admin/batches：建批（rows 草稿登记）。重复
// childKey 建批即 409（CHILD_KEY_DUPLICATE）；行数 1..100；note 只存任务名/
// 备注（脱敏纪律，不存正文）。
func (s *Server) handleBatches(w http.ResponseWriter, r *http.Request) {
	tok := s.requireAdminSubmit(w, r)
	if tok == nil {
		return
	}
	var req struct {
		Note string          `json:"note"`
		Rows []batchRowDraft `json:"rows"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 256<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY",
			"请求体解析失败/含未定义字段（须为 {note?, rows:[{childKey,target,type,params|payload,approvalId?,dryRun?}]}）"}).write(w)
		return
	}
	if len(req.Rows) == 0 || len(req.Rows) > batchRowsCap {
		(&adminError{http.StatusBadRequest, "INVALID_ROWS", "rows 必填且 1.." + strconv.Itoa(batchRowsCap) + " 行"}).write(w)
		return
	}
	if len(req.Note) > 128 {
		(&adminError{http.StatusBadRequest, "INVALID_NOTE", "note ≤128 字符（任务名/备注，不存正文）"}).write(w)
		return
	}
	seen := make(map[string]bool, len(req.Rows))
	for i := range req.Rows {
		row := &req.Rows[i]
		if row.Receipt != nil {
			(&adminError{http.StatusBadRequest, "INVALID_BODY", "receipt is server-owned"}).write(w)
			return
		}
		row.ChildKey = strings.TrimSpace(row.ChildKey)
		row.Target = strings.TrimSpace(row.Target)
		row.ApprovalID = strings.TrimSpace(row.ApprovalID)
		if row.ChildKey == "" || len(row.ChildKey) > batchChildKeyMax ||
			strings.ContainsAny(row.ChildKey, "|\x00") {
			(&adminError{http.StatusBadRequest, "INVALID_CHILD_KEY",
				fmt.Sprintf("rows[%d].childKey 必填且 ≤%d 字符（字母数字._-，不含 | 与空白）", i, batchChildKeyMax)}).write(w)
			return
		}
		if seen[row.ChildKey] {
			(&adminError{http.StatusConflict, "CHILD_KEY_DUPLICATE",
				"重复 childKey: " + row.ChildKey + "（行键批次内唯一；重复行由提交方显式合并或保留两行）"}).write(w)
			return
		}
		seen[row.ChildKey] = true
		if row.Target == "" {
			(&adminError{http.StatusBadRequest, "INVALID_TARGET",
				fmt.Sprintf("rows[%d].target 必填（deviceId 或 v1:robotId；行可含待补字段在提交前经 PUT 补齐）", i)}).write(w)
			return
		}
	}
	now := s.now().UTC()
	actor := scopedIdentity("admin-token:", tok.TokenHash, "")
	batchID := wire.NewUUID()
	raw, err := json.Marshal(req.Rows)
	if err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_ROWS", "rows 序列化失败: " + err.Error()}).write(w)
		return
	}
	if err := s.db.InsertBatch(r.Context(), sqlitestore.Batch{
		BatchID: batchID, Tenant: "default", Actor: actor, Note: strings.TrimSpace(req.Note),
		RowsJSON: string(raw), RowCount: len(req.Rows), Status: "open", CreatedAt: now,
	}); err != nil {
		s.storeError(w, err)
		return
	}
	_ = s.db.InsertAudit(r.Context(), nil, "admin_batch_created", batchID,
		fmt.Sprintf("rows=%d note=%q actor=%s", len(req.Rows), req.Note, actor), now)
	rows := make([]map[string]any, 0, len(req.Rows))
	for _, row := range req.Rows {
		rows = append(rows, map[string]any{"childKey": row.ChildKey, "state": "unsubmitted"})
	}
	writeJSON(w, http.StatusCreated, map[string]any{
		"batchId": batchID, "status": "open", "rowCount": len(req.Rows), "rows": rows,
	})
}

// parseBatchRows 解码 rows_json（损坏 → 500：影子丢失可由重放重建，但绝不
// 静默忽略行——对账口径宁停不错）。
func parseBatchRows(raw string) ([]batchRowDraft, error) {
	var rows []batchRowDraft
	if err := json.Unmarshal([]byte(raw), &rows); err != nil {
		return nil, fmt.Errorf("batches: rows_json 损坏: %w", err)
	}
	return rows, nil
}

// batchRowState 行现行态投影（终态名优先；awaiting_approval 无 commands 行，
// 以回执指针为准；unsubmitted = 草稿未提交）。
func batchRowState(row batchRowDraft, cmd *sqlitestore.Command) string {
	if cmd == nil {
		if row.Receipt == nil {
			return "unsubmitted"
		}
		return row.Receipt.State
	}
	if cmd.TerminalState.Valid && cmd.TerminalState.String != "" {
		return cmd.TerminalState.String
	}
	return cmd.State
}

// batchListDefaultLimit / batchListMaxLimit 列表分页尺度（管理台列表页；
// 根投影不含行级回执——行级现行态以 GET /batches/{batchId} 聚合读为准）。
const (
	batchListDefaultLimit = 50
	batchListMaxLimit     = 200
)

// handleBatchesList GET /api/v1/admin/batches?limit=&offset=：批次根列表
// （管理台批次列表页数据面；W3A 接线补缺）。投影批次根字段 + 分页游标；
// status 与详情共用同一读侧推导（batchProjectedStatus：全部行终态 → closed，
// 根行持久值仅 open|submitted）——同源同推导，行级明细以聚合读为准。
func (s *Server) handleBatchesList(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	limit := batchListDefaultLimit
	if v := strings.TrimSpace(r.URL.Query().Get("limit")); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > batchListMaxLimit {
			(&adminError{http.StatusBadRequest, "INVALID_LIMIT",
				"limit 须为 1.." + strconv.Itoa(batchListMaxLimit) + " 的整数"}).write(w)
			return
		}
		limit = n
	}
	offset := 0
	if v := strings.TrimSpace(r.URL.Query().Get("offset")); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 0 {
			(&adminError{http.StatusBadRequest, "INVALID_OFFSET", "offset 须为 >=0 的整数"}).write(w)
			return
		}
		offset = n
	}
	ctx := r.Context()
	rows, err := s.db.QueryDump(ctx, `
SELECT batch_id, COALESCE(note,''), status, row_count, created_ms, rows_json
FROM batches ORDER BY created_ms DESC, rowid DESC LIMIT ? OFFSET ?`, strconv.Itoa(limit), strconv.Itoa(offset))
	if err != nil {
		s.storeError(w, err)
		return
	}
	total := -1
	if trows, terr := s.db.QueryDump(ctx, `SELECT COUNT(*) FROM batches`); terr == nil && len(trows) == 1 {
		if n, perr := strconv.ParseInt(strings.TrimSpace(trows[0][0]), 10, 64); perr == nil {
			total = int(n)
		}
	}
	// 状态与详情同源同推导（batchProjectedStatus）：全部行终态的批次在列表
	// 同样投影 closed——同一实现，杜绝列表/详情口径漂移（W6 独审第 3 项）。
	// rows_json 损坏 → 整表 500（宁停不错，与详情同口径）。
	items := make([]map[string]any, 0, len(rows))
	for _, row := range rows {
		count, _ := strconv.Atoi(strings.TrimSpace(row[3]))
		created, _ := strconv.ParseInt(strings.TrimSpace(row[4]), 10, 64)
		batch := sqlitestore.Batch{
			BatchID: row[0], Note: row[1], Status: row[2], RowsJSON: row[5],
			RowCount: count, CreatedAt: time.UnixMilli(created),
		}
		projected, perr := s.batchProjectedStatus(ctx, batch)
		if perr != nil {
			s.storeError(w, perr)
			return
		}
		items = append(items, map[string]any{
			"batchId": row[0], "note": row[1], "status": projected,
			"rowCount": count, "createdAtMs": created,
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"batches": items, "count": len(items), "offset": offset, "limit": limit,
		"total": total, "hasMore": offset+len(items) < total,
		"noteSemantics": "列表 status 与详情共用同一行级终态推导（全部行终态即 closed；根行持久值仅 open|submitted）；行级现行态/摘要以 GET /api/v1/admin/batches/{batchId} 聚合读为准（未知不并入失败）",
	})
}

// handleBatchGet GET /api/v1/admin/batches/{batchId}：批次聚合读（行清单 +
// 各行现行态 + 摘要计数）。未知项保持未知，不并入失败（v3 规格 §13.1）。
func (s *Server) handleBatchGet(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	batchID := r.PathValue("batchId")
	ctx := r.Context()
	batch, ok, err := s.db.GetBatch(ctx, batchID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok {
		(&adminError{http.StatusNotFound, "BATCH_NOT_FOUND", "批次 " + batchID + " 不存在"}).write(w)
		return
	}
	rows, err := parseBatchRows(batch.RowsJSON)
	if err != nil {
		s.storeError(w, err)
		return
	}
	byChild := map[string]sqlitestore.Command{}
	cmds, err := s.db.BatchCommands(ctx, batchID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	for _, c := range cmds {
		byChild[c.ChildKey] = c
	}
	summary := map[string]int{
		"succeeded": 0, "failed": 0, "unknown": 0, "queued": 0,
		"awaitingApproval": 0, "unsubmitted": 0, "inFlight": 0,
	}
	items := make([]map[string]any, 0, len(rows))
	allTerminal := len(rows) > 0
	for _, row := range rows {
		item := map[string]any{"childKey": row.ChildKey, "target": row.Target, "type": row.Type, "dryRun": row.DryRun}
		// W3A 管理台行编辑回显：草稿字段（params/payload/approvalId）原样投影——
		// PUT 是整行覆写语义，无回显则编辑面只能盲写（静默清空行参数）。
		// rows_json 由 json.Marshal 产生，payload 内嵌 JSON 必然可解。
		if row.Params != nil {
			item["params"] = row.Params
		}
		if len(row.Payload) > 0 {
			item["payload"] = row.Payload
		}
		if row.ApprovalID != "" {
			item["draftApprovalId"] = row.ApprovalID
		}
		if row.Receipt != nil && row.Receipt.SubmittedMs > 0 {
			// 对账证据：最近一次提交尝试时刻（受理门崩溃窗口定位）。
			item["submittedMs"] = row.Receipt.SubmittedMs
		}
		var live *sqlitestore.Command
		if c, ok := byChild[row.ChildKey]; ok {
			live = &c
			item["commandId"] = c.CommandID
			item["revision"] = c.Revision
			item["sortKey"] = c.SortKey
		}
		state := batchRowState(row, live)
		item["state"] = state
		switch state {
		case "succeeded":
			summary["succeeded"]++
		case "failed", "expired", "rejected", "cancelled":
			summary["failed"]++
		case "execution_unknown", "submitting", "submission_unknown":
			summary["unknown"]++ // 未知不并入失败（v3 规格 §13.1 摘要口径）
		case "queued", "created":
			summary["queued"]++
		case "awaiting_approval":
			summary["awaitingApproval"]++
		case "unsubmitted":
			summary["unsubmitted"]++
		case "dispatched", "acked", "running":
			summary["inFlight"]++
		}
		if st, ok := item["state"].(string); ok {
			if !batchStateIsTerminal(st) {
				allTerminal = false
			}
		}
		if live != nil {
			// 逐格回执接线（M2）：最新 exec_result 的设备执行码原值口径（与
			// 指令列表 writeCommandPage 同型，仅本行单条）。
			if orows, oerr := s.db.QueryDump(ctx,
				`SELECT kind, COALESCE(last_error,''), payload FROM outbox WHERE command_id=? ORDER BY id ASC`, live.CommandID); oerr == nil {
				for _, orow := range orows {
					if orow[1] != "" {
						item["lastError"] = orow[1]
					}
					if orow[0] == "exec_result" {
						var payload struct {
							ErrorCode *int `json:"errorCode"`
						}
						if json.Unmarshal([]byte(orow[2]), &payload) == nil && payload.ErrorCode != nil {
							item["errorCode"] = nil
							if *payload.ErrorCode != 0 {
								code := *payload.ErrorCode
								item["errorCode"] = code
							}
						}
					}
				}
			}
		}
		if row.Receipt != nil && row.Receipt.ApprovalID != "" {
			item["approvalId"] = row.Receipt.ApprovalID
		}
		items = append(items, item)
	}
	status := batch.Status
	if status != "closed" && allTerminal {
		status = "closed"
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"batchId": batch.BatchID, "note": batch.Note, "status": status,
		"rowCount": len(rows), "createdAtMs": batch.CreatedAt.UnixMilli(),
		"rows": items, "summary": summary,
		// W5-T1（I-3）：草稿版本指纹投影——行操作（PUT/DELETE 行）If-Match 锚。
		"draftRevision": batchDraftFingerprint(batch.RowsJSON),
		"noteSemantics": "逐行独立受理，不承诺整批全成或全败（v3 规格 §13.1）",
	})
}

// batchStateIsTerminal 行状态终态判定（详情/列表共用——单一实现，杜绝两处
// 口径漂移）。execution_unknown 计终态：外部副作用结果未知不再迁移（§六
// 防倒退——未知不自动重试也不阻塞批次收敛视图）。
func batchStateIsTerminal(state string) bool {
	switch state {
	case "succeeded", "failed", "expired", "rejected", "cancelled", "execution_unknown":
		return true
	}
	return false
}

// batchProjectedStatus 批次状态读侧投影（列表与详情同源同推导）：根行持久
// 值仅 open|submitted（终态由设备事件驱动，无写侧回填 closed）；全部行终态
// 时两处一致投影 closed。rows_json 损坏 → 错误（宁停不错，与详情同口径）。
func (s *Server) batchProjectedStatus(ctx context.Context, batch sqlitestore.Batch) (string, error) {
	rows, err := parseBatchRows(batch.RowsJSON)
	if err != nil {
		return "", err
	}
	if len(rows) == 0 {
		return batch.Status, nil
	}
	cmds, err := s.db.BatchCommands(ctx, batch.BatchID)
	if err != nil {
		return "", err
	}
	byChild := make(map[string]sqlitestore.Command, len(cmds))
	for _, c := range cmds {
		byChild[c.ChildKey] = c
	}
	for _, row := range rows {
		var live *sqlitestore.Command
		if c, ok := byChild[row.ChildKey]; ok {
			live = &c
		}
		if !batchStateIsTerminal(batchRowState(row, live)) {
			return batch.Status, nil
		}
	}
	return "closed", nil
}

// handleBatchRowPut PUT /api/v1/admin/batches/{batchId}/rows/{childKey}：改行
// （仅 open 批、仅未受理草稿行——受理后载荷不可变，改参须删旧增新换 childKey，
// 防审批后偷换参数）。W5-T1（I-3，additive 头不改签名）：可携
// If-Match: <draftRevision>（GET 聚合读投影的草稿版本指纹）——携带且与当前
// 草稿不符 → 409 REVISION_CONFLICT + 当前草稿快照（不静默覆盖）；并发改写
// CAS 失败（ErrBatchRevisionConflict）同回 409 快照；不携带 = 现状语义直通。
func (s *Server) handleBatchRowPut(w http.ResponseWriter, r *http.Request) {
	if s.requireAdminSubmit(w, r) == nil {
		return
	}
	batchID := r.PathValue("batchId")
	childKey := r.PathValue("childKey")
	var req struct {
		Target     string          `json:"target"`
		Type       int             `json:"type"`
		Params     map[string]any  `json:"params"`
		Payload    json.RawMessage `json:"payload"`
		ApprovalID string          `json:"approvalId"`
		DryRun     bool            `json:"dryRun"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		(&adminError{http.StatusBadRequest, "INVALID_BODY",
			"请求体解析失败/含未定义字段（须为 {target,type,params|payload,approvalId?,dryRun}）"}).write(w)
		return
	}
	ctx := r.Context()
	batch, ok, err := s.db.GetBatch(ctx, batchID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok {
		(&adminError{http.StatusNotFound, "BATCH_NOT_FOUND", "批次 " + batchID + " 不存在"}).write(w)
		return
	}
	if batch.Status == "closed" {
		(&adminError{http.StatusConflict, "BATCH_CLOSED", "批次已关闭（全部行终态），不可编辑"}).write(w)
		return
	}
	rows, err := parseBatchRows(batch.RowsJSON)
	if err != nil {
		s.storeError(w, err)
		return
	}
	idx := -1
	for i := range rows {
		if rows[i].ChildKey == childKey {
			idx = i
			break
		}
	}
	if idx < 0 {
		(&adminError{http.StatusNotFound, "ROW_NOT_FOUND", "行 " + childKey + " 不在批次中"}).write(w)
		return
	}
	if _, exists, e := s.db.CommandByChildKey(ctx, batchID, childKey); e != nil {
		s.storeError(w, e)
		return
	} else if exists {
		(&adminError{http.StatusConflict, "ROW_IMMUTABLE", "row already admitted"}).write(w)
		return
	}
	if batchRowImmutable(rows[idx]) {
		(&adminError{http.StatusConflict, "ROW_IMMUTABLE",
			"行 " + childKey + " 已受理（载荷不可变）——改参须删除旧行并新增行（新 childKey），防审批后偷换参数；门拒绝行（rejected）可修复后编辑重试"}).write(w)
		return
	}
	// I-3：携 If-Match 且与当前草稿指纹不符 → 409 + 当前草稿快照（本地编辑
	// 已保留由管理台呈现，服务端不合并、不静默覆盖）。
	if expect, has := ifMatchDraft(r); has && expect != batchDraftFingerprint(batch.RowsJSON) {
		s.writeBatchRevisionConflict(w, batchID, batch)
		return
	}
	rows[idx].Target = strings.TrimSpace(req.Target)
	rows[idx].Type = req.Type
	rows[idx].Params = req.Params
	rows[idx].Payload = req.Payload
	rows[idx].ApprovalID = strings.TrimSpace(req.ApprovalID)
	rows[idx].DryRun = req.DryRun
	if rows[idx].Target == "" {
		(&adminError{http.StatusBadRequest, "INVALID_TARGET", "target 必填（deviceId 或 v1:robotId）"}).write(w)
		return
	}
	if err := s.updateBatchRows(ctx, batchID, batch.RowsJSON, rows, batch.Status); err != nil {
		// 读-改-写窗口内草稿被并发变更（CAS 0 行生效）→ 409 快照（I-3 同模式；
		// 此前 blanket 500 STORE 改为显式乐观锁冲突——调用方读回后重试）。
		if errors.Is(err, sqlitestore.ErrBatchRevisionConflict) {
			if cur, ok2, gerr := s.db.GetBatch(ctx, batchID); gerr == nil && ok2 {
				s.writeBatchRevisionConflict(w, batchID, cur)
				return
			}
		}
		s.storeError(w, err)
		return
	}
	_ = s.db.InsertAudit(ctx, nil, "admin_batch_row_edited", batchID,
		"childKey="+childKey+"（草稿行编辑，未受理）", s.now().UTC())
	writeJSON(w, http.StatusOK, map[string]any{"batchId": batchID, "childKey": childKey, "state": "unsubmitted"})
}

// updateBatchRows compares the exact persisted draft. Never merge stale payloads
// with newer receipt pointers: losing this CAS means the caller must read back.
func (s *Server) updateBatchRows(ctx context.Context, batchID, expected string, rows []batchRowDraft, status string) error {
	raw, err := json.Marshal(rows)
	if err != nil {
		return err
	}
	tx, err := s.db.Tx(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err = s.db.UpdateBatchRowsCASTx(ctx, tx, batchID, expected, string(raw), len(rows), status); err != nil {
		return err
	}
	return tx.Commit()
}

// ---- W5-T1（M3-1 批量编辑器）：草稿版本乐观锁（I-3）+ DELETE 草稿行（I-2）----

// batchDraftFingerprint 草稿版本指纹（rows_json 的 SHA-256 前 16 位十六进制）：
// GET 聚合读投影为 draftRevision，行操作（PUT/DELETE 行）可携 If-Match 该值——
// 携带且与当前草稿不符 → 409 REVISION_CONFLICT + 当前草稿快照（与队列行
// If-Match: <revision> 同模式，docs/17 §1.3/§1.5；不携带 = 现状语义直通）。
// 指纹为内容导出值而非计数器：与既有 rows_json CAS（UpdateBatchRowsCASTx）
// 同一事实源，无需迁移加列；只读不推进，任何草稿写（建批后 PUT 行/提交回执
// 登记/删行）内容变化即变。
func batchDraftFingerprint(rowsJSON string) string {
	sum := sha256.Sum256([]byte(rowsJSON))
	return hex.EncodeToString(sum[:])[:16]
}

// ifMatchDraft 解析可选请求头 If-Match: <draftRevision>（16 位十六进制草稿
// 指纹）。形态不符按未携带处理（additive：不新增拒绝面，与 ifMatchRevision
// 同尺）；未携带（ok=false）= 现状语义。
func ifMatchDraft(r *http.Request) (string, bool) {
	v := strings.TrimSpace(r.Header.Get("If-Match"))
	v = strings.Trim(v, `"`)
	if len(v) != 16 {
		return "", false
	}
	for _, c := range v {
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return "", false
		}
	}
	return v, true
}

// batchDraftSnapshot 当前草稿快照投影（409 REVISION_CONFLICT 响应体）：
// 管理台据此呈现「该行已被其他操作变更」+ 刷新/放弃两键（不静默覆盖）。
func batchDraftSnapshot(batchID string, batch sqlitestore.Batch) map[string]any {
	return map[string]any{
		"batchId": batchID, "draftRevision": batchDraftFingerprint(batch.RowsJSON),
		"rowCount": batch.RowCount, "status": batch.Status,
	}
}

// writeBatchRevisionConflict 409 REVISION_CONFLICT + 当前草稿快照（I-3 与
// writeRevisionConflict 同模式——队列行为 commandId/state/revision/sortKey，
// 批草稿行为 batchId/draftRevision/rowCount/status）。
func (s *Server) writeBatchRevisionConflict(w http.ResponseWriter, batchID string, batch sqlitestore.Batch) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusConflict)
	_ = json.NewEncoder(w).Encode(map[string]any{
		"error": "REVISION_CONFLICT",
		"message": fmt.Sprintf("批次草稿已被其他操作变更（draftRevision=%s，rowCount=%d；本地编辑已保留，请刷新后重试或放弃，不静默覆盖）",
			batchDraftFingerprint(batch.RowsJSON), batch.RowCount),
		"batchId": batchID, "draftRevision": batchDraftFingerprint(batch.RowsJSON),
		"rowCount": batch.RowCount, "status": batch.Status,
	})
}

// batchRowImmutable 草稿行不可变判定（PUT/DELETE 共用同一口径）：已受理
// （commands 行在）或回执指针指向受理门内/审批中/未知（submitting/
// submission_unknown/awaiting_approval/有 commandId）——受理后载荷不可变，
// 改参须删旧增新换 childKey，防审批后偷换参数；受理门崩溃窗口行只读对账。
func batchRowImmutable(row batchRowDraft) bool {
	if rec := row.Receipt; rec != nil {
		return rec.CommandID != "" || rec.State == "awaiting_approval" ||
			rec.State == "submitting" || rec.State == "submission_unknown"
	}
	return false
}

// handleBatchRowDelete DELETE /api/v1/admin/batches/{batchId}/rows/{childKey}
// （I-2，M3-1 立卡补齐——docs/17 §1.4 表未列、编辑器需要）：删**未提交草稿行**。
// 语义边界：仅 open 批；已受理行 409 ROW_IMMUTABLE（对齐 PUT 行口径——删除
// 只删草稿，不取消已受理行）；受理门未知行同拒（claim 只读对账纪律）。
// 可携 If-Match: <draftRevision>（I-3 同模式：过期 → 409 + 当前草稿快照，
// 零副作用；不携带 = 现状语义直通）。owner 审计（admin_batch_row_deleted，
// 记录操作者身份）与 rows_json CAS 更新**同一事务**——CAS 失败事务回滚时审计
// 一并回滚，不存在「已删行无审计」或「有审计未删行」中间态。幂等：重复删除
// 已删行 → 404 ROW_NOT_FOUND（行已不在草稿，无新副作用、不再落审计）。
func (s *Server) handleBatchRowDelete(w http.ResponseWriter, r *http.Request) {
	tok := s.requireAdminSubmit(w, r)
	if tok == nil {
		return
	}
	batchID := r.PathValue("batchId")
	childKey := r.PathValue("childKey")
	ctx := r.Context()
	// 前置读（非事务）：守卫分类 + If-Match 预检。写侧以事务内重读 + rows_json
	// CAS 收口（读改写竞态由 CAS 兜底 → 409 快照，绝不盲覆盖）。
	batch, ok, err := s.db.GetBatch(ctx, batchID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok {
		(&adminError{http.StatusNotFound, "BATCH_NOT_FOUND", "批次 " + batchID + " 不存在"}).write(w)
		return
	}
	// closed 判定用读侧投影（batchProjectedStatus——与列表/详情同源同推导；根行
	// 持久值仅 open|submitted，closed 从不回写根行）。
	projected, perr := s.batchProjectedStatus(ctx, batch)
	if perr != nil {
		s.storeError(w, perr)
		return
	}
	if projected == "closed" {
		(&adminError{http.StatusConflict, "BATCH_CLOSED", "批次已关闭（全部行终态），不可编辑"}).write(w)
		return
	}
	rows, err := parseBatchRows(batch.RowsJSON)
	if err != nil {
		s.storeError(w, err)
		return
	}
	idx := -1
	for i := range rows {
		if rows[i].ChildKey == childKey {
			idx = i
			break
		}
	}
	if idx < 0 {
		(&adminError{http.StatusNotFound, "ROW_NOT_FOUND",
			"行 " + childKey + " 不在批次草稿中（可能已被删除——重复删除按已删除处理，无新副作用）"}).write(w)
		return
	}
	if _, exists, e := s.db.CommandByChildKey(ctx, batchID, childKey); e != nil {
		s.storeError(w, e)
		return
	} else if exists || batchRowImmutable(rows[idx]) {
		(&adminError{http.StatusConflict, "ROW_IMMUTABLE",
			"行 " + childKey + " 已受理或受理结果未知（载荷不可变、不可删除）——删除只删未提交草稿行；对账行只读刷新，确认未受理需重发时用新 childKey 新建行"}).write(w)
		return
	}
	if expect, has := ifMatchDraft(r); has && expect != batchDraftFingerprint(batch.RowsJSON) {
		s.writeBatchRevisionConflict(w, batchID, batch)
		return
	}
	remaining := append(rows[:idx:idx], rows[idx+1:]...)
	raw, err := json.Marshal(remaining)
	if err != nil {
		s.storeError(w, err)
		return
	}
	actor := scopedIdentity("admin-token:", tok.TokenHash, "")
	tx, err := s.db.Tx(ctx)
	if err != nil {
		s.storeError(w, err)
		return
	}
	defer tx.Rollback()
	// 事务内重读：行集与前置读一致才 CAS（期间被并发改 → 按乐观锁冲突回快照）。
	cur, ok, err := s.db.GetBatchTx(ctx, tx, batchID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok {
		(&adminError{http.StatusNotFound, "BATCH_NOT_FOUND", "批次 " + batchID + " 不存在"}).write(w)
		return
	}
	if cur.RowsJSON != batch.RowsJSON {
		s.writeBatchRevisionConflict(w, batchID, cur)
		return
	}
	if err := s.db.UpdateBatchRowsTx(ctx, tx, batchID, string(raw), len(remaining), cur.Status); err != nil {
		s.storeError(w, err)
		return
	}
	// owner 审计同事务：删除者身份 + 行键 + 删后行数（对账证据）。
	if err := s.db.InsertAudit(ctx, tx, "admin_batch_row_deleted", batchID,
		fmt.Sprintf("childKey=%s rowsAfter=%d actor=%s（未提交草稿行删除，与 rows_json 更新同事务）", childKey, len(remaining), actor), s.now().UTC()); err != nil {
		s.storeError(w, err)
		return
	}
	if err := tx.Commit(); err != nil {
		s.storeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"batchId": batchID, "childKey": childKey, "state": "deleted",
		"rowCount": len(remaining), "draftRevision": batchDraftFingerprint(string(raw)),
	})
}

// handleBatchSubmit POST /api/v1/admin/batches/{batchId}/submit[?only=k1,k2]：
// 逐行走既有 Submit 门链（幂等/熔断/审批/白名单/限速/风险冻结全链复用，非旁路）。
// 每行独立受理；响应逐行 {childKey, commandId, state, replay, approvalId?,
// errorCode?, message?}；部分失败不回滚已受理行。?only= 显式「仅提交已选行」
// （未选行保留草稿并显示未提交）。
func (s *Server) handleBatchSubmit(w http.ResponseWriter, r *http.Request) {
	tok := s.requireAdminSubmit(w, r)
	if tok == nil {
		return
	}
	batchID := r.PathValue("batchId")
	ctx := r.Context()
	batch, ok, err := s.db.GetBatch(ctx, batchID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok {
		(&adminError{http.StatusNotFound, "BATCH_NOT_FOUND", "批次 " + batchID + " 不存在"}).write(w)
		return
	}
	if batch.Status == "closed" {
		(&adminError{http.StatusConflict, "BATCH_CLOSED", "批次已关闭（全部行终态），无需再提交"}).write(w)
		return
	}
	rows, err := parseBatchRows(batch.RowsJSON)
	if err != nil {
		s.storeError(w, err)
		return
	}
	only := map[string]bool{}
	if v := strings.TrimSpace(r.URL.Query().Get("only")); v != "" {
		for _, k := range strings.Split(v, ",") {
			k = strings.TrimSpace(k)
			if k != "" {
				only[k] = true
			}
		}
	}
	actor := batch.Actor // Stable admission identity across administrative sessions.
	saveRows := func() error {
		if e := s.updateBatchRows(ctx, batchID, batch.RowsJSON, rows, batch.Status); e != nil {
			return e
		}
		raw, _ := json.Marshal(rows)
		batch.RowsJSON = string(raw)
		return nil
	}
	results := make([]map[string]any, 0, len(rows))
	anyAccepted := false
	for i := range rows {
		row := &rows[i]
		if len(only) > 0 && !only[row.ChildKey] {
			continue
		}
		res := map[string]any{"childKey": row.ChildKey}
		// Commands are authoritative even if a crash lost the JSON receipt write.
		if cmd, exists, e := s.db.CommandByChildKey(ctx, batchID, row.ChildKey); e != nil {
			s.storeError(w, e)
			return
		} else if exists {
			row.Receipt = &batchRowReceipt{CommandID: cmd.CommandID, State: cmd.State}
			res["commandId"], res["state"], res["replay"] = cmd.CommandID, batchRowState(*row, &cmd), true
			results = append(results, res)
			anyAccepted = true
			continue
		}
		if row.Receipt != nil && row.Receipt.CommandID != "" {
			s.storeError(w, errors.New("batch receipt has no matching command"))
			return
		}
		if row.Receipt != nil && (row.Receipt.State == "submitting" || row.Receipt.State == "submission_unknown") {
			res["state"], res["message"] = "submission_unknown", "no matching command confirmed; inspect original admission, do not resubmit"
			results = append(results, res)
			continue
		}
		if row.Receipt != nil && row.Receipt.State == "awaiting_approval" {
			approval, exists, e := s.db.GetApproval(ctx, row.Receipt.ApprovalID)
			if e != nil {
				s.storeError(w, e)
				return
			}
			if !exists || approval.Status != "approved" {
				res["state"], res["approvalId"], res["replay"] = "awaiting_approval", row.Receipt.ApprovalID, true
				results = append(results, res)
				continue
			}
			row.ApprovalID = row.Receipt.ApprovalID // Original immutable payload goes through normal approval binding.
		}
		payload, perr := batchRowPayload(row)
		if perr != nil {
			res["state"], res["errorCode"], res["message"] = "rejected", "INVALID_PAYLOAD", perr.Error()
			results = append(results, res)
			continue
		}
		// 目标归一 + 设备暂停门（与单发提交门同尺）。
		resolvedTarget := row.Target
		if dev, dok, derr := s.resolveDeviceForTarget(ctx, row.Target); derr == nil && dok {
			if dev.Status == "paused" {
				res["state"], res["errorCode"] = "rejected", "DEVICE_PAUSED"
				res["message"] = "设备 " + dev.DeviceID + " 已被管理面暂停（恢复后再提交）"
				results = append(results, res)
				continue
			}
			resolvedTarget = dev.DeviceID
		} else if derr != nil {
			s.storeError(w, derr)
			return
		}
		// Durable reservation prevents a concurrent editor from replacing the
		// payload after this snapshot but before command admission. An interrupted
		// reservation is unknown, never reported as unsubmitted or editable.
		row.Receipt = &batchRowReceipt{State: "submitting", ApprovalID: row.ApprovalID, SubmittedMs: s.now().UTC().UnixMilli()}
		if e := saveRows(); e != nil {
			s.storeError(w, e)
			return
		}
		submitted, serr := s.pipeline.Submit(ctx, scheduler.SubmitRequest{
			Tenant: "default", Actor: actor, Operation: "batch.row", Key: batchID + ":" + row.ChildKey,
			Target: resolvedTarget, CommandType: row.Type, Payload: payload,
			ApprovalID: row.ApprovalID, DryRun: row.DryRun,
			BatchID: batchID, ChildKey: row.ChildKey,
		})
		now := s.now().UTC()
		if serr != nil {
			var ge *scheduler.GuardError
			if errors.As(serr, &ge) && ge.Code == scheduler.ErrCodeApprovalNeeded {
				row.Receipt = &batchRowReceipt{
					State: "awaiting_approval", ApprovalID: submitted.ApprovalID, SubmittedMs: now.UnixMilli(),
				}
				res["state"], res["approvalId"] = "awaiting_approval", submitted.ApprovalID
				results = append(results, res)
				continue
			}
			// 管线门拒绝（E02/风控/幂等冲突等）：受理失败回执留痕（摘要计失败、
			// 可修复后重试；行仍可编辑——未受理载荷未冻结）。
			state := "submission_unknown"
			message := "submission outcome unknown; inspect this batch and original row before any explicit retry"
			if scheduler.IsDefiniteSubmissionRejection(serr) {
				state = "rejected"
				message = serr.Error()
			}
			row.Receipt = &batchRowReceipt{State: state, ApprovalID: row.ApprovalID, SubmittedMs: now.UnixMilli()}
			res["state"], res["message"] = state, message
			results = append(results, res)
			continue
		}
		row.Receipt = &batchRowReceipt{
			CommandID: submitted.CommandID, State: submitted.State,
			Replay: submitted.Replay, SubmittedMs: now.UnixMilli(),
		}
		res["commandId"], res["state"], res["replay"] = submitted.CommandID, submitted.State, submitted.Replay
		results = append(results, res)
		anyAccepted = true
	}
	status := batch.Status
	if anyAccepted && status == "open" {
		status = "submitted"
	}
	if err := s.updateBatchRows(ctx, batchID, batch.RowsJSON, rows, status); err != nil {
		s.storeError(w, err)
		return
	}
	accepted, rejected, unknown := 0, 0, 0
	for _, res := range results {
		if res["state"] == "rejected" {
			rejected++
		} else if res["state"] == "submission_unknown" || res["state"] == "submitting" {
			unknown++
		} else {
			accepted++
		}
	}
	_ = s.db.InsertAudit(ctx, nil, "admin_batch_submitted", batchID,
		fmt.Sprintf("attempted=%d accepted=%d rejected=%d actor=%s（逐行独立受理，部分失败不回滚）", len(results), accepted, rejected, actor), s.now().UTC())
	writeJSON(w, http.StatusOK, map[string]any{
		"batchId": batchID, "status": status, "results": results,
		"attempted": len(results), "accepted": accepted, "rejected": rejected, "unknown": unknown,
		"partialAcceptance": rejected > 0 && accepted > 0,
	})
}

// batchRowPayload 行载荷合成（payload 优先；缺 type 注入行 type——与单发提交
// 同式 CR ADM-2）。
func batchRowPayload(row *batchRowDraft) (string, error) {
	if len(row.Payload) > 0 {
		var probe map[string]json.RawMessage
		// 字面量 null 能被成功解码成 nil map，随后对 nil map 赋值会 panic（与 console.go 单发提交同款，
		// 2026-11-28 独立审计发现批次路径漏修）。
		if err := json.Unmarshal(row.Payload, &probe); err != nil {
			return "", fmt.Errorf("payload 须为 JSON 对象: %w", err)
		}
		if probe == nil {
			// 两分支分开报错：合并成一个 %w 会在 nil 错误上渲染成 %!w(<nil>) 并原样进管理台的行错误（2026-11-28 独立审计）。
			return "", errors.New("payload 须为 JSON 对象（字面量 null 不是对象）")
		}
		if _, hasType := probe["type"]; !hasType {
			probe["type"], _ = json.Marshal(row.Type)
			raw, err := json.Marshal(probe)
			if err != nil {
				return "", err
			}
			return string(raw), nil
		}
		return string(row.Payload), nil
	}
	obj := map[string]any{"type": row.Type}
	for k, v := range row.Params {
		obj[k] = v
	}
	raw, err := json.Marshal(obj)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

// handleBatchCancel POST /api/v1/admin/batches/{batchId}/cancel：批次取消
// （逐行可取消性探测）。仅 queued 行可 E04 取消（101018 回执同事务）；运行中/
// 未知/终态行如实报告「未取消」，不宣称全部停止（v3 规格 §13.1）。
func (s *Server) handleBatchCancel(w http.ResponseWriter, r *http.Request) {
	if s.requireAdmin(w, r) == nil {
		return
	}
	batchID := r.PathValue("batchId")
	ctx := r.Context()
	batch, ok, err := s.db.GetBatch(ctx, batchID)
	if err != nil {
		s.storeError(w, err)
		return
	}
	if !ok {
		(&adminError{http.StatusNotFound, "BATCH_NOT_FOUND", "批次 " + batchID + " 不存在"}).write(w)
		return
	}
	rows, err := parseBatchRows(batch.RowsJSON)
	if err != nil {
		s.storeError(w, err)
		return
	}
	results := make([]map[string]any, 0, len(rows))
	cancelled := 0
	for _, row := range rows {
		res := map[string]any{"childKey": row.ChildKey}
		cmd, exists, e := s.db.CommandByChildKey(ctx, batchID, row.ChildKey)
		if e != nil {
			s.storeError(w, e)
			return
		}
		if !exists {
			state := "unsubmitted"
			if row.Receipt != nil {
				state = row.Receipt.State
				if state == "submitting" {
					state = "submission_unknown"
				}
			}
			res["cancelled"], res["state"] = false, state
			if row.Receipt != nil && row.Receipt.ApprovalID != "" {
				res["approvalId"] = row.Receipt.ApprovalID
			}
			results = append(results, res)
			continue
		}
		out := s.cancelQueuedOne(ctx, cmd.CommandID)
		switch out.Status {
		case "cancelled":
			cancelled++
			res["cancelled"], res["state"], res["commandId"] = true, "cancelled", cmd.CommandID
		case "not_queued", "not_found":
			res["cancelled"], res["commandId"] = false, cmd.CommandID
			if out.State != "" {
				res["state"] = out.State
			} else {
				res["state"] = "unknown"
			}
			res["reason"] = "行不在排队态（运行中/未知/终态不可取消，如实报告未取消）"
		default:
			res["cancelled"], res["state"], res["reason"] = false, "failed", out.Error
		}
		results = append(results, res)
	}
	_ = s.db.InsertAudit(ctx, nil, "admin_batch_cancelled", batchID,
		fmt.Sprintf("rows=%d cancelled=%d（仅 queued 可取消；未取消行如实报告）", len(results), cancelled), s.now().UTC())
	writeJSON(w, http.StatusOK, map[string]any{
		"batchId": batchID, "results": results, "cancelled": cancelled, "notCancelled": len(results) - cancelled,
	})
}
