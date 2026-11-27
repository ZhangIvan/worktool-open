// 批次:批量执行合同(列表/提交/取消)。建批与行编辑归 C2 轮补全(可经 OpenAPI 或服务端工具建立)。
// 2026-11-27 契约对齐(batches_admin.go):列表键是 batches,名称键是 note(此前读 name → 恒「—」),
// 行数是 rowCount;status 是行级终态推导的投影 open | submitted | closed——提交/取消在 open 可用,
// 取消在 submitted 仍可用(仅取消仍排队的行);此前按 draft 渲染按钮 → 按钮永不出现。
import { useMemo, useState } from 'react'
import { cancelBatch, getBatches, submitBatch } from '../api/endpoints'
import type { BatchRow } from '../api/types'
import { usePolling } from '../state/live'
import { DataTable, Freshness, Glyph } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs } from '../ui/util'

const STATUS_LABEL: Record<string, string> = { open: '待提交', submitted: '已提交', closed: '已关闭' }

export default function Batches() {
  const toast = useToast()
  const poll = usePolling(getBatches, 10000)
  const [busy, setBusy] = useState(false)
  const rows = poll.data?.batches ?? []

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

  const cols = useMemo<Column<BatchRow>[]>(
    () => [
      { key: 'id', header: '批次', render: (r) => <span className="mono">{r.batchId}</span> },
      { key: 'name', header: '名称', render: (r) => <b>{r.note || '(未命名)'}</b> },
      { key: 'status', header: '状态', render: (r) => <Glyph {...glyphOf(r.status)} /> },
      { key: 'progress', header: '行数', num: true, render: (r) => <span className="num">{r.rowCount ?? '—'}</span> },
      { key: 'created', header: '创建', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.createdAtMs)}</span> },
      {
        key: 'ops',
        header: '操作',
        render: (r) => (
          <span style={{ display: 'inline-flex', gap: 6 }}>
            {r.status === 'open' ? (
              <button className="btn btn-sm btn-primary" disabled={busy} onClick={() => op(() => submitBatch(r.batchId), '已提交')}>提交</button>
            ) : null}
            {r.status === 'open' || r.status === 'submitted' ? (
              <button className="btn btn-sm btn-danger" disabled={busy} onClick={() => op(() => cancelBatch(r.batchId), '已取消(仅排队中的行;未取消行见审计)', `取消批次 ${r.batchId} 的排队行?`)}>取消</button>
            ) : (
              <span className="soft">—</span>
            )}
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
      <DataTable columns={cols} rows={rows} loading={poll.loading} rowKey={(r) => r.batchId} emptyHint="尚无批次;批次可经 OpenAPI 或服务端工具建立" />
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
