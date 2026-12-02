// 定时任务:列表 + 启停/编辑/删除 + cron 预览 + 创建 + 创建回执对账。
// 契约源:server/internal/admin/cron_admin.go & cron_creation.go
//   - GET /cron-jobs:列表键 jobs。
//   - POST /cron-jobs:{name,target,type,params|payload,cronExpr,timezone?,approvalId?,idempotencyKey?}(无 riskClass)。
//   - PUT /cron-jobs/{jobId}:部分更新(含 timezone),带 expectedNextFireMs 乐观锁;冲突(409 CRON_JOB_CONFLICT / 412)
//     如实提示「已被他人修改,请刷新」,保留本地编辑不静默覆盖。
//   - GET /cron-jobs/creation:?capabilities=1 查对账时间窗;?idempotencyKey= 对账创建回执与当前任务态。
import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  createCronJob,
  deleteCronJob,
  getCronCreation,
  getCronJobs,
  previewCronJob,
  setCronJobEnabled,
  updateCronJob,
} from '../api/endpoints'
import type { CronJob, Loose } from '../api/types'
import { cmdLabel, riskText, useCatalog } from '../state/catalog'
import { usePolling } from '../state/live'
import { useTarget } from '../state/target'
import { DataTable, Drawer, Freshness, Glyph, KeyValues } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { ago, errMessage, fmtMs, shortId } from '../ui/util'

/** 工作台默认指令的候选(均为只读查询,零副作用);必须存在于服务端目录,否则顺延。 */
const DEFAULT_CRON_TYPES = [513, 306, 505]

const CREATION_STATE_LABEL: Record<string, string> = {
  enabled: '启用中',
  disabled: '已停用',
  deleted: '已删除',
}

export interface CronEditDraft {
  name: string
  target: string
  type: number
  cronExpr: string
  timezone: string
  approvalId: string
  paramsText: string
}

export interface CronCreationCapabilities {
  protocolVersion?: number
  serverTimeMs?: number
  windowMs?: number
  [k: string]: unknown
}

export interface CronCreationLookup {
  creation?: {
    idempotencyKey?: string
    jobId?: string
    createdAtMs?: number
    expiresAtMs?: number
    replayed?: boolean
    expired?: boolean
  }
  current?: {
    state?: string
    job?: CronJob | null
  }
  serverTimeMs?: number
  [k: string]: unknown
}

function isPlainObject(v: unknown): v is Record<string, unknown> {
  return !!v && typeof v === 'object' && !Array.isArray(v)
}

/** 生成符合 sqlite.ParseCronCreationKey 契约的幂等键:cc1.<13位毫秒>.<32位小写hex>。 */
export function formatCronCreationKey(serverTimeMs: number, hex32?: string): string {
  const ts = Math.trunc(serverTimeMs)
  let suffix = hex32
  if (!suffix) {
    const bytes = new Uint8Array(16)
    if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
      crypto.getRandomValues(bytes)
    } else {
      for (let i = 0; i < bytes.length; i++) bytes[i] = Math.floor(Math.random() * 256)
    }
    suffix = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
  }
  return `cc1.${ts}.${suffix}`
}

export function formatWindowDuration(windowMs?: number): string {
  if (!windowMs || windowMs <= 0) return '—'
  if (windowMs % 3600000 === 0) return `${windowMs / 3600000} 小时`
  if (windowMs % 60000 === 0) return `${windowMs / 60000} 分钟`
  return `${Math.round(windowMs / 1000)} 秒`
}

/** 识别定时任务更新乐观锁冲突(服务端返回 409 CRON_JOB_CONFLICT,兼容 412)。 */
export function isCronLockConflict(err: unknown): boolean {
  if (!err || typeof err !== 'object') return false
  const e = err as { status?: unknown; code?: unknown }
  if (e.status === 412) return true
  if (e.code === 'CRON_JOB_CONFLICT') return true
  return false
}

