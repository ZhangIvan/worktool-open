// 队列:等待派发的指令(插队/移除/清空,含清队记录投影)。
import { useMemo, useState } from 'react'
import { getQueue, getQueueClears, queueClear, queuePriority, queueRemove } from '../api/endpoints'
import type { QueueRow } from '../api/types'
import { usePolling } from '../state/live'
import { useTarget } from '../state/target'
import { cmdName, stateText, useCatalog } from '../state/catalog'
import { DataTable, Freshness, Glyph } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs, shortId, stateGlyph } from '../ui/util'

export default function Queue() {
  const toast = useToast()
  const cat = useCatalog()
  const poll = usePolling(() => getQueue(), 6000)
  const target = useTarget()
  // 清队记录对账须带 target;作用域未知时不发请求(此前每次进页面都 400)
  const clears = usePolling(() => (target ? getQueueClears(target) : Promise.resolve(null)), 30000)
  const [busy, setBusy] = useState(false)
  const rows = poll.data?.rows ?? []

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

  const cols = useMemo<Column<QueueRow>[]>(
    () => [
      { key: 'id', header: '指令', render: (r) => <span className="mono">{shortId(r.commandId, 10)}</span> },
      {
        key: 'type',
        header: '指令类型',
        render: (r) => (
          <div>
            <b>{cmdName(cat, r.type as number) ?? '未知指令'}</b>
            <div className="cell-sub mono">{String(r.type ?? '—')}</div>
          </div>
        ),
      },
      { key: 'target', header: '目标', render: (r) => <span className="mono muted">{shortId(r.target ?? '', 10)}</span> },
      { key: 'state', header: '状态', render: (r) => { const g = stateGlyph(r.state); return <Glyph cls={g.cls} label={stateText(cat, r.state)} /> } },
      { key: 'created', header: '入队', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.createdAtMs)}</span> },
      {
        key: 'ops',
        header: '操作',
        render: (r) => (
          <span style={{ display: 'inline-flex', gap: 6 }} onClick={(e) => e.stopPropagation()}>
            <button className="btn btn-sm" disabled={busy} onClick={() => op(() => queuePriority(r.commandId), '已请求插队')}>插队</button>
            <button className="btn btn-sm btn-danger" disabled={busy} onClick={() => op(() => queueRemove(r.commandId), '已移除')}>移除</button>
          </span>
        ),
      },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [busy, cat],
  )

  return (
    <div>
      <div className="page-head">
        <h2>派发队列</h2>
        <span className="page-sub">{rows.length} 条等待冲刷</span>
        <span className="spacer" />
        <Freshness lastAt={poll.lastAt} onRefresh={poll.refresh} />
        <button
          className="btn btn-danger"
          disabled={busy || rows.length === 0}
          onClick={() => confirm(`清空全部 ${rows.length} 条排队指令?此操作入审计。`) && op(() => queueClear(), '已清空')}
        >
          清空队列
        </button>
      </div>

      <DataTable columns={cols} rows={rows} loading={poll.loading} rowKey={(r) => r.commandId} emptyHint="队列为空;新指令会先在此排队,随设备会话发出" emptyTitle="无排队指令" />

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">清队记录(审计投影)</div>
        <pre className="codeblock" style={{ maxHeight: 220, overflowY: 'auto' }}>
          {JSON.stringify(clears.data ?? { note: '暂无清队记录' }, null, 2)}
        </pre>
      </div>
    </div>
  )
}
