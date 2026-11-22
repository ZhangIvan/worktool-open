// 审批闸:L2 高危指令决议。结构性消灭自批——决议须 approver 令牌,
// 管理令牌在此面会被 403 APPROVER_SCOPE_REQUIRED。
import { useMemo, useState } from 'react'
import { decideApproval, getApprovals } from '../api/endpoints'
import type { ApprovalRow } from '../api/types'
import { useAuth } from '../state/auth'
import { usePolling } from '../state/live'
import { cmdName, riskText, useCatalog } from '../state/catalog'
import { DataTable, Freshness, Glyph } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs, shortId, stateGlyph } from '../ui/util'

export default function Approvals() {
  const auth = useAuth()
  const toast = useToast()
  const cat = useCatalog()
  const poll = usePolling(() => getApprovals({ status: 'pending' }), 6000)
  const decided = usePolling(() => getApprovals({}), 20000)
  const [busy, setBusy] = useState(false)

  const rows = poll.data?.rows ?? poll.data?.approvals ?? []
  const all = decided.data?.rows ?? decided.data?.approvals ?? []

  const decide = async (id: string, decision: 'approve' | 'reject') => {
    if (!auth.approverToken) {
      toast.say('未持审批令牌:到登录页填 approver 令牌(管理令牌不能自批)', 'fault')
      return
    }
    const reason = decision === 'reject' ? prompt('驳回理由(入审计):') ?? '' : ''
    setBusy(true)
    try {
      await decideApproval(id, decision, reason || undefined, auth.approverToken)
      toast.say(decision === 'approve' ? '已批准' : '已驳回')
      await Promise.all([poll.refresh(), decided.refresh()])
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const cols = useMemo<Column<ApprovalRow>[]>(
    () => [
      { key: 'id', header: '审批号', render: (r) => <span className="mono">{shortId(r.approvalId, 10)}</span> },
      { key: 'risk', header: '风险', render: (r) => riskText(cat, String(r.riskClass ?? '')) },
      {
        key: 'cmd',
        header: '指令',
        render: (r) => {
          const c = r.command as Record<string, unknown> | null | undefined
          if (!c) return <span className="soft">—</span>
          const t = Number(c.type ?? 0)
          return (
            <div>
              <b>{cmdName(cat, t) ?? '未知指令'}</b>
              <div className="cell-sub mono">{t} → {shortId(String(c.target ?? ''), 8)}</div>
            </div>
          )
        },
      },
      { key: 'created', header: '产生', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.createdAtMs)}</span> },
      {
        key: 'ops',
        header: '决议',
        render: (r) => (
          <span style={{ display: 'inline-flex', gap: 6 }}>
            <button className="btn btn-sm btn-primary" disabled={busy || !auth.approverToken} onClick={() => decide(r.approvalId, 'approve')}>批准</button>
            <button className="btn btn-sm btn-danger" disabled={busy || !auth.approverToken} onClick={() => decide(r.approvalId, 'reject')}>驳回</button>
          </span>
        ),
      },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [busy, auth.approverToken, cat],
  )

  const historyCols = useMemo<Column<ApprovalRow>[]>(
    () => [
      { key: 'id', header: '审批号', render: (r) => <span className="mono">{shortId(r.approvalId, 10)}</span> },
      { key: 'status', header: '结果', render: (r) => <Glyph {...stateGlyph(r.decision || r.status)} /> },
      { key: 'risk', header: '风险', render: (r) => riskText(cat, String(r.riskClass ?? '')) },
      { key: 'at', header: '决议时间', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.decidedAtMs)}</span> },
      { key: 'reason', header: '理由', render: (r) => <span className="muted">{r.reason || '—'}</span> },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [cat],
  )

  return (
    <div>
      <div className="page-head">
        <h2>审批闸</h2>
        <span className="page-sub">
          {auth.approverToken ? '持审批令牌' : '只读模式(未持 approver 令牌)'} · {rows.length} 件待决
        </span>
        <span className="spacer" />
        <Freshness lastAt={poll.lastAt} onRefresh={poll.refresh} />
      </div>

      {!auth.approverToken && (
        <div className="notice is-warn">
          决议需要独立的审批令牌;管理令牌在本面结构性 403(消灭自批)。退出后用双令牌重新启封即可。
        </div>
      )}

      <DataTable
        columns={cols}
        rows={rows}
        loading={poll.loading}
        rowKey={(r) => r.approvalId}
        emptyHint="没有待决的 L2 指令"
        emptyTitle="闸门清净"
      />

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">决议历史(全量投影)</div>
        <DataTable columns={historyCols} rows={all} rowKey={(r) => `${r.approvalId}-${r.decidedAtMs ?? 0}`} emptyHint="尚无决议记录" />
      </div>
    </div>
  )
}
