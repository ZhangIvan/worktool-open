// 采集观测:消息观察(grants 授权面 + 观测读回)。敏感面:授权即审计。
import { useState } from 'react'
import { createCaptureGrant, getCaptureGrants, getObservations, revokeCaptureGrant } from '../api/endpoints'
import { usePolling } from '../state/live'
import { Freshness } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage } from '../ui/util'

export default function Capture() {
  const toast = useToast()
  const grants = usePolling(getCaptureGrants, 15000)
  const obs = usePolling(getObservations, 8000)
  const [grantBody, setGrantBody] = useState('{"scope":"...","ttlSeconds":600}')
  const [busy, setBusy] = useState(false)

  const op = async (fn: () => Promise<unknown>, ok: string, confirmText?: string) => {
    if (confirmText && !confirm(confirmText)) return
    setBusy(true)
    try {
      await fn()
      toast.say(ok)
      await grants.refresh()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  return (
    <div>
      <div className="page-head">
        <h2>采集观测</h2>
        <span className="page-sub">消息观察面 · 授权留痕</span>
        <span className="spacer" />
        <Freshness lastAt={obs.lastAt} onRefresh={obs.refresh} />
      </div>

      <div className="notice is-warn">
        本面涉及消息内容读回:每次授权/撤销均入审计;授权有时效,不用即撤。
      </div>

      <div className="panel">
        <div className="panel-title">有效授权(grants)</div>
        <pre className="codeblock" style={{ maxHeight: 200, overflowY: 'auto' }}>{JSON.stringify(grants.data ?? {}, null, 2)}</pre>
        <GrantOps
          disabled={busy}
          onRevoke={(id) => op(() => revokeCaptureGrant(id), `已撤销 ${id.slice(0, 8)}…`, `撤销授权 ${id.slice(0, 8)}…?此动作入审计。`)}
        />
        <div className="field" style={{ marginTop: 12 }}>
          <label>新授权(JSON)</label>
          <textarea rows={3} value={grantBody} onChange={(e) => setGrantBody(e.target.value)} className="mono" spellCheck={false} />
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          <button
            className="btn btn-primary"
            disabled={busy}
            onClick={() => {
              try {
                op(() => createCaptureGrant(JSON.parse(grantBody)), '授权已创建')
              } catch {
                toast.say('授权体不是合法 JSON', 'fault')
              }
            }}
          >
            创建授权
          </button>
        </div>
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">观测读回(近期)</div>
        <pre className="codeblock" style={{ maxHeight: 320, overflowY: 'auto' }}>{JSON.stringify(obs.data ?? {}, null, 2)}</pre>
      </div>
    </div>
  )
}

function GrantOps({ disabled, onRevoke }: { disabled: boolean; onRevoke: (grantId: string) => void }) {
  const [id, setId] = useState('')
  return (
    <div style={{ display: 'flex', gap: 8 }}>
      <input
        value={id}
        onChange={(e) => setId(e.target.value)}
        placeholder="grantId(取自上方列表)"
        className="mono"
        style={{ padding: '6px 9px', border: '1px solid var(--hairline-strong)', borderRadius: 6 }}
      />
      <button className="btn btn-sm btn-danger" disabled={disabled || id.length < 4} onClick={() => onRevoke(id.trim())}>
        撤销授权
      </button>
    </div>
  )
}