/** 构造 PUT /cron-jobs/{jobId} 的部分更新体(仅含变更字段 + expectedNextFireMs 乐观锁;绝不传 riskClass)。 */
export function buildCronUpdatePatch(
  base: CronJob,
  draft: CronEditDraft,
): { error?: string; body?: Loose; changedCount: number } {
  const name = draft.name.trim()
  const target = draft.target.trim()
  const cronExpr = draft.cronExpr.trim()
  const timezone = draft.timezone.trim()
  const approvalId = draft.approvalId.trim()

  if (!name || name.length > 128) return { error: '任务名必填且 ≤128 字符', changedCount: 0 }
  if (!target) return { error: '目标设备 ID 必填', changedCount: 0 }
  if (!cronExpr) return { error: 'cron 表达式必填(5 字段)', changedCount: 0 }
  if (!timezone) return { error: '时区必填(如 Asia/Shanghai 或 UTC)', changedCount: 0 }
  if (timezone === 'Local') return { error: '时区不能为 Local(须为命名 IANA 时区或 UTC)', changedCount: 0 }

  const body: Loose = {}
  let changedCount = 0

  if (name !== (base.name ?? '').trim()) {
    body.name = name
    changedCount++
  }
  if (target !== (base.target ?? '').trim()) {
    body.target = target
    changedCount++
  }
  if (draft.type !== base.type) {
    body.type = draft.type
    changedCount++
  }
  if (cronExpr !== (base.cronExpr ?? '').trim()) {
    body.cronExpr = cronExpr
    changedCount++
  }
  if (timezone !== (base.timezone || 'UTC').trim()) {
    body.timezone = timezone
    changedCount++
  }
  if (approvalId !== (base.approvalId ?? '').trim()) {
    body.approvalId = approvalId
    changedCount++
  }
  if (draft.paramsText.trim() !== '') {
    let parsed: unknown
    try {
      parsed = JSON.parse(draft.paramsText)
    } catch {
      return { error: '覆盖参数不是合法 JSON', changedCount: 0 }
    }
    if (!isPlainObject(parsed)) {
      return { error: '覆盖参数必须是 JSON 对象', changedCount: 0 }
    }
    body.params = parsed
    changedCount++
  }

  if (changedCount === 0) return { changedCount: 0 }
  if (typeof base.nextFireMs === 'number' && base.nextFireMs > 0) {
    body.expectedNextFireMs = base.nextFireMs
  }
  return { body, changedCount }
}

function draftFromJob(job: CronJob): CronEditDraft {
  return {
    name: job.name ?? '',
    target: job.target ?? '',
    type: Number(job.type) || DEFAULT_CRON_TYPES[0],
    cronExpr: job.cronExpr ?? '',
    timezone: job.timezone || 'UTC',
    approvalId: job.approvalId ?? '',
    paramsText: '',
  }
}

