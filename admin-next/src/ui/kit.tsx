import { Fragment, useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'

/** 状态徽记:实墨=已发生,描边=未证实 */
export function Glyph({ cls, label }: { cls: string; label: string }) {
  return <span className={`glyph ${cls}`}>{label}</span>
}

/** 台账表格:列定义驱动,粘性表头,空/加载态 */
export interface Column<T> {
  key: string
  header: string
  render: (row: T) => ReactNode
  num?: boolean
  width?: string
}

export function DataTable<T extends object>(props: {
  columns: Column<T>[]
  rows: T[] | null | undefined
  loading?: boolean
  onRowClick?: (row: T) => void
  emptyHint?: string
  emptyTitle?: string
  rowKey: (row: T, i: number) => string
}) {
  const { columns, rows, loading, onRowClick, emptyHint, emptyTitle, rowKey } = props
  if (loading && !rows) {
    return (
      <div style={{ padding: '18px 4px', display: 'grid', gap: 10 }}>
        {[0, 1, 2, 3, 4].map((i) => (
          <div key={i} className="skel" style={{ width: `${88 - i * 7}%` }} />
        ))}
      </div>
    )
  }
  if (!rows || rows.length === 0) {
    return (
      <div className="ledger-empty">
        {emptyTitle ?? '暂无记录'}
        <div className="hint">{emptyHint ?? '台账如实登记:没有数据就是没有数据'}</div>
      </div>
    )
  }
  return (
    <div style={{ overflowX: 'auto' }}>
      <table className="ledger">
        <thead>
          <tr>
            {columns.map((c) => (
              <th key={c.key} className={c.num ? 'num' : undefined} style={c.width ? { width: c.width } : undefined}>
                {c.header}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((row, i) => (
            <tr
              key={rowKey(row, i)}
              className={onRowClick ? 'rowlink' : undefined}
              onClick={onRowClick ? () => onRowClick(row) : undefined}
            >
              {columns.map((c) => (
                <td key={c.key} className={c.num ? 'num' : undefined}>
                  {c.render(row)}
                </td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

/** 右侧抽屉:Esc 关闭,点遮罩关闭 */
export function Drawer(props: { title: ReactNode; onClose: () => void; children: ReactNode; closeLabel?: string }) {
  const { title, onClose, children } = props
  const ref = useRef<HTMLDivElement>(null)
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [onClose])
  return (
    <>
      <div className="drawer-scrim" onClick={onClose} aria-hidden />
      <div className="drawer" ref={ref} role="dialog" aria-modal>
        <div className="drawer-head">
          <h3>{title}</h3>
          <button className="btn btn-sm btn-ghost drawer-close" onClick={onClose}>
            关闭 Esc
          </button>
        </div>
        {children}
      </div>
    </>
  )
}

export function KeyValues(props: { items: [string, ReactNode][] }) {
  return (
    <dl className="kv">
      {props.items.map(([k, v]) => (
        <Fragment key={k}>
          <dt>{k}</dt>
          <dd>{v}</dd>
        </Fragment>
      ))}
    </dl>
  )
}

/** 分页器 */
export function Pager(props: {
  offset: number
  limit: number
  total?: number
  onPage: (offset: number) => void
}) {
  const { offset, limit, total, onPage } = props
  const hasPrev = offset > 0
  const hasNext = total === undefined ? true : offset + limit < total
  return (
    <div className="pager">
      <span className="num">
        {total === undefined ? `${offset + 1}–` : `${total === 0 ? 0 : offset + 1}–${Math.min(offset + limit, total ?? 0)}`}
        {total !== undefined ? ` / ${total}` : ''}
      </span>
      <button className="btn btn-sm" disabled={!hasPrev} onClick={() => onPage(Math.max(0, offset - limit))}>
        上一页
      </button>
      <button className="btn btn-sm" disabled={!hasNext} onClick={() => onPage(offset + limit)}>
        下一页
      </button>
    </div>
  )
}

/** 受控轮询节拍展示(右上角"n 秒前更新") */
export function Freshness(props: { lastAt: number | null; onRefresh: () => void }) {
  const [, tick] = useState(0)
  useEffect(() => {
    const t = setInterval(() => tick((n) => n + 1), 5000)
    return () => clearInterval(t)
  }, [])
  return (
    <span className="soft" style={{ fontSize: 11.5, marginRight: 8 }}>
      {props.lastAt ? `更新于 ${agoLite(props.lastAt)}` : ''}
      <button className="btn btn-sm btn-ghost" onClick={props.onRefresh} style={{ marginLeft: 6 }}>
        刷新
      </button>
    </span>
  )
}

function agoLite(ms: number): string {
  const s = Math.max(0, Math.floor((Date.now() - ms) / 1000))
  if (s < 60) return `${s}s 前`
  if (s < 3600) return `${Math.floor(s / 60)}m 前`
  return `${Math.floor(s / 3600)}h 前`
}
