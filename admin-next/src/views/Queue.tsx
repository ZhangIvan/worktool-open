// 队列:等待派发的指令(插队/移除/清空,含清队记录投影)。
// 2026-11-27 契约对齐(console.go handleQueueList / handleQueueClear):列表键是 `queue`
// (此前读 rows → 表格恒空、清空按钮恒禁用、插队/移除永不渲染);排队行没有 state;
// DELETE /queue(清空)是**按目标**的操作,必须带 ?target=——与设备作用域同口径。
import { useMemo, useState } from 'react'
import { getQueue, getQueueClears, queueClear, queuePriority, queueRemove } from '../api/endpoints'
import type { QueueRow } from '../api/types'
import { cmdName, riskText, useCatalog } from '../state/catalog'
import { usePolling } from '../state/live'
import { useTarget } from '../state/target'
import { DataTable, Freshness, Glyph } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs, shortId } from '../ui/util'

export default function Queue() {
  const toast = useToast()
  const cat = useCatalog()
  const poll = usePolling(getQueue, 6000)
  const target = useTarget()
  const scoped = target !== ''
  // 清队记录对账须带 target;作用域未知时不发请求(此前每次进页面都 400)
  const clears = usePolling(() => (scoped ? getQueueClears(target) : Promise.resolve(null)), 30000)
  const [busy, setBusy] = useState(false)
  const all = poll.data?.queue ?? []
  // 作用域已知时只列该目标的排队指令——清空就是按这个作用域执行的,两者必须同口径;
  // 作用域未知(还没有任何设备)时列出全部,清空不可用。
  const rows = scoped ? all.filter((r) => r.target === target) : all

  const op = async (fn: () => Promise<unknown>, ok: string) => {
    setBusy(true)
    try {
      await fn()
      toast.say(ok)
      await Promise.all([poll.refresh(), clears.refresh()])
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const typeCol: Column<QueueRow> = {
    key: 'type',
    header: '指令类型',
    render: (r) => (
      <div>
        <b>{cmdName(cat, r.type) ?? '未知指令'}</b>
        <div className="cell-sub mono">{String(r.type ?? '—')}</div>
      </div>
    ),
  }
  const targetCol: Column<QueueRow> = {
    key: 'target',
    header: '目标',
    render: (r) => <span className="mono muted">{shortId(r.target ?? '', 10)}</span>,
  }

  const cols = useMemo<Column<QueueRow>[]>(
    () => [
      { key: 'id', header: '指令', render: (r) => <span className="mono">{shortId(r.commandId, 10)}</span> },
      typeCol,
      ...(scoped ? [] : [targetCol]),
      { key: 'risk', header: '风险', render: (r) => riskText(cat, r.riskClass) },
      { key: 'pos', header: '队位', num: true, render: (r) => <span className="num">{r.position ?? '—'}</span> },
      { key: 'state', header: '状态', render: () => <Glyph cls="is-idle t-idle" label="排队中" /> },
      { key: 'created', header: '入队', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.createdAtMs)}</span> },
      {
        key: 'ops',
        header: '操作',
        render: (r) => (
          <span style={{ display: 'inline-flex', gap: 6 }}>
            <button className="btn btn-sm" disabled={busy} onClick={() => op(() => queuePriority(r.commandId), '已请求插队')}>插队</button>
            <button className="btn btn-sm btn-danger" disabled={busy} onClick={() => op(() => queueRemove(r.commandId), '已移除')}>移除</button>
          </span>
        ),
      },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [busy, cat, scoped],
  )

  return (
    <div>
      <div className="page-head">
        <h2>派发队列</h2>
        <span className="page-sub">
          {rows.length} 条等待冲刷{scoped ? <span className="mono"> · {shortId(target, 12)}</span> : null}
        </span>
        <span className="spacer" />
        <Freshness lastAt={poll.lastAt} onRefresh={poll.refresh} />
        <button
          className="btn btn-danger"
          title={scoped ? undefined : '尚未确定设备作用域:在地址栏加 ?target=<deviceId> 可指定'}
          disabled={busy || !scoped || rows.length === 0}
          onClick={() =>
            confirm(`清空 ${shortId(target, 12)} 的全部 ${rows.length} 条排队指令?此操作入审计。`) &&
            op(() => queueClear(target), '已清空')
          }
        >
          清空队列
        </button>
      </div>
      {!scoped && all.length > 0 && (
        <div className="notice">尚未确定设备作用域(舰队里没有设备):「清空队列」按目标执行,暂不可用;单条移除与插队不受影响。</div>
      )}
      {poll.error && <div className="notice is-fault">队列读取失败:{poll.error.message}</div>}

      <DataTable columns={cols} rows={rows} loading={poll.loading} rowKey={(r) => r.commandId} emptyHint="队列为空;新指令会先在此排队,随设备会话发出" emptyTitle="无排队指令" />

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">清队记录(审计投影{scoped ? <span className="mono"> · {shortId(target, 12)}</span> : ''})</div>
        <pre className="codeblock" style={{ maxHeight: 220, overflowY: 'auto' }}>
          {JSON.stringify(clears.data ?? { note: scoped ? '暂无清队记录' : '尚未确定设备作用域' }, null, 2)}
        </pre>
      </div>
    </div>
  )
}
