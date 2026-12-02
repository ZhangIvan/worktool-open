// 批次:批量执行合同(列表 / 新建批次 / 详情抽屉 / 草稿行编辑删行 / 提交 / 取消)。
// 契约源:server/internal/admin/batches_admin.go
//   - GET /batches:列表键 batches,名称键 note,行数 rowCount,状态 open|submitted|closed。
//   - POST /batches:{note?, rows:[{childKey,target,type,params?,approvalId?,dryRun?}]},1..100 行。
//   - GET /batches/{batchId}:聚合详情(行清单、行级现行态、summary、草稿指纹 draftRevision)。
//   - PUT/DELETE /batches/{batchId}/rows/{childKey}:编辑/删除未受理草稿行,携 If-Match:<draftRevision>;
//     乐观锁冲突(409 REVISION_CONFLICT / 412)如实提示「已被他人修改,请刷新」,保留本地编辑不静默覆盖。
import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  cancelBatch,
  createBatch,
  deleteBatchRow,
  getBatch,
  getBatches,
  submitBatch,
  updateBatchRow,
} from '../api/endpoints'
import type { BatchRowDraftInput, UpdateBatchRowBody } from '../api/endpoints'
import type { BatchRow, Loose } from '../api/types'
import { useAuth } from '../state/auth'
import { cmdLabel, stateText, useCatalog } from '../state/catalog'
import { usePolling } from '../state/live'
import { useTarget } from '../state/target'
import { DataTable, Drawer, Freshness, Glyph, KeyValues } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs, shortId, stateGlyph } from '../ui/util'

export const MAX_BATCH_ROWS = 100
export const MAX_BATCH_NOTE = 128
export const MAX_CHILD_KEY = 128

const DEFAULT_ROW_TYPES = [513, 306, 505]

const STATUS_LABEL: Record<string, string> = { open: '待提交', submitted: '已提交', closed: '已关闭' }

const ROW_STATE_LABEL: Record<string, string> = {
  unsubmitted: '未提交草稿',
  queued: '已入队',
  created: '已创建',
  awaiting_approval: '待审批',
  submitting: '受理中',
  submission_unknown: '受理未知(只读对账)',
  execution_unknown: '结果未知(对账中)',
  dispatched: '已下发',
  acked: '已确认',
  running: '执行中',
  succeeded: '成功',
  failed: '失败',
  rejected: '拒收(可修复)',
  expired: '超期',
  cancelled: '已取消',
}

export interface DraftRowForm {
  id: string
  childKey: string
  target: string
  type: number
  paramsText: string
  approvalId: string
  dryRun: boolean
}

export interface BatchDetailRow {
  childKey: string
  target: string
  type: number
  dryRun?: boolean
  params?: Record<string, unknown>
  payload?: unknown
  draftApprovalId?: string
  submittedMs?: number
  commandId?: string
  revision?: number
  sortKey?: number
  state?: string
  errorCode?: number | null
  lastError?: string
  approvalId?: string
  [k: string]: unknown
}

export interface BatchDetailData {
  batchId: string
  note?: string
  status?: string
  rowCount?: number
  createdAtMs?: number
  draftRevision?: string
  noteSemantics?: string
  summary?: Record<string, number>
  rows?: BatchDetailRow[]
  [k: string]: unknown
}

function isPlainObject(v: unknown): v is Record<string, unknown> {
  return !!v && typeof v === 'object' && !Array.isArray(v)
}

