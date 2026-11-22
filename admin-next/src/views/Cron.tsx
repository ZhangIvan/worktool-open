// 定时任务:列表 + 启停/删除 + cron 预览。
import { useMemo, useState } from 'react'
import { createCronJob, deleteCronJob, getCronJobs, previewCronJob, setCronJobEnabled } from '../api/endpoints'
import type { CronJob } from '../api/types'
import { usePolling } from '../state/live'
import { DataTable, Freshness, Glyph } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { ago, errMessage, fmtMs } from '../ui/util'

export default function Cron() {
  const toast = useToast()
  const poll = usePolling(getCronJobs, 10000)
  const [busy, setBusy] = useState(false)
  const [expr, setExpr] = useState('0 9 * * 1-5')
  const [tz, setTz] = useState('Asia/Shanghai')
  const [preview, setPreview] = useState<string | null>(null)
  const [creating, setCreating] = useState(false)

  const rows = poll.data?.jobs ?? poll.data?.rows ?? []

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
      { key: 'expr', header: '表达式', render: (r) => <span className="mono">{r.cronExpr}</span> },
      { key: 'tz', header: '时区', render: (r) => <span className="muted">{r.timezone || '—'}</span> },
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
    [busy],
  )

  const doPreview = async () => {
    try {
      const r = await previewCronJob({ cronExpr: expr, timezone: tz })
      setPreview(JSON.stringify(r, null, 2))
    } catch (e) {
      setPreview(`预览失败:${errMessage(e)}`)
    }
  }

  const doCreate = async () => {
    setCreating(true)
    try {
      await createCronJob({ name: `cron-${Date.now()}`, cronExpr: expr, timezone: tz, command: {} })
      toast.say('已创建(空指令骨架,请到服务端补全 command 载荷)')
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
        <span className="page-sub">{rows.length} 个 · 10s 节拍</span>
        <span className="spacer" />
        <Freshness lastAt={poll.lastAt} onRefresh={poll.refresh} />
      </div>

      <DataTable columns={cols} rows={rows} loading={poll.loading} rowKey={(r) => r.jobId} emptyHint="尚无定时任务;先在下方试表达式" />

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">表达式工作台</div>
        <div className="field-row">
          <div className="field">
            <label>cron 表达式</label>
            <input value={expr} onChange={(e) => setExpr(e.target.value)} className="mono" spellCheck={false} />
          </div>
          <div className="field">
            <label>时区</label>
            <input value={tz} onChange={(e) => setTz(e.target.value)} className="mono" />
          </div>
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          <button className="btn" onClick={doPreview}>预览触发</button>
          <button className="btn btn-primary" disabled={creating} onClick={doCreate}>按此创建骨架</button>
        </div>
        {preview && <pre className="codeblock">{preview}</pre>}
        <p className="field-hint">注:创建完整任务需 command 载荷;骨架创建后经服务端/批次车道补全(R8-C2 收紧项)。</p>
      </div>
    </div>
  )
}
