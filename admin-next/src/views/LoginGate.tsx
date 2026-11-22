import { useState } from 'react'
import { useAuth } from '../state/auth'
import { getOverview } from '../api/endpoints'
import { errMessage } from '../ui/util'

// 登录闸门:管理令牌必填,审批令牌可选(FR-53 分持:决议面独立身份)。
// 令牌由服务端签发(仅存 hash;首个令牌经引导流程,见 admin/README)。
export default function LoginGate() {
  const auth = useAuth()
  const [admin, setAdmin] = useState('')
  const [approver, setApprover] = useState('')
  const [err, setErr] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!admin.trim()) return
    setBusy(true)
    setErr(null)
    try {
      auth.signIn(admin.trim(), approver.trim() || undefined)
      // 验证:令牌错误会在首个请求触发 401 → unauthorized
      await getOverview()
    } catch (ex) {
      setErr(errMessage(ex))
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="gate-screen">
      <form className="gate-card" onSubmit={submit}>
        <div className="mark">WT·调度台</div>
        <div className="tagline">WorkTool-Open 管理面 · 数据不出你的内网</div>
        <div className="field">
          <label htmlFor="tk-admin">管理令牌</label>
          <input
            id="tk-admin"
            type="password"
            autoComplete="off"
            placeholder="admin scope · Bearer"
            value={admin}
            onChange={(e) => setAdmin(e.target.value)}
            autoFocus
          />
        </div>
        <div className="field">
          <label htmlFor="tk-approver">审批令牌(可选)</label>
          <input
            id="tk-approver"
            type="password"
            autoComplete="off"
            placeholder="approver scope · 决议专用,与管理令牌分持"
            value={approver}
            onChange={(e) => setApprover(e.target.value)}
          />
          <div className="field-hint">不填则审批页只读;管理令牌不能自批(P0-3)。</div>
        </div>
        {err && (
          <div className="notice is-fault" role="alert">
            {err}
          </div>
        )}
        <button className="btn btn-primary" style={{ width: '100%', marginTop: 6 }} disabled={busy || !admin.trim()}>
          {busy ? '核验中…' : '启封台账'}
        </button>
        <div className="field-hint" style={{ marginTop: 14, textAlign: 'center' }}>
          支持深链:<span className="mono">#token=…&amp;approver=…</span>(吸收后即从地址栏抹除)
        </div>
      </form>
    </div>
  )
}
