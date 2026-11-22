// 设置:guard 限流 / 熔断 / 加密 / 白名单 / 令牌(只读+轮换)。
// 治理面动作少而重:每个动作都入审计。
import { useState } from 'react'
import { getSettings, getTokens, putEncryptionSettings, putGuardSettings, resetBreaker, rotateToken } from '../api/endpoints'
import { usePolling } from '../state/live'
import { Freshness } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage } from '../ui/util'

export default function Settings() {
  const toast = useToast()
  const st = usePolling(getSettings, 30000)
  const tokens = usePolling(getTokens, 30000)
  const [busy, setBusy] = useState(false)
  const [guardText, setGuardText] = useState<string | null>(null)

  const guardDraft = guardText ?? JSON.stringify((st.data?.guard as Record<string, unknown>) ?? {}, null, 2)

  const saveGuard = async () => {
    setBusy(true)
    try {
      await putGuardSettings(JSON.parse(guardDraft))
      toast.say('guard 策略已更新')
      setGuardText(null)
      await st.refresh()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const act = async (fn: () => Promise<unknown>, ok: string, confirmText?: string) => {
    if (confirmText && !confirm(confirmText)) return
    setBusy(true)
    try {
      await fn()
      toast.say(ok)
      await st.refresh()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  return (
    <div>
      <div className="page-head">
        <h2>治理设置</h2>
        <span className="page-sub">动作少而重 · 全部入审计</span>
        <span className="spacer" />
        <Freshness lastAt={st.lastAt} onRefresh={st.refresh} />
      </div>

      <div className="panel">
        <div className="panel-title">guard 限流策略(配对面/配对码)</div>
        <textarea rows={8} value={guardDraft} onChange={(e) => setGuardText(e.target.value)} className="mono" spellCheck={false} />
        <div style={{ marginTop: 10 }}>
          <button className="btn btn-primary" disabled={busy} onClick={saveGuard}>保存 guard</button>
        </div>
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">熔断器</div>
        <pre className="codeblock">{JSON.stringify((st.data?.breaker as Record<string, unknown>) ?? { note: '快照无熔断节(可能未接线)' }, null, 2)}</pre>
        <button className="btn" disabled={busy} onClick={() => act(resetBreaker, '熔断已人工复位', '人工复位熔断器?此动作入审计。')}>人工复位</button>
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">通讯加密(FR-43)</div>
        <pre className="codeblock">{JSON.stringify((st.data?.encryption as Record<string, unknown>) ?? {}, null, 2)}</pre>
        <div style={{ display: 'flex', gap: 8 }}>
          <button className="btn" disabled={busy} onClick={() => act(() => putEncryptionSettings({ enabled: true }), '已请求开启加密')}>开启</button>
          <button className="btn" disabled={busy} onClick={() => act(() => putEncryptionSettings({ enabled: false }), '已请求关闭加密', '关闭会话加密?设备需重新协商。')}>关闭</button>
        </div>
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">API 令牌(只读投影:仅 hash 前 8 位)</div>
        <pre className="codeblock" style={{ maxHeight: 260, overflowY: 'auto' }}>{JSON.stringify(tokens.data ?? {}, null, 2)}</pre>
        <p className="field-hint">轮换:取 prefix 后点击(将发新令牌,旧令牌进入轮换窗口)。</p>
        <PrefixRotate disabled={busy} onRotate={(p) => act(() => rotateToken(p), `已轮换 ${p}`)} />
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">设置快照(全量)</div>
        <pre className="codeblock">{JSON.stringify(st.data ?? {}, null, 2)}</pre>
      </div>
    </div>
  )
}

function PrefixRotate({ disabled, onRotate }: { disabled: boolean; onRotate: (prefix: string) => void }) {
  const [p, setP] = useState('')
  return (
    <div style={{ display: 'flex', gap: 8, marginTop: 4 }}>
      <input value={p} onChange={(e) => setP(e.target.value)} placeholder="hash 前 8 位" className="mono" style={{ padding: '6px 9px', border: '1px solid var(--hairline-strong)', borderRadius: 6 }} />
      <button className="btn btn-danger" disabled={disabled || p.length < 4} onClick={() => onRotate(p.trim())}>轮换</button>
    </div>
  )
}
