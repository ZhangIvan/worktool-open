// 调度总览:上半是「舰队带」(每台设备一枚脉冲格,点进设备页),
// 其下是「闸门」四个数字(待审批/排队/待投递/今日错误率)——
// 操作员真正的行动入口;再往下是最近回调台账。
import { useMemo } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { getDevices, getOverview } from '../api/endpoints'
import type { Device, RecentCallback } from '../api/types'
import { usePolling } from '../state/live'
import { DataTable, Glyph, Freshness } from '../ui/kit'
import type { Column } from '../ui/kit'
import { ago, fmtMs, pct, shortId, stateGlyph } from '../ui/util'

function pulseBars(seed: string, n = 9, on: boolean): number[] {
  // 稳定伪随机:同一设备每次渲染同一波形,不闪跳
  let h = 0
  for (let i = 0; i < seed.length; i++) h = (h * 31 + seed.charCodeAt(i)) >>> 0
  const out: number[] = []
  for (let i = 0; i < n; i++) {
    h = (h * 1103515245 + 12345) >>> 0
    out.push(4 + ((h >>> 16) % 15))
  }
  return on ? out : out.map(() => 3)
}

function FleetCell({ d, idx }: { d: Device; idx: number }) {
  const nav = useNavigate()
  const on = d.online && d.status === 'active'
  return (
    <div
      className={`fleet-cell${on ? '' : ' is-off'}`}
      style={{ animationDelay: `${idx * 55}ms` }}
      onClick={() => nav('/devices')}
      role="link"
      tabIndex={0}
      onKeyDown={(e) => e.key === 'Enter' && nav('/devices')}
      title={`${d.deviceName} · ${d.deviceId}`}
    >
      <div className="fc-name">{d.deviceName || shortId(d.deviceId)}</div>
      <div className="fc-id">{shortId(d.deviceId, 12)}</div>
      <div className="fc-bars" aria-hidden>
        {pulseBars(d.deviceId, 9, on).map((h, i) => (
          <i key={i} style={{ height: h }} />
        ))}
      </div>
      <div className="fc-row">
        <Glyph {...(d.online ? { cls: 'is-ok t-ok', label: '在线' } : stateGlyph(d.status))} />
        <span>{ago(d.lastSessionMs)}</span>
      </div>
    </div>
  )
}

export default function Overview() {
  const ov = usePolling(getOverview, 8000)
  const dev = usePolling(getDevices, 12000)
  const d = ov.data
  const devices = dev.data?.devices ?? []

  const cbCols = useMemo<Column<RecentCallback>[]>(
    () => [
      { key: 'time', header: '时间', render: (r) => <span className="num">{fmtMs(r.updatedAtMs)}</span> },
      { key: 'kind', header: '类型', render: (r) => <span className="tag">{r.kind}</span> },
      {
        key: 'cmd',
        header: '指令',
        render: (r) => (r.commandId ? <Link to={`/commands?focus=${r.commandId}`}>{shortId(r.commandId)}</Link> : '—'),
      },
      {
        key: 'status',
        header: '投递',
        render: (r) => <Glyph {...stateGlyph(r.status)} />,
      },
      { key: 'att', header: '重试', num: true, render: (r) => r.attempts },
      {
        key: 'err',
        header: '最后错误',
        render: (r) => <span className="muted mono" style={{ fontSize: 11.5 }}>{r.lastError || '—'}</span>,
      },
    ],
    [],
  )

  return (
    <div>
      <div className="page-head">
        <h2>调度总览</h2>
        <span className="page-sub">舰桥视角 · 8s 节拍</span>
        <span className="spacer" />
        <Freshness lastAt={ov.lastAt} onRefresh={ov.refresh} />
      </div>

      {ov.error && <div className="notice is-fault">总览拉取失败:{ov.error.message}</div>}

      <div className="panel" style={{ padding: '14px 16px 6px' }}>
        <div className="panel-title">舰队带 · {devices.length} 台</div>
        {dev.loading && !dev.data ? (
          <div className="skel" style={{ height: 90, marginBottom: 12 }} />
        ) : devices.length === 0 ? (
          <div className="ledger-empty" style={{ marginBottom: 12 }}>
            舰队为空
            <div className="hint">
              到 <Link to="/devices">设备页</Link> 签发配对码,App 填 6 位码入列。
            </div>
          </div>
        ) : (
          <div className="fleet-band">
            {devices.map((x, i) => (
              <FleetCell key={x.deviceId} d={x} idx={i} />
            ))}
          </div>
        )}
      </div>

      <div className="section-gap" />
      <div className="gates">
        <Link to="/approvals" style={{ textDecoration: 'none', color: 'inherit' }}>
          <div className={`gate${(d?.pendingApprovals ?? 0) > 0 ? ' is-warm' : ''}`}>
            <div className="g-label">待审批</div>
            <div className="g-num">{d?.pendingApprovals ?? '—'}</div>
            <div className="g-sub">L2 闸 · 需 approver 令牌</div>
          </div>
        </Link>
        <Link to="/queue" style={{ textDecoration: 'none', color: 'inherit' }}>
          <div className={`gate${(d?.queuedCommands ?? 0) > 0 ? ' is-warm' : ''}`}>
            <div className="g-label">排队指令</div>
            <div className="g-num">{d?.queuedCommands ?? '—'}</div>
            <div className="g-sub">等设备会话冲刷</div>
          </div>
        </Link>
        <Link to="/callbacks" style={{ textDecoration: 'none', color: 'inherit' }}>
          <div className={`gate${(d?.pendingCallbacks ?? 0) > 0 ? ' is-warm' : ''}`}>
            <div className="g-label">待投递回调</div>
            <div className="g-num">{d?.pendingCallbacks ?? '—'}</div>
            <div className="g-sub">outbox · 1/2/4s 重试</div>
          </div>
        </Link>
        <div className={`gate${(d?.todayErrorRate ?? 0) > 0.2 ? ' is-hot' : ''}`}>
          <div className="g-label">今日错误率</div>
          <div className="g-num">{d ? pct(d.todayErrorRate) : '—'}</div>
          <div className="g-sub num">
            {d ? `${d.todaySucceeded} 成 / ${d.todayFailed} 败 / 共 ${d.todayCommands}` : ' '}
          </div>
        </div>
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">最近回调(outbox 投递,10 条)</div>
        <DataTable
          columns={cbCols}
          rows={d?.recentCallbacks ?? []}
          loading={ov.loading}
          rowKey={(r) => String(r.id)}
          emptyHint="尚无回调投递记录"
        />
      </div>
    </div>
  )
}
