// 回调:投递目标配置 + 探测 + 投递日志。
import { useEffect, useState } from 'react'
import { getCallbackLogs, getCallbacks, saveCallbacks, testCallback } from '../api/endpoints'
import { usePolling } from '../state/live'
import { DataTable, Freshness, Glyph } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs, stateGlyph } from '../ui/util'
import type { CallbackLogRow } from '../api/types'

export default function Callbacks() {
  const toast = useToast()
  const cfg = usePolling(getCallbacks, 30000)
  const logs = usePolling(() => getCallbackLogs({}), 8000)
  const [url, setUrl] = useState('')
  const [secret, setSecret] = useState('')
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    const c = cfg.data as Record<string, unknown> | undefined
    if (c && !url) {
      const u = (c.callBackUrl ?? c.callbackUrl ?? '') as string
      setUrl(u)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [cfg.data])

  const rows = logs.data?.rows ?? logs.data?.logs ?? []

  const save = async () => {
    setBusy(true)
    try {
      await saveCallbacks({ callBackUrl: url, callbackUrl: url, ...(secret ? { secret } : {}) })
      toast.say('回调绑定已保存(每次保存都会更新授权版本)')
      await cfg.refresh()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const test = async () => {
    setBusy(true)
    try {
      await testCallback()
      toast.say('探测已发出(默认仅 loopback 接收器)')
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const cols: Column<CallbackLogRow>[] = [
    { key: 't', header: '时间', render: (r) => <span className="num muted" style={{ fontSize: 12 }}>{fmtMs(r.updatedAtMs ?? r.createdAtMs)}</span> },
    { key: 'kind', header: '类型', render: (r) => <span className="tag">{r.kind}</span> },
    { key: 'cmd', header: '指令', render: (r) => <span className="mono muted">{r.commandId || '—'}</span> },
    { key: 'status', header: '投递', render: (r) => <Glyph {...stateGlyph(r.status)} /> },
    { key: 'att', header: '重试', num: true, render: (r) => r.attempts ?? 0 },
    { key: 'err', header: '错误', render: (r) => <span className="muted mono" style={{ fontSize: 11.5 }}>{r.lastError || '—'}</span> },
  ]

  return (
    <div>
      <div className="page-head">
        <h2>回调投递</h2>
        <span className="page-sub">HMAC 签名 · 1/2/4s 重试 · 第 4 次死信</span>
        <span className="spacer" />
        <Freshness lastAt={logs.lastAt} onRefresh={logs.refresh} />
      </div>

      <div className="panel">
        <div className="panel-title">投递目标</div>
        <div className="field">
          <label>回调 URL</label>
          <input value={url} onChange={(e) => setUrl(e.target.value)} placeholder="https://your-host/callback" className="mono" />
          <div className="field-hint">默认仅 loopback 接收器可投递(安全边界);外发需服务端显式放行。</div>
        </div>
        <div className="field">
          <label>签名密钥(留空 = 不改)</label>
          <input type="password" value={secret} onChange={(e) => setSecret(e.target.value)} placeholder="X-WT-Signature: hex(HMAC(secret, ts.body))" />
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          <button className="btn btn-primary" disabled={busy} onClick={save}>保存绑定</button>
          <button className="btn" disabled={busy} onClick={test}>发探测</button>
        </div>
        <pre className="codeblock">{JSON.stringify(cfg.data ?? {}, null, 2)}</pre>
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">投递日志</div>
        <DataTable columns={cols} rows={rows} loading={logs.loading} rowKey={(r, i) => `${r.id ?? i}`} emptyHint="尚无投递记录" />
      </div>
    </div>
  )
}