function CronEditDrawer(props: {
  job: CronJob
  onClose: () => void
  onSaved: () => Promise<void>
}) {
  const { onClose, onSaved } = props
  const toast = useToast()
  const cat = useCatalog()
  const [baseJob, setBaseJob] = useState<CronJob>(props.job)
  const [draft, setDraft] = useState<CronEditDraft>(() => draftFromJob(props.job))
  const [saving, setSaving] = useState(false)
  const [err, setErr] = useState<string | null>(null)
  const [conflictMsg, setConflictMsg] = useState<string | null>(null)
  const [preview, setPreview] = useState<string | null>(null)

  useEffect(() => {
    setBaseJob(props.job)
    setDraft(draftFromJob(props.job))
    setErr(null)
    setConflictMsg(null)
    setPreview(null)
  }, [props.job.jobId])

  const patch = useMemo(() => buildCronUpdatePatch(baseJob, draft), [baseJob, draft])

  const doPreviewEdit = async () => {
    try {
      const r = await previewCronJob({ expr: draft.cronExpr.trim() })
      setPreview(JSON.stringify(r, null, 2))
    } catch (e) {
      setPreview(`预览失败:${errMessage(e)}`)
    }
  }

  const doSave = async () => {
    if (patch.error) {
      setErr(patch.error)
      toast.say(patch.error, 'fault')
      return
    }
    if (patch.changedCount === 0 || !patch.body) {
      setErr('未修改任何字段')
      return
    }
    setErr(null)
    setSaving(true)
    try {
      await updateCronJob(baseJob.jobId, patch.body)
      toast.say('定时任务已更新')
      await onSaved()
      onClose()
    } catch (e) {
      if (isCronLockConflict(e)) {
        setConflictMsg(errMessage(e))
        toast.say('任务已被他人修改，请刷新后重试', 'fault')
      } else {
        const msg = errMessage(e)
        setErr(msg)
        toast.say(msg, 'fault')
      }
    } finally {
      setSaving(false)
    }
  }

  const doConflictRefresh = async () => {
    setSaving(true)
    try {
      const res = await getCronJobs()
      const latest = (res.jobs ?? []).find((j) => j.jobId === baseJob.jobId)
      await onSaved()
      if (!latest) {
        toast.say('该任务已被删除', 'fault')
        onClose()
        return
      }
      setBaseJob(latest)
      setDraft(draftFromJob(latest))
      setConflictMsg(null)
      setErr(null)
      toast.say('已刷新为服务端最新版本，请核对后重新编辑')
    } catch (e) {
      toast.say(`刷新失败:${errMessage(e)}`, 'fault')
    } finally {
      setSaving(false)
    }
  }

  return (
    <Drawer title={`编辑定时任务 ${shortId(baseJob.jobId, 10)}`} onClose={onClose}>
      <div data-testid="cron-edit-drawer">
        <KeyValues
          items={[
            ['任务 ID', baseJob.jobId],
            ['风险级', riskText(cat, baseJob.riskClass)],
            ['下次触发', baseJob.nextFireLocal || (baseJob.nextFireMs ? fmtMs(baseJob.nextFireMs) : '—')],
            ['乐观锁版本', baseJob.nextFireMs ? String(baseJob.nextFireMs) : '—'],
          ]}
        />

        {conflictMsg && (
          <div className="notice is-fault" data-testid="cron-edit-conflict" style={{ marginTop: 14 }}>
            <div>
              <b>已被他人修改，请刷新</b>（任务已被并发修改或已触发推进，未静默覆盖，本地编辑已保留）。
            </div>
            <div className="field-hint" style={{ marginTop: 4 }}>
              {conflictMsg}
            </div>
            <div style={{ display: 'flex', gap: 8, marginTop: 8 }}>
              <button
                className="btn btn-sm btn-primary"
                data-testid="cron-edit-conflict-refresh"
                disabled={saving}
                onClick={() => void doConflictRefresh()}
              >
                刷新最新任务
              </button>
              <button
                className="btn btn-sm"
                data-testid="cron-edit-conflict-discard"
                disabled={saving}
                onClick={onClose}
              >
                放弃修改
              </button>
            </div>
          </div>
        )}

        <div className="section-gap" />
        <div className="field">
          <label>任务名</label>
          <input
            data-testid="cron-edit-name"
            value={draft.name}
            onChange={(e) => setDraft((d) => ({ ...d, name: e.target.value }))}
            className="mono"
          />
        </div>
        <div className="field-row">
          <div className="field">
            <label>cron 表达式(5 字段)</label>
            <input
              data-testid="cron-edit-expr"
              value={draft.cronExpr}
              onChange={(e) => setDraft((d) => ({ ...d, cronExpr: e.target.value }))}
              className="mono"
              spellCheck={false}
            />
          </div>
          <div className="field">
            <label>时区(IANA 命名区或 UTC)</label>
            <input
              data-testid="cron-edit-tz"
              value={draft.timezone}
              onChange={(e) => setDraft((d) => ({ ...d, timezone: e.target.value }))}
              className="mono"
            />
          </div>
        </div>
        <div className="field-row">
          <div className="field">
            <label>目标设备 ID</label>
            <input
              data-testid="cron-edit-target"
              value={draft.target}
              onChange={(e) => setDraft((d) => ({ ...d, target: e.target.value }))}
              className="mono"
            />
          </div>
          <div className="field">
            <label>指令</label>
            <select
              data-testid="cron-edit-type"
              value={draft.type}
              onChange={(e) => setDraft((d) => ({ ...d, type: Number(e.target.value) }))}
            >
              {(cat?.commands?.length
                ? cat.commands
                : [{ type: draft.type, name: `指令 ${draft.type}`, risk: '' }]
              ).map((c) => (
                <option key={c.type} value={c.type}>
                  {c.name}({c.type}
                  {c.risk ? ` · ${c.risk}` : ''})
                </option>
              ))}
              {cat?.commands?.length && !cat.byType.has(draft.type) ? (
                <option value={draft.type}>指令 {draft.type}</option>
              ) : null}
            </select>
          </div>
        </div>
        <div className="field">
          <label>常设审批 ID(可选,L2 必填)</label>
          <input
            data-testid="cron-edit-approval"
            value={draft.approvalId}
            onChange={(e) => setDraft((d) => ({ ...d, approvalId: e.target.value }))}
            className="mono"
            placeholder="留空不改/不绑定"
          />
        </div>
        <div className="field">
          <label>覆盖参数 JSON(留空保持原载荷不变)</label>
          <textarea
            data-testid="cron-edit-params"
            rows={3}
            value={draft.paramsText}
            onChange={(e) => setDraft((d) => ({ ...d, paramsText: e.target.value }))}
            className="mono"
            spellCheck={false}
            placeholder="留空=仅更新上方修改的字段;填写 JSON 对象=覆盖载荷"
          />
        </div>

        {err && (
          <div className="notice is-fault" data-testid="cron-edit-error">
            {err}
          </div>
        )}

        <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
          <button className="btn btn-sm" onClick={() => void doPreviewEdit()} disabled={saving}>
            预览表达式
          </button>
          <span style={{ flex: 1 }} />
          <button className="btn" onClick={onClose} disabled={saving}>
            取消
          </button>
          <button
            className="btn btn-primary"
            data-testid="cron-edit-save"
            disabled={saving}
            onClick={() => void doSave()}
          >
            {saving ? '保存中…' : '保存修改'}
          </button>
        </div>
        {preview && <pre className="codeblock">{preview}</pre>}
        <p className="field-hint">
          仅提交有变更的字段,并携带 expectedNextFireMs 乐观锁令牌;修改表达式或时区后服务端重算下次触发时刻。
        </p>
      </div>
    </Drawer>
  )
}