/** 校验建批表单(与 batches_admin.go handleBatches 同规则):note ≤128,rows 1..100,childKey 唯一无 | 与空白,target 必填,params 须为 JSON 对象。 */
export function validateBatchDraft(
  note: string,
  rows: DraftRowForm[],
  fallbackTarget: string,
): { errors: string[]; payloadRows: BatchRowDraftInput[] } {
  const errors: string[] = []
  const payloadRows: BatchRowDraftInput[] = []
  if (note.trim().length > MAX_BATCH_NOTE) {
    errors.push(`批次名称/备注不能超过 ${MAX_BATCH_NOTE} 字符`)
  }
  if (rows.length < 1 || rows.length > MAX_BATCH_ROWS) {
    errors.push(`草稿行数量须在 1..${MAX_BATCH_ROWS} 之间(当前 ${rows.length} 行)`)
    return { errors, payloadRows }
  }
  const seen = new Set<string>()
  for (let i = 0; i < rows.length; i++) {
    const r = rows[i]
    const n = i + 1
    const key = r.childKey.trim()
    if (!key) {
      errors.push(`第 ${n} 行:行键(childKey)必填`)
    } else if (key.length > MAX_CHILD_KEY || /[\s|\0]/.test(key)) {
      errors.push(`第 ${n} 行:行键「${key}」非法(须 ≤${MAX_CHILD_KEY} 字符且不含空白与 |)`)
    } else if (seen.has(key)) {
      errors.push(`第 ${n} 行:重复行键「${key}」(批次内必须唯一)`)
    } else {
      seen.add(key)
    }

    const target = (r.target.trim() || fallbackTarget.trim())
    if (!target) {
      errors.push(`第 ${n} 行:目标设备 ID 必填`)
    }

    if (!Number.isInteger(r.type) || r.type <= 0) {
      errors.push(`第 ${n} 行:指令编号非法`)
    }

    let parsed: unknown = {}
    try {
      parsed = JSON.parse(r.paramsText.trim() || '{}')
    } catch {
      errors.push(`第 ${n} 行:参数不是合法 JSON`)
      continue
    }
    if (!isPlainObject(parsed)) {
      errors.push(`第 ${n} 行:参数必须是 JSON 对象`)
      continue
    }

    const approvalId = r.approvalId.trim()
    const out: BatchRowDraftInput = {
      childKey: key,
      target,
      type: r.type,
      params: parsed,
    }
    if (approvalId) out.approvalId = approvalId
    if (r.dryRun) out.dryRun = true
    payloadRows.push(out)
  }
  return { errors, payloadRows }
}

/** 未受理草稿行(含门拒收 rejected 行)在未关闭批次内可编辑/删除;已受理/待审批/未知行载荷不可变。 */
export function isBatchRowEditable(batchStatus: string | undefined, row: BatchDetailRow): boolean {
  if (batchStatus === 'closed') return false
  if (row.commandId) return false
  return row.state === 'unsubmitted' || row.state === 'rejected'
}

/** 识别草稿乐观锁冲突(服务端返回 409 REVISION_CONFLICT,兼容 412 Precondition Failed)。 */
export function isBatchLockConflict(err: unknown): boolean {
  if (!err || typeof err !== 'object') return false
  const e = err as { status?: unknown; code?: unknown }
  if (e.status === 412) return true
  if (e.code === 'REVISION_CONFLICT') return true
  return false
}

function makeDraftRow(seq: number, type: number): DraftRowForm {
  return {
    id: `draft-${seq}-${Math.random().toString(36).slice(2, 7)}`,
    childKey: `row-${seq}`,
    target: '',
    type,
    paramsText: '{}',
    approvalId: '',
    dryRun: false,
  }
}

/** 行参数编辑框初值：有 params 用 params；否则用 payload（对象或原始 JSON 串）。 */
function rowInitialParamsText(row: BatchDetailRow): string {
  if (isPlainObject(row.params)) return JSON.stringify(row.params, null, 2)
  if (isPlainObject(row.payload)) return JSON.stringify(row.payload, null, 2)
  if (typeof row.payload === 'string' && row.payload.trim()) return row.payload
  return '{}'
}

/** 行参数走哪个字段：原行有 params 对象 → params；否则 → payload（服务端两字段独立，改写会改变行形态）。 */
function rowParamsField(row: BatchDetailRow): 'params' | 'payload' {
  return isPlainObject(row.params) ? 'params' : 'payload'
}

