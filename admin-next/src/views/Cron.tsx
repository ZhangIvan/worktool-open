// 定时任务:列表 + 启停/删除 + cron 预览 + 创建。
// 2026-11-27 契约对齐(cron_admin.go):预览只认 ?expr=(此前传 cronExpr → 400);
// 创建体须含 target 与 type,且不得带未定义字段(此前发 {command:{}} 且无 target → 400)。
// 载荷合成与单发指令同式:{type:N, ...params};无 riskClass(恒按类型分级——
// L2 类型须先有常设审批,否则创建被拒)。
import { useEffect, useMemo, useState } from 'react'
import { createCronJob, deleteCronJob, getCronJobs, previewCronJob, setCronJobEnabled } from '../api/endpoints'
import type { CronJob } from '../api/types'
import { cmdLabel, riskText, useCatalog } from '../state/catalog'
import { usePolling } from '../state/live'
import { useTarget } from '../state/target'
import { DataTable, Freshness, Glyph } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { ago, errMessage, fmtMs, shortId } from '../ui/util'

/** 工作台默认指令的候选(均为只读查询,零副作用);必须存在于服务端目录,否则顺延。 */
const DEFAULT_CRON_TYPES = [513, 306, 505]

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
  const [preview, setPreview] = useState<string | null>(null)
  const [creating, setCreating] = useState(false)

  const rows = poll.data?.jobs ?? []
  const effectiveTarget = target.trim() || scope

  useEffect(() => {
    if (!cat || cat.byType.has(type)) return
    const pick =
      DEFAULT_CRON_TYPES.map((t) => cat.byType.get(t)).find(Boolean) ?? cat.commands.find((c) => c.risk === 'L0')
    if (pick) setType(pick.type)
  }, [cat, type])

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
      { key: 'cmd', header: '指令', render: (r) => <span style={{ fontSize: 12 }}>{cmdLabel(cat, r.type)} <span className="mono muted">{shortId(r.target ?? '', 8)}</span></span> },
      { key: 'expr', header: '表达式', render: (r) => <span className="mono">{r.cronExpr}</span> },
      { key: 'tz', header: '时区', render: (r) => <span className="muted">{r.timezone || '—'}</span> },
      { key: 'risk', header: '风险', render: (r) => riskText(cat, r.riskClass) },
      { key: 'enabled', header: '状态', render: (r) => (r.enabled ? <Glyph cls="is-ok t-ok" label="启用" /> : <Glyph cls="is-idle t-idle" label="停用" />) },
      { key: 'next', header: '下次', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{r.nextFireLocal || (r.nextFireMs ? fmtMs(r.nextFireMs) : '—')}</span> },
      { key: 'last', header: '上次', render: (r) => <span className="muted">{ago(r.lastFireMs)} {r.lastResult ? <span className="tag">{r.lastResult}</span> : null}</span> },
      {
        key: 'ops',
        header: '操作',
        render: (r) => (
          <span style={{ display: 'inline-flex', gap: 6 }}>
            <button className="btn btn-sm" disabled={busy} onClick={() => op(() => setCronJobEnabled(r.jobId, !r.enabled), r.enabled ? '已停用' : '已启用')}>
              {r.enabled ? '停用' : '启用'}
            </button>
            <button className="btn btn-sm btn-danger" disabled={busy} onClick={() => confirm(`删除任务 ${r.name || r.jobId}?`) && op(() => deleteCronJob(r.jobId), '已删除')}>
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

  const doCreate = async () => {
    let params: unknown
    try {
      params = JSON.parse(paramsText || '{}')
    } catch {
      toast.say('参数不是合法 JSON', 'fault')
      return
    }
    if (!params || typeof params !== 'object' || Array.isArray(params)) {
      toast.say('参数必须是 JSON 对象', 'fault')
      return
    }
    if (!effectiveTarget) {
      toast.say('目标设备必填(设备台账里有设备后自动带出,或手工填写 deviceId)', 'fault')
      return
    }
    setCreating(true)
    try {
      await createCronJob({
        name: name.trim() || `cron-${Date.now()}`,
        target: effectiveTarget,
        type,
        params: params as Record<string, unknown>,
        cronExpr: expr.trim(),
        timezone: tz.trim() || undefined,
      })
      toast.say('已创建(下次触发按表达式;设备不在线时指令入队)')
      await poll.refresh()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setCreating(false)
    }
  }

  return (
    <div>
      <div className="page-head">
        <h2>定时任务</h2>
        <span className="page-sub">{rows.length} 个</span>
        <span className="spacer" />
        <Freshness lastAt={poll.lastAt} onRefresh={poll.refresh} />
      </div>
      {poll.error && <div className="notice is-fault">任务列表读取失败:{poll.error.message}</div>}

      <DataTable columns={cols} rows={rows} loading={poll.loading} rowKey={(r) => r.jobId} emptyHint="尚无定时任务;先在下方试表达式" />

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
            <label>目标设备 ID{scope && !target.trim() ? <span className="muted">(取自设备台账首台)</span> : null}</label>
            <input value={target} placeholder={scope || 'deviceId'} onChange={(e) => setTarget(e.target.value)} className="mono" />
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
            <textarea rows={3} value={paramsText} onChange={(e) => setParamsText(e.target.value)} className="mono" spellCheck={false} />
          </div>
          <div className="field">
            <label>任务名(留空自动生成)</label>
            <input value={name} onChange={(e) => setName(e.target.value)} className="mono" />
          </div>
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          <button className="btn" onClick={doPreview}>预览触发</button>
          <button className="btn btn-primary" disabled={creating} onClick={doCreate}>创建任务</button>
        </div>
        {preview && <pre className="codeblock">{preview}</pre>}
        <p className="field-hint">风险级按指令类型自动判定;L2 类型须先有常设审批,否则创建被服务端拒绝(提示里带门码)。</p>
      </div>
    </div>
  )
}
