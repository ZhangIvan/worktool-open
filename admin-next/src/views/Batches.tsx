// 批次:批量执行合同(建批/列表/提交/取消)。行编辑归 C2 轮补全。
import { useMemo } from 'react'
import { getBatches, cancelBatch, submitBatch } from '../api/endpoints'
import type { BatchRow } from '../api/types'
import { usePolling } from '../state/live'
import { DataTable, Freshness, Glyph } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs, stateGlyph } from '../ui/util'

export default function Batches() {
  const toast = useToast()
  const poll = usePolling(getBatches, 10000)
  const rows = poll.data?.rows ?? poll.data?.batches ?? []

  const op = async (fn: () => Promise<unknown>, ok: string) => {
    try {
      await fn()
      toast.say(ok)
      await poll.refresh()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    }
  }

  const cols = useMemo<Column<BatchRow>[]>(
    () => [
      { key: 'id', header: '批次', render: (r) => <span className="mono">{r.batchId}</span> },
      { key: 'name', header: '名称', render: (r) => r.name || '—' },
      { key: 'status', header: '状态', render: (r) => <Glyph {...stateGlyph(r.status)} /> },
      {
        key: 'progress',
        header: '行进度',
        num: true,
        render: (r) => (
          <span className="num">
            {String(r.submitted ?? 0)}/{String(r.total ?? '?')}
            {r.failed ? <span style={{ color: 'var(--fault)' }}> ·{String(r.failed)}败</span> : null}
            {r.cancelled ? <span className="muted"> ·{String(r.cancelled)}销</span> : null}
          </span>
        ),
      },
      { key: 'created', header: '创建', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.createdAtMs)}</span> },
      {
        key: 'ops',
        header: '操作',
        render: (r) =>
          r.status === 'draft' ? (
            <span style={{ display: 'inline-flex', gap: 6 }}>
              <button className="btn btn-sm btn-primary" onClick={() => op(() => submitBatch(r.batchId), '已提交')}>提交</button>
              <button className="btn btn-sm btn-danger" onClick={() => op(() => cancelBatch(r.batchId), '已取消')}>取消</button>
            </span>
          ) : (
            <span className="soft">—</span>
          ),
      },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [],
  )

  return (
    <div>
      <div className="page-head">
        <h2>批次</h2>
        <span className="page-sub">{rows.length} 个 · 10s 节拍</span>
        <span className="spacer" />
        <Freshness lastAt={poll.lastAt} onRefresh={poll.refresh} />
      </div>
      <DataTable columns={cols} rows={rows} loading={poll.loading} rowKey={(r) => r.batchId} emptyHint="尚无批次;批次可经 OpenAPI 或服务端工具建立" />
    </div>
  )
}