function BatchDetailDrawer(props: {
  batchId: string
  onClose: () => void
  onMutated: () => Promise<void>
}) {
  const { batchId, onClose, onMutated } = props
  const toast = useToast()
  const cat = useCatalog()
  const auth = useAuth()
  const [detail, setDetail] = useState<BatchDetailData | null>(null)
  const [loading, setLoading] = useState(true)
  const [loadErr, setLoadErr] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  // 行编辑态
  const [editingKey, setEditingKey] = useState<string | null>(null)
  const [editBaseRevision, setEditBaseRevision] = useState<string | null>(null)
  const [editField, setEditField] = useState<'params' | 'payload'>('params')
  const [editTarget, setEditTarget] = useState('')
  const [editType, setEditType] = useState<number>(DEFAULT_ROW_TYPES[0])
  const [editParamsText, setEditParamsText] = useState('{}')
  const [editApprovalId, setEditApprovalId] = useState('')
  const [editDryRun, setEditDryRun] = useState(false)
  const [editErr, setEditErr] = useState<string | null>(null)

  // 乐观锁冲突态(409 REVISION_CONFLICT / 412):保留本地编辑,不静默覆盖
  const [conflict, setConflict] = useState<{
    message: string
    serverRevision?: string
    action: 'edit' | 'delete'
    childKey: string
  } | null>(null)

  const fetchDetail = useCallback(async () => {
    setLoading(true)
    try {
      const d = (await getBatch(batchId)) as BatchDetailData
      setDetail(d)
      setLoadErr(null)
    } catch (e) {
      setLoadErr(errMessage(e))
    } finally {
      setLoading(false)
    }
  }, [batchId])

  useEffect(() => {
    setDetail(null)
    setEditingKey(null)
    setConflict(null)
    setEditErr(null)
    void fetchDetail()
  }, [fetchDetail])

  const openEdit = (row: BatchDetailRow) => {
    // 乐观锁基线 = 打开编辑时的草稿指纹（不是「最新 detail」）：刷新后若服务端指纹已变，保存按冲突处理（审计 M1）
    setEditBaseRevision(detail?.draftRevision ?? null)
    setEditField(rowParamsField(row))
    setEditingKey(row.childKey)
    setEditTarget(row.target ?? '')
    setEditType(Number(row.type) || DEFAULT_ROW_TYPES[0])
    setEditParamsText(rowInitialParamsText(row))
    setEditApprovalId(row.draftApprovalId ?? row.approvalId ?? '')
    setEditDryRun(Boolean(row.dryRun))
    setEditErr(null)
    setConflict(null)
  }

  const cancelEdit = () => {
    setEditBaseRevision(null)
    setEditingKey(null)
    setEditErr(null)
    setConflict(null)
  }

  const handleSaveRow = async () => {
    if (!editingKey || !detail) return
    const target = editTarget.trim()
    if (!target) {
      setEditErr('目标设备 ID 必填')
      return
    }
    let params: unknown
    try {
      params = JSON.parse(editParamsText.trim() || '{}')
    } catch {
      setEditErr('参数不是合法 JSON')
      return
    }
    if (!isPlainObject(params) && editField === 'params') {
      setEditErr('参数必须是 JSON 对象')
      return
    }
    if (editBaseRevision && detail.draftRevision && editBaseRevision !== detail.draftRevision) {
      // 抽屉刷新过且服务端指纹已前进：本地编辑基于旧基线，直接按冲突处理，不发请求（审计 M1）
      setConflict({ message: '草稿已被他人修改（本地编辑基于旧版本），请刷新后重试', serverRevision: detail.draftRevision, action: 'edit', childKey: editingKey })
      toast.say('批次草稿已被他人修改，请刷新后重试', 'fault')
      return
    }
    setEditErr(null)
    setBusy(true)
    try {
      const body: UpdateBatchRowBody = {
        target,
        type: editType,
        dryRun: editDryRun,
      }
      if (editField === 'params') body.params = params as Record<string, unknown>
      else body.payload = params as Record<string, unknown>
      if (editApprovalId.trim()) body.approvalId = editApprovalId.trim()
      await updateBatchRow(batchId, editingKey, body, editBaseRevision ?? detail.draftRevision, auth.adminToken ?? undefined)
      toast.say(`草稿行 ${editingKey} 已更新`)
      setEditingKey(null)
      setEditBaseRevision(null)
      setConflict(null)
      await fetchDetail()
      await onMutated()
    } catch (e) {
      if (isBatchLockConflict(e)) {
        const body = (e as { body?: Loose }).body
        const rev = typeof body?.draftRevision === 'string' ? body.draftRevision : undefined
        setConflict({
          message: errMessage(e),
          serverRevision: rev,
          action: 'edit',
          childKey: editingKey,
        })
        toast.say('批次草稿已被他人修改，请刷新后重试', 'fault')
      } else {
        const msg = errMessage(e)
        setEditErr(msg)
        toast.say(msg, 'fault')
      }
    } finally {
      setBusy(false)
    }
  }

  const handleDeleteRow = async (row: BatchDetailRow) => {
    if (!detail) return
    if (!confirm(`删除未提交草稿行 ${row.childKey}?`)) return
    setBusy(true)
    try {
      await deleteBatchRow(batchId, row.childKey, detail.draftRevision, auth.adminToken ?? undefined)
      toast.say(`草稿行 ${row.childKey} 已删除`)
      if (editingKey === row.childKey) { setEditingKey(null); setEditBaseRevision(null) }
      setConflict(null)
      await fetchDetail()
      await onMutated()
    } catch (e) {
      if (isBatchLockConflict(e)) {
        const body = (e as { body?: Loose }).body
        const rev = typeof body?.draftRevision === 'string' ? body.draftRevision : undefined
        setConflict({
          message: errMessage(e),
          serverRevision: rev,
          action: 'delete',
          childKey: row.childKey,
        })
        toast.say('批次草稿已被他人修改，请刷新后重试', 'fault')
      } else {
        toast.say(errMessage(e), 'fault')
      }
    } finally {
      setBusy(false)
    }
  }

  const handleBatchOp = async (fn: () => Promise<unknown>, ok: string, confirmText?: string) => {
    if (confirmText && !confirm(confirmText)) return
    setBusy(true)
    try {
      await fn()
      toast.say(ok)
      setEditingKey(null)
      setConflict(null)
      await fetchDetail()
      await onMutated()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const handleConflictRefresh = async () => {
    setConflict(null)
    setEditingKey(null)
    setEditErr(null)
    await fetchDetail()
    await onMutated()
    toast.say('已刷新批次最新草稿，请重新核对')
  }

  const detailRows = Array.isArray(detail?.rows) ? detail!.rows : []
  const sum = detail?.summary ?? {}

  return (
    <Drawer title={`批次 ${shortId(batchId, 10)}`} onClose={onClose}>
      {loadErr && <div className="notice is-fault">批次详情读取失败:{loadErr}</div>}
      {loading && !detail && <div className="skel" style={{ height: 120 }} />}
      {detail && (
        <div data-testid="batch-detail-drawer">
          <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap', marginBottom: 14 }}>
            <Glyph {...glyphOf(detail.status)} />
            {detail.draftRevision ? (
              <span className="tag" data-testid="batch-draft-revision" title="草稿版本指纹(If-Match)">
                rev {detail.draftRevision}
              </span>
            ) : null}
            <span style={{ flex: 1 }} />
            <button
              className="btn btn-sm"
              data-testid="batch-detail-refresh"
              disabled={busy || loading}
              onClick={() => void fetchDetail()}
            >
              刷新
            </button>
            {detail.status === 'open' ? (
              <button
                className="btn btn-sm btn-primary"
                data-testid="batch-detail-submit"
                disabled={busy}
                onClick={() => void handleBatchOp(() => submitBatch(batchId), '已提交')}
              >
                提交
              </button>
            ) : null}
            {detail.status === 'open' || detail.status === 'submitted' ? (
              <button
                className="btn btn-sm btn-danger"
                data-testid="batch-detail-cancel"
                disabled={busy}
                onClick={() =>
                  void handleBatchOp(
                    () => cancelBatch(batchId),
                    '已取消(仅排队中的行;未取消行见审计)',
                    `取消批次 ${batchId} 的排队行?`,
                  )
                }
              >
                取消
              </button>
            ) : null}
          </div>

          <KeyValues
            items={[
              ['批次 ID', detail.batchId],
              ['名称', detail.note || '(未命名)'],
              ['行数', String(detail.rowCount ?? detailRows.length)],
              ['草稿指纹', detail.draftRevision || '—'],
              ['创建', fmtMs(detail.createdAtMs)],
            ]}
          />

          <div
            data-testid="batch-detail-summary"
            style={{ display: 'flex', gap: 6, flexWrap: 'wrap', marginTop: 12, marginBottom: 10 }}
          >
            <span className="tag">未提交 {sum.unsubmitted ?? 0}</span>
            <span className="tag">排队 {sum.queued ?? 0}</span>
            <span className="tag">执行中 {sum.inFlight ?? 0}</span>
            <span className="tag tag-warn">待审批 {sum.awaitingApproval ?? 0}</span>
            <span className="tag tag-acc">成功 {sum.succeeded ?? 0}</span>
            <span className="tag tag-fault">失败 {sum.failed ?? 0}</span>
            <span className="tag tag-warn">未知 {sum.unknown ?? 0}</span>
          </div>

          {detail.noteSemantics && (
            <div className="field-hint" style={{ marginBottom: 12 }}>
              {detail.noteSemantics}
            </div>
          )}

          {conflict && (
            <div className="notice is-fault" data-testid="batch-conflict-notice">
              <div>
                <b>已被他人修改，请刷新</b>（行 <span className="mono">{conflict.childKey}</span> 的
                {conflict.action === 'edit' ? '编辑' : '删除'}已被乐观锁拦截，未静默覆盖
                {conflict.action === 'edit' ? '，本地编辑已保留' : ''}）。
              </div>
              <div className="field-hint" style={{ marginTop: 4 }}>
                {conflict.message}
                {conflict.serverRevision ? ` · 最新指纹 ${conflict.serverRevision}` : ''}
              </div>
              <div style={{ display: 'flex', gap: 8, marginTop: 8 }}>
                <button
                  className="btn btn-sm btn-primary"
                  data-testid="batch-conflict-refresh"
                  disabled={busy}
                  onClick={() => void handleConflictRefresh()}
                >
                  刷新批次
                </button>
                <button
                  className="btn btn-sm"
                  data-testid="batch-conflict-discard"
                  disabled={busy}
                  onClick={cancelEdit}
                >
                  放弃修改
                </button>
              </div>
            </div>
          )}

          <div className="panel-title" style={{ marginTop: 14 }}>
            行清单 <span className="cnt">{detailRows.length} 行</span>
          </div>

          {detailRows.length === 0 ? (
            <div className="ledger-empty">
              暂无草稿行
              <div className="hint">该批次下已无待执行行</div>
            </div>
          ) : (
            <div data-testid="batch-detail-rows" style={{ display: 'grid', gap: 10 }}>
              {detailRows.map((row) => {
                const editable = isBatchRowEditable(detail.status, row)
                const isEditing = editingKey === row.childKey
                const g = rowStateGlyph(cat, row.state)
                return (
                  <div
                    key={row.childKey}
                    data-testid={`batch-row-${row.childKey}`}
                    style={{
                      border: 'var(--hairline-strong)',
                      borderRadius: 'var(--r-ctl)',
                      padding: '10px 12px',
                      background: 'var(--surface-2)',
                    }}
                  >
                    <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
                      <b className="mono">{row.childKey}</b>
                      <Glyph cls={g.cls} label={g.label} />
                      {row.dryRun ? <span className="tag is-dry">dry-run</span> : null}
                      <span style={{ flex: 1 }} />
                      {editable ? (
                        <span style={{ display: 'inline-flex', gap: 6 }}>
                          <button
                            className="btn btn-sm"
                            data-testid={`batch-row-edit-${row.childKey}`}
                            disabled={busy}
                            onClick={() => openEdit(row)}
                          >
                            编辑
                          </button>
                          <button
                            className="btn btn-sm btn-danger"
                            data-testid={`batch-row-delete-${row.childKey}`}
                            disabled={busy}
                            onClick={() => void handleDeleteRow(row)}
                          >
                            删除
                          </button>
                        </span>
                      ) : (
                        <span className="tag">{detail.status === 'closed' ? '批次已关闭' : '已受理不可改'}</span>
                      )}
                    </div>

                    <div style={{ fontSize: 12, marginTop: 6 }} className="muted">
                      <span>{cmdLabel(cat, row.type)}</span>
                      <span> · 目标 </span>
                      <span className="mono">{row.target}</span>
                      {row.commandId ? (
                        <>
                          <span> · 指令 </span>
                          <span className="mono">{shortId(row.commandId, 10)}</span>
                        </>
                      ) : null}
                      {row.approvalId || row.draftApprovalId ? (
                        <>
                          <span> · 审批 </span>
                          <span className="mono">{row.approvalId || row.draftApprovalId}</span>
                        </>
                      ) : null}
                    </div>

                    {(row.params || row.payload) && !isEditing ? (
                      <pre className="codeblock" style={{ marginTop: 6 }}>
                        {rowInitialParamsText(row)}
                      </pre>
                    ) : null}

                    {row.errorCode !== undefined && row.errorCode !== null ? (
                      <div style={{ fontSize: 12, color: 'var(--fault)', marginTop: 4 }}>
                        设备执行码: <span className="mono">{String(row.errorCode)}</span>
                      </div>
                    ) : null}
                    {row.lastError ? (
                      <div style={{ fontSize: 12, color: 'var(--fault)', marginTop: 4 }}>
                        错误: {row.lastError}
                      </div>
                    ) : null}

                    {isEditing && (
                      <div
                        data-testid="batch-row-editor"
                        style={{
                          marginTop: 10,
                          paddingTop: 10,
                          borderTop: 'var(--hairline-strong)',
                        }}
                      >
                        <div className="field-row">
                          <div className="field">
                            <label>目标设备 ID</label>
                            <input
                              data-testid="batch-edit-target"
                              value={editTarget}
                              onChange={(e) => setEditTarget(e.target.value)}
                              className="mono"
                            />
                          </div>
                          <div className="field">
                            <label>指令</label>
                            <select
                              data-testid="batch-edit-type"
                              value={editType}
                              onChange={(e) => setEditType(Number(e.target.value))}
                            >
                              {(cat?.commands?.length
                                ? cat.commands
                                : [{ type: editType, name: `指令 ${editType}`, risk: '' }]
                              ).map((c) => (
                                <option key={c.type} value={c.type}>
                                  {c.name}({c.type}
                                  {c.risk ? ` · ${c.risk}` : ''})
                                </option>
                              ))}
                              {cat?.commands?.length && !cat.byType.has(editType) ? (
                                <option value={editType}>指令 {editType}</option>
                              ) : null}
                            </select>
                          </div>
                        </div>
                        <div className="field">
                          <label>审批 ID(可选,L2 必填)</label>
                          <input
                            data-testid="batch-edit-approval"
                            value={editApprovalId}
                            onChange={(e) => setEditApprovalId(e.target.value)}
                            className="mono"
                            placeholder="留空不绑定"
                          />
                        </div>
                        <div className="field">
                          <label>参数 JSON(整行覆写)</label>
                          <textarea
                            data-testid="batch-edit-params"
                            rows={3}
                            value={editParamsText}
                            onChange={(e) => setEditParamsText(e.target.value)}
                            className="mono"
                            spellCheck={false}
                          />
                        </div>
                        <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
                          <label className="check">
                            <input
                              data-testid="batch-edit-dryrun"
                              type="checkbox"
                              checked={editDryRun}
                              onChange={(e) => setEditDryRun(e.target.checked)}
                            />
                            dry-run
                          </label>
                          <span style={{ flex: 1 }} />
                          <button
                            className="btn btn-sm"
                            data-testid="batch-row-cancel-edit"
                            disabled={busy}
                            onClick={cancelEdit}
                          >
                            取消编辑
                          </button>
                          <button
                            className="btn btn-sm btn-primary"
                            data-testid="batch-row-save"
                            disabled={busy}
                            onClick={() => void handleSaveRow()}
                          >
                            {busy ? '保存中…' : '保存行'}
                          </button>
                        </div>
                        {editErr && (
                          <div className="notice is-fault" style={{ marginTop: 8, marginBottom: 0 }}>
                            {editErr}
                          </div>
                        )}
                      </div>
                    )}
                  </div>
                )
              })}
            </div>
          )}
        </div>
      )}
    </Drawer>
  )
}

export default function Batches() {
  const toast = useToast()
  const cat = useCatalog()
  const scope = useTarget()
  const poll = usePolling(getBatches, 10000)
  const [busy, setBusy] = useState(false)
  const [detailId, setDetailId] = useState<string | null>(null)

  // 新建批次表单态
  const [defaultType, setDefaultType] = useState<number>(DEFAULT_ROW_TYPES[0])
  const [note, setNote] = useState('')
  const [nextSeq, setNextSeq] = useState(2)
  const [draftRows, setDraftRows] = useState<DraftRowForm[]>(() => [makeDraftRow(1, DEFAULT_ROW_TYPES[0])])
  const [showErrors, setShowErrors] = useState(false)
  const [creating, setCreating] = useState(false)

  useEffect(() => {
    if (!cat || cat.byType.has(defaultType)) return
    const pick =
      DEFAULT_ROW_TYPES.map((t) => cat.byType.get(t)).find(Boolean) ?? cat.commands.find((c) => c.risk === 'L0')
    if (pick) {
      setDefaultType(pick.type)
      setDraftRows((prev) =>
        prev.map((r) => (r.type === defaultType ? { ...r, type: pick.type } : r)),
      )
    }
  }, [cat, defaultType])

  const rows = poll.data?.batches ?? []
  const validation = useMemo(() => validateBatchDraft(note, draftRows, scope), [note, draftRows, scope])

  const op = async (fn: () => Promise<unknown>, ok: string, confirmText?: string) => {
    if (confirmText && !confirm(confirmText)) return
    setBusy(true)
    try {
      await fn()
      toast.say(ok)
      await poll.refresh()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const updateDraft = (id: string, patch: Partial<DraftRowForm>) => {
    setDraftRows((prev) => prev.map((r) => (r.id === id ? { ...r, ...patch } : r)))
  }

  const addDraftRow = () => {
    if (draftRows.length >= MAX_BATCH_ROWS) return
    setDraftRows((prev) => [...prev, makeDraftRow(nextSeq, defaultType)])
    setNextSeq((n) => n + 1)
  }

  const removeDraftRow = (id: string) => {
    setDraftRows((prev) => (prev.length <= 1 ? prev : prev.filter((r) => r.id !== id)))
  }

  const resetForm = () => {
    setNote('')
    setDraftRows([makeDraftRow(1, defaultType)])
    setNextSeq(2)
    setShowErrors(false)
  }

  const doCreateBatch = async () => {
    setShowErrors(true)
    if (validation.errors.length > 0) {
      toast.say(validation.errors[0], 'fault')
      return
    }
    setCreating(true)
    try {
      const created = await createBatch({
        note: note.trim() || undefined,
        rows: validation.payloadRows,
      })
      const newId = created?.batchId
      toast.say(newId ? `批次已创建(${shortId(newId, 10)})` : '批次已创建')
      resetForm()
      await poll.refresh()
      if (newId) setDetailId(newId)
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setCreating(false)
    }
  }

  const cols = useMemo<Column<BatchRow>[]>(
    () => [
      { key: 'id', header: '批次', render: (r) => <span className="mono">{r.batchId}</span> },
      { key: 'name', header: '名称', render: (r) => <b>{r.note || '(未命名)'}</b> },
      { key: 'status', header: '状态', render: (r) => <Glyph {...glyphOf(r.status)} /> },
      { key: 'progress', header: '行数', num: true, render: (r) => <span className="num">{r.rowCount ?? '—'}</span> },
      {
        key: 'created',
        header: '创建',
        render: (r) => (
          <span className="num muted" style={{ fontSize: 12 }}>
            {fmtMs(r.createdAtMs)}
          </span>
        ),
      },
      {
        key: 'ops',
        header: '操作',
        render: (r) => (
          <span style={{ display: 'inline-flex', gap: 6 }}>
            <button
              className="btn btn-sm"
              data-testid={`batch-detail-btn-${r.batchId}`}
              onClick={(e) => {
                e.stopPropagation()
                setDetailId(r.batchId)
              }}
            >
              详情
            </button>
            {r.status === 'open' ? (
              <button
                className="btn btn-sm btn-primary"
                disabled={busy}
                onClick={(e) => {
                  e.stopPropagation()
                  void op(() => submitBatch(r.batchId), '已提交')
                }}
              >
                提交
              </button>
            ) : null}
            {r.status === 'open' || r.status === 'submitted' ? (
              <button
                className="btn btn-sm btn-danger"
                disabled={busy}
                onClick={(e) => {
                  e.stopPropagation()
                  void op(
                    () => cancelBatch(r.batchId),
                    '已取消(仅排队中的行;未取消行见审计)',
                    `取消批次 ${r.batchId} 的排队行?`,
                  )
                }}
              >
                取消
              </button>
            ) : null}
          </span>
        ),
      },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [busy],
  )

  return (
    <div>
      <div className="page-head">
        <h2>批次</h2>
        <span className="page-sub">{rows.length} 个</span>
        <span className="spacer" />
        <Freshness lastAt={poll.lastAt} onRefresh={poll.refresh} />
      </div>
      {poll.error && <div className="notice is-fault">批次列表读取失败:{poll.error.message}</div>}
      <DataTable
        columns={cols}
        rows={rows}
        loading={poll.loading}
        rowKey={(r) => r.batchId}
        onRowClick={(r) => setDetailId(r.batchId)}
        emptyHint="尚无批次;可在下方新建草稿批次"
      />

      <div className="section-gap" />
      <div className="panel" data-testid="batch-create-panel">
        <div className="panel-title">
          新建批次 <span className="cnt">{draftRows.length}/{MAX_BATCH_ROWS} 行</span>
        </div>
        <div className="field">
          <label>名称 / 备注(可选,≤{MAX_BATCH_NOTE} 字符,仅任务名不存正文)</label>
          <input
            data-testid="batch-create-note"
            value={note}
            onChange={(e) => setNote(e.target.value)}
            placeholder="例:午间巡检批次"
            maxLength={MAX_BATCH_NOTE + 16}
          />
        </div>

        <div style={{ display: 'grid', gap: 10, marginBottom: 12 }}>
          {draftRows.map((row, idx) => (
            <div
              key={row.id}
              data-testid={`batch-draft-row-${idx}`}
              style={{
                border: 'var(--hairline-strong)',
                borderRadius: 'var(--r-ctl)',
                padding: '10px 12px',
                background: 'var(--surface-2)',
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', marginBottom: 8 }}>
                <b style={{ fontSize: 12 }}>第 {idx + 1} 行</b>
                <span style={{ flex: 1 }} />
                <button
                  className="btn btn-sm btn-danger"
                  data-testid={`batch-draft-remove-${idx}`}
                  disabled={draftRows.length <= 1 || creating}
                  onClick={() => removeDraftRow(row.id)}
                >
                  删除行
                </button>
              </div>
              <div className="field-row">
                <div className="field">
                  <label>行键 childKey(批次内唯一)</label>
                  <input
                    data-testid={`batch-draft-key-${idx}`}
                    value={row.childKey}
                    onChange={(e) => updateDraft(row.id, { childKey: e.target.value })}
                    className="mono"
                    spellCheck={false}
                  />
                </div>
                <div className="field">
                  <label>
                    目标设备 ID
                    {scope && !row.target.trim() ? <span className="muted">(默认取首台设备)</span> : null}
                  </label>
                  <input
                    data-testid={`batch-draft-target-${idx}`}
                    value={row.target}
                    placeholder={scope || 'deviceId 或 v1:robotId'}
                    onChange={(e) => updateDraft(row.id, { target: e.target.value })}
                    className="mono"
                  />
                </div>
              </div>
              <div className="field-row">
                <div className="field">
                  <label>指令</label>
                  <select
                    data-testid={`batch-draft-type-${idx}`}
                    value={row.type}
                    onChange={(e) => updateDraft(row.id, { type: Number(e.target.value) })}
                  >
                    {(cat?.commands?.length
                      ? cat.commands
                      : [{ type: row.type, name: '目录加载中…', risk: '' }]
                    ).map((c) => (
                      <option key={c.type} value={c.type}>
                        {c.name}({c.type}
                        {c.risk ? ` · ${c.risk}` : ''})
                      </option>
                    ))}
                  </select>
                </div>
                <div className="field">
                  <label>审批 ID(可选,L2 必填)</label>
                  <input
                    data-testid={`batch-draft-approval-${idx}`}
                    value={row.approvalId}
                    onChange={(e) => updateDraft(row.id, { approvalId: e.target.value })}
                    className="mono"
                    placeholder="留空不绑定"
                  />
                </div>
              </div>
              <div className="field" style={{ marginBottom: 8 }}>
                <label>参数 JSON(与服务端合成 {`{type, ...params}`})</label>
                <textarea
                  data-testid={`batch-draft-params-${idx}`}
                  rows={2}
                  value={row.paramsText}
                  onChange={(e) => updateDraft(row.id, { paramsText: e.target.value })}
                  className="mono"
                  spellCheck={false}
                />
              </div>
              <label className="check">
                <input
                  data-testid={`batch-draft-dryrun-${idx}`}
                  type="checkbox"
                  checked={row.dryRun}
                  onChange={(e) => updateDraft(row.id, { dryRun: e.target.checked })}
                />
                dry-run(只预演步骤,不执行动作)
              </label>
            </div>
          ))}
        </div>

        {showErrors && validation.errors.length > 0 && (
          <div className="notice is-fault" data-testid="batch-create-errors">
            {validation.errors.map((err, i) => (
              <div key={i}>{err}</div>
            ))}
          </div>
        )}

        <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
          <button
            className="btn"
            data-testid="batch-draft-add"
            disabled={draftRows.length >= MAX_BATCH_ROWS || creating}
            onClick={addDraftRow}
          >
            新增行
          </button>
          <button className="btn btn-ghost" data-testid="batch-draft-reset" disabled={creating} onClick={resetForm}>
            重置
          </button>
          <span style={{ flex: 1 }} />
          <button
            className="btn btn-primary"
            data-testid="batch-create-submit"
            disabled={creating}
            onClick={() => void doCreateBatch()}
          >
            {creating ? '创建中…' : '创建批次'}
          </button>
        </div>
        <p className="field-hint">
          建批登记 1..{MAX_BATCH_ROWS} 行草稿(open 态),创建后自动打开详情抽屉;未受理草稿行可继续编辑或删除,提交后逐行独立受理。
        </p>
      </div>

      {detailId && (
        <BatchDetailDrawer
          batchId={detailId}
          onClose={() => setDetailId(null)}
          onMutated={poll.refresh}
        />
      )}
    </div>
  )
}

function glyphOf(status: string | undefined): { cls: string; label: string } {
  const s = status ?? ''
  const label = STATUS_LABEL[s] || s || '—'
  if (s === 'closed') return { cls: 'is-idle t-idle', label }
  if (s === 'submitted') return { cls: 'is-run t-run', label }
  return { cls: 'is-warn t-warn', label }
}

function rowStateGlyph(cat: ReturnType<typeof useCatalog>, state: string | undefined): { cls: string; label: string } {
  const s = state ?? ''
  const label = ROW_STATE_LABEL[s] || stateText(cat, s)
  if (s === 'unsubmitted') return { cls: 'is-idle t-idle', label }
  if (s === 'submission_unknown' || s === 'execution_unknown' || s === 'awaiting_approval')
    return { cls: 'is-warn t-warn', label }
  const base = stateGlyph(s)
  return { cls: base.cls, label }
}
