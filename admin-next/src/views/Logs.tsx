// 日志与审计:执行轨迹 + 审计台账(可导出 jsonl/csv)。
import { useMemo, useState } from 'react'
import { auditExportUrl, getAuditLogs, getExecutionLogs } from '../api/endpoints'
import { usePolling } from '../state/live'
import { cmdLabel, useCatalog } from '../state/catalog'
import { DataTable, Freshness } from '../ui/kit'
import type { Column } from '../ui/kit'
import { fmtMs } from '../ui/util'
import type { AuditLogRow, ExecutionLogRow } from '../api/types'

export default function Logs() {
  const cat = useCatalog()
  const [tab, setTab] = useState<'exec' | 'audit'>('exec')
  const exec = usePolling(getExecutionLogs, 8000)
  const audit = usePolling(getAuditLogs, 12000)

  const execRows = exec.data?.rows ?? exec.data?.events ?? []
  const auditRows = audit.data?.rows ?? audit.data?.entries ?? []

  const execCols = useMemo<Column<ExecutionLogRow>[]>(
    () => [
      { key: 't', header: '时间', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.atMs)}</span> },
      { key: 'cmd', header: '指令', render: (r) => <span className="mono">{r.commandId || '—'}</span> },
      { key: 'target', header: '目标', render: (r) => <span className="mono muted">{r.target || '—'}</span> },
      { key: 'type', header: '类型', render: (r) => <span className="tag">{cmdLabel(cat, r.type)}</span> },
      { key: 'state', header: '状态', render: (r) => String(r.state ?? '—') },
      { key: 'detail', header: '细节', render: (r) => <span className="muted" style={{ fontSize: 12 }}>{r.detail || '—'}</span> },
    ],
    [cat],
  )

  const auditCols = useMemo<Column<AuditLogRow>[]>(
    () => [
      { key: 't', header: '时间', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.atMs)}</span> },
      { key: 'kind', header: '类别', render: (r) => <span className="tag">{r.kind}</span> },
      { key: 'actor', header: '操作者', render: (r) => <span className="mono muted">{r.actor || '—'}</span> },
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
            <a className="btn btn-sm" href={auditExportUrl('jsonl')}>导出 jsonl</a>
            <a className="btn btn-sm" href={auditExportUrl('csv')}>导出 csv</a>
          </span>
        )}
        <Freshness lastAt={(tab === 'exec' ? exec : audit).lastAt} onRefresh={(tab === 'exec' ? exec : audit).refresh} />
      </div>

      <div className="filterbar">
        <button className={`btn btn-sm${tab === 'exec' ? ' btn-primary' : ''}`} onClick={() => setTab('exec')}>指令执行轨迹</button>
        <button className={`btn btn-sm${tab === 'audit' ? ' btn-primary' : ''}`} onClick={() => setTab('audit')}>系统审计台账</button>
      </div>

      {tab === 'exec' ? (
        <DataTable columns={execCols} rows={execRows} loading={exec.loading} rowKey={(r, i) => `${r.commandId}-${i}`} emptyHint="尚无执行轨迹" />
      ) : (
        <DataTable columns={auditCols} rows={auditRows} loading={audit.loading} rowKey={(r, i) => `${r.id ?? i}`} emptyHint="暂无审计记录" />
      )}
    </div>
  )
}
