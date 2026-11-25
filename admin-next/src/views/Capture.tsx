// 采集观测:消息观察(grants 授权面 + 观测读回)。敏感面:授权即审计。
import { useState } from 'react'
import { createCaptureGrant, getCaptureGrants, getObservations, revokeCaptureGrant } from '../api/endpoints'
import { usePolling } from '../state/live'
import { useTarget } from '../state/target'
import { ApiError } from '../api/client'
import { Freshness } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage } from '../ui/util'

export default function Capture() {
  const toast = useToast()
  const target = useTarget()
  // 授权面与观测读回均须带 target;作用域未知时不发请求
  const grants = usePolling(() => (target ? getCaptureGrants(target) : Promise.resolve(null)), 15000)
  const obs = usePolling(() => (target ? getObservations({ target }) : Promise.resolve(null)), 8000)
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
        <span className="page-sub">授权与读回均入审计 · 设备 {target ? <span className="mono">{target.slice(0, 12)}…</span> : '（读取中）'}</span>
        <span className="spacer" />
        <Freshness lastAt={obs.lastAt} onRefresh={obs.refresh} />
      </div>
      {grants.error instanceof ApiError && grants.error.status === 503 && (
        <div className="notice" role="status" style={{ marginTop: 12 }}>
          服务端未启用采集观测（消息观察面）：需以 <span className="mono">-enable-message-capture</span> 与留存策略启动；本页只读。
        </div>
      )}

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
                op(() => createCaptureGrant({ target, ...JSON.parse(grantBody) }), '授权已创建')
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
        className="mono fb-input"
        style={{ width: 'auto', flex: 1 }}
      />
      <button className="btn btn-sm btn-danger" disabled={disabled || id.length < 4} onClick={() => onRevoke(id.trim())}>
        撤销授权
      </button>
    </div>
  )
}