export default function Cron() {
  const toast = useToast()
  const cat = useCatalog()
  const poll = usePolling(getCronJobs, 10000)
  const scope = useTarget()
  const [busy, setBusy] = useState(false)
  const [expr, setExpr] = useState('0 9 * * 1-5')
  const [tz, setTz] = useState('Asia/Shanghai')
  const [target, setTarget] = useState('')
  // 默认指令取目录里的无害只读查询(513 查询设备资源 → 306 → 505 → 目录首个 L0),且必须随目录就绪收敛:
  // 此前初值在目录未加载时取 102——而管理台目录里根本没有 102,下拉框显示的是首项 201「停止任务回首页」、
  // 实际提交的却是 102(E2E 整页首次加载实测:显示与提交不一致)。
  const [type, setType] = useState<number>(DEFAULT_CRON_TYPES[0])
  const [paramsText, setParamsText] = useState('{}')
  const [name, setName] = useState('')
  const [createKey, setCreateKey] = useState('')
  const [preview, setPreview] = useState<string | null>(null)
  const [creating, setCreating] = useState(false)
  const [createErrHint, setCreateErrHint] = useState<string | null>(null)

  // 编辑抽屉态
  const [editingJob, setEditingJob] = useState<CronJob | null>(null)

  // 创建对账面板态(GET /cron-jobs/creation)
  const [caps, setCaps] = useState<CronCreationCapabilities | null>(null)
  const [capsErr, setCapsErr] = useState<string | null>(null)
  const [capsLoading, setCapsLoading] = useState(false)
  const [reconcileKey, setReconcileKey] = useState('')
  const [reconcileLoading, setReconcileLoading] = useState(false)
  const [reconcileRes, setReconcileRes] = useState<CronCreationLookup | null>(null)
  const [reconcileErr, setReconcileErr] = useState<string | null>(null)

  const rows = poll.data?.jobs ?? []
  const effectiveTarget = target.trim() || scope

  useEffect(() => {
    if (!cat || cat.byType.has(type)) return
    const pick =
      DEFAULT_CRON_TYPES.map((t) => cat.byType.get(t)).find(Boolean) ?? cat.commands.find((c) => c.risk === 'L0')
    if (pick) setType(pick.type)
  }, [cat, type])

  const loadCapabilities = useCallback(async () => {
    setCapsLoading(true)
    try {
      const r = (await getCronCreation({ capabilities: 1 })) as CronCreationCapabilities
      setCaps(r)
      setCapsErr(null)
      return r
    } catch (e) {
      setCapsErr(errMessage(e))
      return null
    } finally {
      setCapsLoading(false)
    }
  }, [])

  useEffect(() => {
    void loadCapabilities()
  }, [loadCapabilities])

  const op = async (fn: () => Promise<unknown>, ok: string) => {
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

  const cols = useMemo<Column<CronJob>[]>(
    () => [
      { key: 'name', header: '任务', render: (r) => <b>{r.name || r.jobId}</b> },
      {
        key: 'cmd',
        header: '指令',
        render: (r) => (
          <span style={{ fontSize: 12 }}>
            {cmdLabel(cat, r.type)} <span className="mono muted">{shortId(r.target ?? '', 8)}</span>
          </span>
        ),
      },
      { key: 'expr', header: '表达式', render: (r) => <span className="mono">{r.cronExpr}</span> },
      { key: 'tz', header: '时区', render: (r) => <span className="muted">{r.timezone || '—'}</span> },
      { key: 'risk', header: '风险', render: (r) => riskText(cat, r.riskClass) },
      {
        key: 'enabled',
        header: '状态',
        render: (r) => (r.enabled ? <Glyph cls="is-ok t-ok" label="启用" /> : <Glyph cls="is-idle t-idle" label="停用" />),
      },
      {
        key: 'next',
        header: '下次',
        render: (r) => (
          <span className="num muted" style={{ fontSize: 12 }}>
            {r.nextFireLocal || (r.nextFireMs ? fmtMs(r.nextFireMs) : '—')}
          </span>
        ),
      },
      {
        key: 'last',
        header: '上次',
        render: (r) => (
          <span className="muted">
            {ago(r.lastFireMs)} {r.lastResult ? <span className="tag">{r.lastResult}</span> : null}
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
              data-testid={`cron-edit-btn-${r.jobId}`}
              disabled={busy}
              onClick={() => setEditingJob(r)}
            >
              编辑
            </button>
            <button
              className="btn btn-sm"
              disabled={busy}
              onClick={() => op(() => setCronJobEnabled(r.jobId, !r.enabled), r.enabled ? '已停用' : '已启用')}
            >
              {r.enabled ? '停用' : '启用'}
            </button>
            <button
              className="btn btn-sm btn-danger"
              disabled={busy}
              onClick={() => confirm(`删除任务 ${r.name || r.jobId}?`) && op(() => deleteCronJob(r.jobId), '已删除')}
            >
              删除
            </button>
          </span>
        ),
      },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [busy, cat],
  )

  const doPreview = async () => {
    try {
      const r = await previewCronJob({ expr: expr.trim() })
      setPreview(JSON.stringify(r, null, 2))
    } catch (e) {
      setPreview(`预览失败:${errMessage(e)}`)
    }
  }

  const doGenKey = async () => {
    const c = await loadCapabilities()
    if (!c || typeof c.serverTimeMs !== 'number') {
      toast.say('无法获取服务端时钟，请先核查对账能力', 'fault')
      return
    }
    const key = formatCronCreationKey(c.serverTimeMs)
    setCreateKey(key)
    setReconcileKey(key)
    setCreateErrHint(null)
  }

  const doReconcile = async (keyOverride?: string) => {
    const key = (keyOverride ?? reconcileKey).trim()
    if (!key) {
      setReconcileErr('请填写创建幂等键(idempotencyKey)')
      setReconcileRes(null)
      return
    }
    setReconcileLoading(true)
    setReconcileErr(null)
    try {
      const res = (await getCronCreation({ idempotencyKey: key })) as CronCreationLookup
      setReconcileRes(res)
      setReconcileErr(null)
    } catch (e) {
      const code = typeof (e as { code?: unknown })?.code === 'string' ? `${(e as { code: string }).code}: ` : ''
      setReconcileErr(`${code}${errMessage(e)}`)
      setReconcileRes(null)
    } finally {
      setReconcileLoading(false)
    }
  }

  const doCreate = async () => {
    let params: unknown
    try {
      params = JSON.parse(paramsText || '{}')
    } catch {
      toast.say('参数不是合法 JSON', 'fault')
      return
    }
    if (!isPlainObject(params)) {
      toast.say('参数必须是 JSON 对象', 'fault')
      return
    }
    if (!effectiveTarget) {
      toast.say('目标设备必填(设备台账里有设备后自动带出,或手工填写 deviceId)', 'fault')
      return
    }
    const usedKey = createKey.trim()
    setCreating(true)
    setCreateErrHint(null)
    try {
      const body = {
        name: name.trim() || `cron-${Date.now()}`,
        target: effectiveTarget,
        type,
        params,
        cronExpr: expr.trim(),
        timezone: tz.trim() || undefined,
        ...(usedKey ? { idempotencyKey: usedKey } : {}),
      }
      await createCronJob(body)
      toast.say('已创建(下次触发按表达式;设备不在线时指令入队)')
      if (usedKey) {
        setReconcileKey(usedKey)
        setCreateKey('')
      }
      await poll.refresh()
    } catch (e) {
      const msg = errMessage(e)
      toast.say(msg, 'fault')
      if (usedKey) {
        setReconcileKey(usedKey)
        setCreateErrHint(`创建异常(${msg})。已保留原幂等键 ${usedKey}，请勿换键重试，先在下方「创建回执对账」核实服务端结果。`)
      }
    } finally {
      setCreating(false)
    }
  }

  const recCreation = reconcileRes?.creation
  const recCurrent = reconcileRes?.current

  return (
    <div>
      <div className="page-head">
        <h2>定时任务</h2>
        <span className="page-sub">{rows.length} 个</span>
        <span className="spacer" />
        <Freshness lastAt={poll.lastAt} onRefresh={poll.refresh} />
      </div>
      {poll.error && <div className="notice is-fault">任务列表读取失败:{poll.error.message}</div>}

      <DataTable
        columns={cols}
        rows={rows}
        loading={poll.loading}
        rowKey={(r) => r.jobId}
        emptyHint="尚无定时任务;先在下方试表达式"
      />

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">表达式工作台</div>
        <div className="field-row">
          <div className="field">
            <label>cron 表达式(5 字段)</label>
            <input value={expr} onChange={(e) => setExpr(e.target.value)} className="mono" spellCheck={false} />
          </div>
          <div className="field">
            <label>时区(IANA 命名区)</label>
            <input value={tz} onChange={(e) => setTz(e.target.value)} className="mono" />
          </div>
        </div>
        <div className="field-row">
          <div className="field">
            <label>
              目标设备 ID{scope && !target.trim() ? <span className="muted">(取自设备台账首台)</span> : null}
            </label>
            <input
              value={target}
              placeholder={scope || 'deviceId'}
              onChange={(e) => setTarget(e.target.value)}
              className="mono"
            />
          </div>
          <div className="field">
            <label>指令</label>
            <select value={type} onChange={(e) => setType(Number(e.target.value))}>
              {(cat?.commands?.length ? cat.commands : [{ type, name: '目录加载中…', risk: '' }]).map((c) => (
                <option key={c.type} value={c.type}>
                  {c.name}({c.type}
                  {c.risk ? ` · ${c.risk}` : ''})
                </option>
              ))}
            </select>
          </div>
        </div>
        <div className="field-row">
          <div className="field">
            <label>参数 JSON(与服务端合成 {`{type, ...params}`})</label>
            <textarea
              rows={3}
              value={paramsText}
              onChange={(e) => setParamsText(e.target.value)}
              className="mono"
              spellCheck={false}
            />
          </div>
          <div className="field">
            <label>任务名(留空自动生成)</label>
            <input value={name} onChange={(e) => setName(e.target.value)} className="mono" />
          </div>
        </div>
        <div className="field">
          <label>创建幂等键 idempotencyKey(可选,异常时用于下方对账)</label>
          <div style={{ display: 'flex', gap: 8 }}>
            <input
              data-testid="cron-create-idempotency-key"
              value={createKey}
              onChange={(e) => setCreateKey(e.target.value)}
              placeholder="cc1.<13位服务端毫秒>.<32位十六进制>;留空按常规创建"
              className="mono"
              spellCheck={false}
            />
            <button
              className="btn"
              data-testid="cron-gen-idempotency-key"
              disabled={creating || capsLoading}
              onClick={() => void doGenKey()}
              style={{ whiteSpace: 'nowrap' }}
            >
              生成幂等键
            </button>
          </div>
        </div>
        {createErrHint && (
          <div className="notice is-warn" data-testid="cron-create-reconcile-hint">
            {createErrHint}
          </div>
        )}
        <div style={{ display: 'flex', gap: 8 }}>
          <button className="btn" onClick={() => void doPreview()}>
            预览触发
          </button>
          <button className="btn btn-primary" disabled={creating} onClick={() => void doCreate()}>
            创建任务
          </button>
        </div>
        {preview && <pre className="codeblock">{preview}</pre>}
        <p className="field-hint">
          风险级按指令类型自动判定;L2 类型须先有常设审批,否则创建被服务端拒绝(提示里带门码)。
        </p>
      </div>

      <div className="section-gap" />
      <div className="panel" data-testid="cron-creation-panel">
        <div style={{ display: 'flex', alignItems: 'center', marginBottom: 12 }}>
          <div className="panel-title" style={{ marginBottom: 0 }}>
            创建回执对账
          </div>
          <span style={{ flex: 1 }} />
          <button
            className="btn btn-sm"
            data-testid="cron-capabilities-btn"
            disabled={capsLoading}
            onClick={() => void loadCapabilities()}
          >
            {capsLoading ? '读取中…' : '刷新对账能力'}
          </button>
        </div>

        {capsErr && (
          <div className="notice is-fault" data-testid="cron-capabilities-error">
            对账能力读取失败:{capsErr}
          </div>
        )}

        {caps && (
          <div data-testid="cron-creation-capabilities" style={{ marginBottom: 14 }}>
            <KeyValues
              items={[
                ['协议版本', `v${caps.protocolVersion ?? '—'}`],
                ['对账时间窗', `${formatWindowDuration(caps.windowMs)} (${caps.windowMs ?? '—'} ms)`],
                [
                  '服务端时钟',
                  caps.serverTimeMs ? `${fmtMs(caps.serverTimeMs)} (${caps.serverTimeMs})` : '—',
                ],
              ]}
            />
          </div>
        )}

        <div className="field">
          <label>按幂等键(idempotencyKey)查询创建回执</label>
          <div style={{ display: 'flex', gap: 8 }}>
            <input
              data-testid="cron-reconcile-key"
              value={reconcileKey}
              onChange={(e) => setReconcileKey(e.target.value)}
              placeholder="cc1.<13位毫秒>.<32位十六进制>"
              className="mono"
              spellCheck={false}
            />
            <button
              className="btn btn-primary"
              data-testid="cron-reconcile-btn"
              disabled={reconcileLoading}
              onClick={() => void doReconcile()}
              style={{ whiteSpace: 'nowrap' }}
            >
              {reconcileLoading ? '对账中…' : '对账创建回执'}
            </button>
          </div>
          <div className="field-hint">
            创建请求超时或结果不明时,凭原幂等键对账服务端回执;未查到回执不代表原请求未落库,切勿盲目换键重试。
          </div>
        </div>

        {reconcileErr && (
          <div className="notice is-fault" data-testid="cron-reconcile-error">
            {reconcileErr}
          </div>
        )}

        {reconcileRes && recCreation && (
          <div
            data-testid="cron-reconcile-result"
            style={{
              border: 'var(--hairline-strong)',
              borderRadius: 'var(--r-ctl)',
              padding: '12px 14px',
              background: 'var(--surface-2)',
            }}
          >
            <KeyValues
              items={[
                ['幂等键', recCreation.idempotencyKey ?? '—'],
                ['任务 ID', recCreation.jobId ?? '—'],
                ['创建时间', fmtMs(recCreation.createdAtMs)],
                ['回执有效期至', fmtMs(recCreation.expiresAtMs)],
                ['重放 / 过期', `${recCreation.replayed ? '已重放回执' : '首次创建'} / ${recCreation.expired ? '已过期' : '有效期内'}`],
                [
                  '当前任务状态',
                  CREATION_STATE_LABEL[recCurrent?.state ?? ''] ?? recCurrent?.state ?? '—',
                ],
                ...(recCurrent?.job
                  ? ([
                      ['当前任务名', recCurrent.job.name || recCurrent.job.jobId],
                      ['表达式 / 时区', `${recCurrent.job.cronExpr ?? '—'} · ${recCurrent.job.timezone || 'UTC'}`],
                      ['目标设备', recCurrent.job.target ?? '—'],
                      ['下次触发', recCurrent.job.nextFireLocal || fmtMs(recCurrent.job.nextFireMs)],
                    ] as [string, string][])
                  : []),
              ]}
            />
          </div>
        )}
      </div>

      {editingJob && (
        <CronEditDrawer
          job={editingJob}
          onClose={() => setEditingJob(null)}
          onSaved={poll.refresh}
        />
      )}
    </div>
  )
}
