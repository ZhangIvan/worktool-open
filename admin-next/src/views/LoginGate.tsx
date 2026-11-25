import { useState } from 'react'
import { useAuth } from '../state/auth'
import { getOverviewWith } from '../api/endpoints'
import { errMessage } from '../ui/util'

// 登录:管理令牌必填,审批令牌可选(FR-53:决议面使用独立审批令牌)。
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
      // 先核验、后落盘(2026-11-26 无头浏览器 E2E 发现):此前先 signIn 把令牌写进状态与 localStorage
      // 再核验——错误令牌同样离开登录门、错误提示无处显示,且坏令牌被持久化(刷新后仍是「已登录」态)。
      // 现以候选令牌直接请求核验,通过后才持久化;失败则留在登录门并清除 401 标记。
      await getOverviewWith(admin.trim())
      auth.clearUnauthorized()
      auth.signIn(admin.trim(), approver.trim() || undefined)
    } catch (ex) {
      auth.clearUnauthorized()
      setErr(errMessage(ex))
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="gate-screen">
      <form className="gate-card" onSubmit={submit}>
        <div className="mark">WT·调度台</div>
        <div className="tagline">WorkTool-Open 管理台</div>
        <div className="field">
          <label htmlFor="tk-admin">管理令牌</label>
          <input
            id="tk-admin"
            type="password"
            autoComplete="off"
            placeholder="admin scope"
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
            placeholder="approver scope"
            value={approver}
            onChange={(e) => setApprover(e.target.value)}
          />
          <div className="field-hint">不填则审批页只读,管理令牌不能自批。</div>
        </div>
        {err && (
          <div className="notice is-fault" role="alert">
            {err}
          </div>
        )}
        <button className="btn btn-primary" style={{ width: '100%', marginTop: 6 }} disabled={busy || !admin.trim()}>
          {busy ? '核验中…' : '登录'}
        </button>
        <div className="field-hint" style={{ marginTop: 14, textAlign: 'center' }}>
          支持深链:<span className="mono">#token=…&amp;approver=…</span>(进入后即从地址栏抹除)
        </div>
      </form>
    </div>
  )
}
