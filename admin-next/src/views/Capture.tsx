// 采集观测:消息观察(grants 授权面 + 观测读回)。敏感面:授权即审计。
// 2026-11-27 契约对齐(message_capture.go):创建授权的字段集由 sqlite.CaptureGrantRequest 严格约束
// (拒未知字段;此前模板 {"scope","ttlSeconds"} 必 400),模板改由 GET /grants/context 的授权上下文
// 生成——可信归属(expectedOwner)与已登记的 type11 接收器(expectedCallback)只能来自服务端;
// 设备档案四项(profileId/profileHash/appVersion)与会话标题由操作者按设备档案填写。
// 未启用时(503)本页只读:提示里的旗标名是 -enable-message-observations(此前写错)。
// 如实登记:启用态的「创建授权」未做过浏览器实测(服务端默认不启用,见 R15-RELEASE-GATE-E2E §11)。
import { useEffect, useState } from 'react'
import { createCaptureGrant, getCaptureGrantContext, getCaptureGrants, getObservations, revokeCaptureGrant } from '../api/endpoints'
import { ApiError } from '../api/client'
import type { CaptureGrantContext } from '../api/types'
import { usePolling } from '../state/live'
import { useTarget } from '../state/target'
import { Freshness } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage } from '../ui/util'

/** 授权体模板:除服务端上下文给出的字段外,其余为占位串,提交前必须替换。 */
export function grantTemplate(target: string, ctx: CaptureGrantContext): Record<string, unknown> {
  return {
    scopeKind: 'display_title_class',
    allowSameTitleRooms: true,
    target,
    policy: ctx.policy ?? 'incoming-text-snapshot-24h-v1',
    allowVisibleSnapshots: true,
    approvalRef: '<审批凭据代号(工单/变更单号)>',
    validUntil: ctx.maxValidUntil ?? '<毫秒时间戳,不晚于上下文的 maxValidUntil>',
    expectedOwner: ctx.expectedOwner,
    expectedCallback: ctx.expectedCallback,
    profileId: '<设备采集档案 profileId>',
    profileHash: '<设备采集档案哈希>',
    appVersion: '<设备端 App 版本>',
    roomType: 0,
    title: '<会话显示标题>',
  }
}

export default function Capture() {
  const toast = useToast()
  const target = useTarget()
  const grants = usePolling(() => (target ? getCaptureGrants(target) : Promise.resolve(null)), 15000)
  const obs = usePolling(() => (target ? getObservations({ target }) : Promise.resolve(null)), 8000)
  const ctx = usePolling(() => (target ? getCaptureGrantContext(target) : Promise.resolve(null)), 30000)
  const [grantBody, setGrantBody] = useState('')
  const [touched, setTouched] = useState(false)
  const [busy, setBusy] = useState(false)

  const off = grants.error instanceof ApiError && grants.error.status === 503
  const ready = !!ctx.data?.expectedOwner

  // 模板只生成一次(操作者改过就不再覆盖):必须拿到授权上下文才有真实字段可填。
  useEffect(() => {
    if (touched || grantBody || !target || !ctx.data?.expectedOwner) return
    setGrantBody(JSON.stringify(grantTemplate(target, ctx.data), null, 2))
  }, [ctx.data, target, grantBody, touched])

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

  const create = () => {
    let body: Record<string, unknown>
    try {
      body = JSON.parse(grantBody)
    } catch {
      toast.say('授权体不是合法 JSON', 'fault')
      return
    }
    if (!body || typeof body !== 'object' || Array.isArray(body)) {
      toast.say('授权体必须是 JSON 对象', 'fault')
      return
    }
    void op(() => createCaptureGrant(body), '授权已创建')
  }

  return (
    <div>
      <div className="page-head">
        <h2>采集观测</h2>
        <span className="page-sub">授权与读回均入审计 · 设备 {target ? <span className="mono">{target.slice(0, 12)}…</span> : '（读取中）'}</span>
        <span className="spacer" />
        <Freshness lastAt={obs.lastAt} onRefresh={obs.refresh} />
      </div>
      {off && (
        <div className="notice" role="status" style={{ marginTop: 12 }}>
          服务端未启用采集观测（消息观察面）：需以 <span className="mono">-enable-message-observations</span>、留存策略
          (<span className="mono">-enable-query-retention</span> 与 <span className="mono">-message-observation-policy</span>) 启动；本页只读。
        </div>
      )}

      <div className="notice is-warn">
        本面涉及消息内容读回:每次授权/撤销均入审计;授权有时效,不用即撤。
      </div>

      <div className="panel">
        <div className="panel-title">有效授权(grants)</div>
        <pre className="codeblock" style={{ maxHeight: 200, overflowY: 'auto' }}>{JSON.stringify(grants.data ?? {}, null, 2)}</pre>
        {!off && !target && <div className="field-hint">尚未确定设备作用域(舰队里没有设备),授权面不可用。</div>}
        <GrantOps
          disabled={busy || off || !target}
          onRevoke={(id) => op(() => revokeCaptureGrant(id), `已撤销 ${id.slice(0, 8)}…`, `撤销授权 ${id.slice(0, 8)}…?此动作入审计。`)}
        />
        <div className="field" style={{ marginTop: 12 }}>
          <label>新授权(JSON;字段集由服务端严格校验)</label>
          <textarea
            rows={10}
            value={grantBody}
            placeholder={off ? '服务端未启用采集观测,无法建授权' : '等待授权上下文(需该设备当前可信归属 + 已登记的消息回调接收器)…'}
            onChange={(e) => {
              setTouched(true)
              setGrantBody(e.target.value)
            }}
            className="mono"
            spellCheck={false}
          />
          <div className="field-hint">
            模板由服务端授权上下文生成:expectedOwner / expectedCallback / policy / validUntil 上限来自服务端,不可手填;
            尖括号占位串(approvalRef、profileId、profileHash、appVersion、title)与 roomType 须按设备采集档案逐项替换。
          </div>
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          <button
            className="btn btn-primary"
            data-testid="capture-create"
            disabled={busy || off || !ready || !grantBody}
            title={!ready && !off ? '尚未取到授权上下文(设备无当前可信归属,或未登记消息回调接收器)' : undefined}
            onClick={create}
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
