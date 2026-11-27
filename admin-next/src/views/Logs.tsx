// 日志与审计:执行轨迹 + 审计台账(可导出 jsonl/csv)。
// 2026-11-27 契约对齐(console.go handleExecutionLogs / handleAuditLogs / handleAuditExport):
// 执行轨迹的行是 edge/fromState/toState/event(此前「状态」列读 state → 恒「—」);
// 审计行的操作者键是 subject(此前读 actor → 恒「—」);导出端点只认 Authorization 头,
// 浏览器原生 <a href> 带不上令牌(此前恒 401)→ 经带鉴权的 fetch 取正文再落成下载。
import { useMemo, useState } from 'react'
import { auditExport, getAuditLogs, getExecutionLogs } from '../api/endpoints'
import type { AuditLogRow, ExecutionLogRow } from '../api/types'
import { cmdLabel, stateText, useCatalog } from '../state/catalog'
import { usePolling } from '../state/live'
import { DataTable, Freshness } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs } from '../ui/util'

export default function Logs() {
  const cat = useCatalog()
  const toast = useToast()
  const [tab, setTab] = useState<'exec' | 'audit'>('exec')
  const [exporting, setExporting] = useState(false)
  const exec = usePolling(getExecutionLogs, 8000)
  const audit = usePolling(getAuditLogs, 12000)

  const execRows = exec.data?.events ?? []
  const auditRows = audit.data?.entries ?? []

  const exportAs = async (format: 'jsonl' | 'csv') => {
    setExporting(true)
    try {
      const text = await auditExport(format)
      const blob = new Blob([text], { type: format === 'csv' ? 'text/csv;charset=utf-8' : 'application/x-ndjson' })
      const href = URL.createObjectURL(blob)
      const a = document.createElement('a')
      a.href = href
      a.download = `audit-export.${format}`
      a.style.display = 'none'
      document.body.appendChild(a)
      a.click()
      a.remove()
      setTimeout(() => URL.revokeObjectURL(href), 5000)
      toast.say(`已导出 ${format}(服务端返回 ${text.length} 字节)`)
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setExporting(false)
    }
  }

  const execCols = useMemo<Column<ExecutionLogRow>[]>(
    () => [
      { key: 't', header: '时间', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.atMs)}</span> },
      { key: 'cmd', header: '指令', render: (r) => <span className="mono">{r.commandId || '—'}</span> },
      { key: 'target', header: '目标', render: (r) => <span className="mono muted">{r.target || '—'}</span> },
      { key: 'type', header: '类型', render: (r) => <span className="tag">{cmdLabel(cat, r.type)}</span> },
      { key: 'edge', header: '边沿', render: (r) => <b className="mono">{r.edge || r.event || '—'}</b> },
      {
        key: 'state',
        header: '状态迁移',
        render: (r) => (
          <span style={{ fontSize: 12 }}>
            {stateText(cat, r.fromState)}
            <span className="muted"> → </span>
            <b>{stateText(cat, r.toState)}</b>
          </span>
        ),
      },
      { key: 'detail', header: '细节', render: (r) => <span className="muted" style={{ fontSize: 12 }}>{r.detail || '—'}</span> },
    ],
    [cat],
  )

  const auditCols = useMemo<Column<AuditLogRow>[]>(
    () => [
      { key: 't', header: '时间', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.atMs)}</span> },
      { key: 'kind', header: '类别', render: (r) => <span className="tag">{r.kind}</span> },
      { key: 'subject', header: '操作者 / 对象', render: (r) => <span className="mono muted">{r.subject || '—'}</span> },
      { key: 'detail', header: '内容', render: (r) => <span style={{ fontSize: 12 }}>{r.detail || '—'}</span> },
    ],
    [],
  )

  return (
    <div>
      <div className="page-head">
        <h2>日志与审计</h2>
        <span className="spacer" />
        {tab === 'audit' && (
          <span style={{ display: 'inline-flex', gap: 8 }}>
            <button className="btn btn-sm" disabled={exporting} onClick={() => exportAs('jsonl')}>导出 jsonl</button>
            <button className="btn btn-sm" disabled={exporting} onClick={() => exportAs('csv')}>导出 csv</button>
          </span>
        )}
        <Freshness lastAt={(tab === 'exec' ? exec : audit).lastAt} onRefresh={(tab === 'exec' ? exec : audit).refresh} />
      </div>

      <div className="filterbar">
        <button className={`btn btn-sm${tab === 'exec' ? ' btn-primary' : ''}`} onClick={() => setTab('exec')}>指令执行轨迹</button>
        <button className={`btn btn-sm${tab === 'audit' ? ' btn-primary' : ''}`} onClick={() => setTab('audit')}>系统审计台账</button>
      </div>

      {tab === 'exec' ? (
        <>
          {exec.error && <div className="notice is-fault">执行轨迹读取失败:{exec.error.message}</div>}
          <DataTable columns={execCols} rows={execRows} loading={exec.loading} rowKey={(r, i) => `${r.id ?? `${r.commandId}-${i}`}`} emptyHint="尚无执行轨迹" />
        </>
      ) : (
        <>
          {audit.error && <div className="notice is-fault">审计台账读取失败:{audit.error.message}</div>}
          <DataTable columns={auditCols} rows={auditRows} loading={audit.loading} rowKey={(r, i) => `${r.id ?? i}`} emptyHint="暂无审计记录" />
        </>
      )}
    </div>
  )
}
