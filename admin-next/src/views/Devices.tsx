// 设备台账:列表 + 暂停/恢复/解绑 + 配对码签发 + 详情抽屉。
// 2026-11-27 契约对齐(admin.go pairingCodeResponse):配对码响应是 {pairingCode, expiresAt, ttlSeconds},
// 没有 expiresInMs(此前有效期后缀永不显示)。
import { useMemo, useState } from 'react'
import { deviceAction, getDevices, issuePairingCode } from '../api/endpoints'
import type { Device, PairingCodeIssued } from '../api/types'
import { usePolling } from '../state/live'
import { DataTable, Drawer, Freshness, Glyph, KeyValues } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { ago, errMessage, fmtMs, shortId, stateGlyph } from '../ui/util'

export default function Devices() {
  const toast = useToast()
  const poll = usePolling(getDevices, 10000)
  const [sel, setSel] = useState<Device | null>(null)
  const [pairing, setPairing] = useState<PairingCodeIssued | null>(null)
  const [busy, setBusy] = useState(false)

  const devices = poll.data?.devices ?? []

  const act = async (d: Device, action: 'pause' | 'resume' | 'unbind') => {
    if (action === 'unbind' && !confirm(`解绑 ${d.deviceName || d.deviceId}?设备需重新配对入列。`)) return
    setBusy(true)
    try {
      await deviceAction(d.deviceId, action)
      toast.say(`${d.deviceName || shortId(d.deviceId)} ${action === 'pause' ? '已暂停' : action === 'resume' ? '已恢复' : '已解绑'}`)
      await poll.refresh()
      setSel((s) => (s && s.deviceId === d.deviceId ? devices.find((x) => x.deviceId === d.deviceId) ?? null : s))
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const issue = async () => {
    setBusy(true)
    try {
      const r = await issuePairingCode()
      setPairing(r)
      toast.say('配对码已签发(单次有效,TTL 10 分钟)')
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const cols = useMemo<Column<Device>[]>(
    () => [
      {
        key: 'name',
        header: '设备',
        render: (d) => (
          <div>
            <b>{d.deviceName || '(未命名)'}</b>
            <div className="cell-sub mono">{shortId(d.deviceId, 14)}</div>
          </div>
        ),
      },
      {
        key: 'state',
        header: '状态',
        render: (d) => (
          <div style={{ display: 'grid', gap: 3 }}>
            <Glyph {...(d.online ? { cls: 'is-run t-run', label: '会话在线' } : { cls: 'is-idle t-idle', label: '离线' })} />
            <Glyph {...stateGlyph(d.status)} />
          </div>
        ),
      },
      { key: 'robot', header: '绑定机器人', render: (d) => (d.robotId ? <span className="mono">{shortId(d.robotId)}</span> : <span className="soft">未绑定</span>) },
      { key: 'ver', header: '客户端 / 企微', render: (d) => (
        <div className="muted" style={{ fontSize: 12 }}>
          {d.clientVersion || '—'} {d.wecomVersion ? <span className="cell-sub">企微 {d.wecomVersion}</span> : null}
        </div>
      ) },
      { key: 'epoch', header: '纪元', num: true, render: (d) => <span className="num">{d.epoch}</span> },
      { key: 'session', header: '最近会话', render: (d) => ago(d.lastSessionMs) },
      { key: 'paired', header: '配对于', render: (d) => <span className="muted num" style={{ fontSize: 12 }}>{fmtMs(d.pairedAtMs)}</span> },
      {
        key: 'ops',
        header: '操作',
        render: (d) => (
          <span style={{ display: 'inline-flex', gap: 6 }} onClick={(e) => e.stopPropagation()}>
            {d.status === 'paused' ? (
              <button className="btn btn-sm" disabled={busy} onClick={() => act(d, 'resume')}>恢复</button>
            ) : (
              <button className="btn btn-sm" disabled={busy} onClick={() => act(d, 'pause')}>暂停</button>
            )}
            <button className="btn btn-sm btn-danger" disabled={busy} onClick={() => act(d, 'unbind')}>解绑</button>
          </span>
        ),
      },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [busy, devices],
  )

  return (
    <div>
      <div className="page-head">
        <h2>设备台账</h2>
        <span className="page-sub">{devices.length} 台</span>
        <span className="spacer" />
        <Freshness lastAt={poll.lastAt} onRefresh={poll.refresh} />
        <button className="btn btn-primary" disabled={busy} onClick={issue}>
          签发配对码
        </button>
      </div>

      {pairing && (
        <div className="notice">
          新配对码:<b className="paircode">{pairing.pairingCode}</b>
          {pairing.ttlSeconds ? (
            <span className="muted" data-testid="pairing-ttl">
              (有效期 {pairing.ttlSeconds}s{pairing.expiresAt ? `,至 ${fmtMs(pairing.expiresAt)}` : ''})
            </span>
          ) : null}
          <div className="field-hint">App 配对面填:服务器地址 + 此码;单次有效,泄露即作废。</div>
          <button className="btn btn-sm btn-ghost" style={{ marginTop: 6 }} onClick={() => setPairing(null)}>收起</button>
        </div>
      )}

      {poll.error && <div className="notice is-fault">设备面拉取失败:{poll.error.message}</div>}

      <DataTable
        columns={cols}
        rows={devices}
        loading={poll.loading}
        rowKey={(d) => d.deviceId}
        onRowClick={setSel}
        emptyHint="先签发配对码,再在 App 内完成配对"
        emptyTitle="舰队还没有设备"
      />

      {sel && (
        <Drawer title={sel.deviceName || shortId(sel.deviceId)} onClose={() => setSel(null)}>
          <KeyValues
            items={[
              ['设备 ID', sel.deviceId],
              ['机器人', sel.robotId || '未绑定'],
              ['状态', <Glyph key="s" {...stateGlyph(sel.status)} />],
              ['会话', sel.online ? '在线(网关活连接)' : '离线'],
              ['令牌版本', String(sel.tokenVersion)],
              ['纪元', String(sel.epoch)],
              ['配对于', fmtMs(sel.pairedAtMs)],
              ['最近更新', fmtMs(sel.updatedAtMs)],
              ['最近会话', fmtMs(sel.lastSessionMs)],
              ['客户端版本', sel.clientVersion || '—'],
              ['企微版本', sel.wecomVersion || '—'],
            ]}
          />
          <div style={{ marginTop: 18, display: 'flex', gap: 8 }}>
            {sel.status === 'paused' ? (
              <button className="btn btn-primary" onClick={() => act(sel, 'resume')}>恢复调度</button>
            ) : (
              <button className="btn" onClick={() => act(sel, 'pause')}>暂停调度</button>
            )}
            <button className="btn btn-danger" onClick={() => act(sel, 'unbind')}>解绑</button>
          </div>
          <p className="field-hint" style={{ marginTop: 14 }}>
            暂停后的行为:新指令提交返回 409 拒收,v2 网关跳过本轮冲刷;v1 兼容面不检查此状态。
          </p>
        </Drawer>
      )}
    </div>
  )
}
