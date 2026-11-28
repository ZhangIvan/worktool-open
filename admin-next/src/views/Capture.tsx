// 采集观测:消息观察(grants 授权面 + 观测读回)。敏感面:授权即审计。
// 2026-11-27 契约对齐(message_capture.go):创建授权的字段集由 sqlite.CaptureGrantRequest 严格约束
// (拒未知字段;此前模板 {"scope","ttlSeconds"} 必 400),模板改由 GET /grants/context 的授权上下文
// 生成——可信归属(expectedOwner)与已登记的 type11 接收器(expectedCallback)只能来自服务端;
// 设备档案四项(profileId/profileHash/appVersion)与会话标题由操作者按设备档案填写。
// 未启用时(503)本页只读:提示里的旗标名是 -enable-message-observations(此前写错)。
// 2026-11-28 启用态真点击 E2E(test/e2e/admin-next/admin-capture-e2e.mjs)暴露并修掉的四处:
//  ① 策略状态此前只埋在观测 JSON 里,且创建/撤销后只刷新 grants 不刷新 obs(8s 轮询才跟上)——
//     现由服务端 policyState(disabled|approval_required|ready)显式成徽记,授权动作后与 grants 一起即时刷新;
//  ② 「未启用」只认 grants 的 503:服务端开了留存但没开 -enable-message-observations 时各接口都是 200,
//     按钮只是灰掉、tooltip 还把原因说成「缺归属/接收器」——现同时看 policyState=disabled / ctx.enabled=false;
//  ③ 创建响应(grantId/validUntil/captureMode)此前被丢弃,操作者只能去列表 JSON 里找 grantId——现当场显示;
//     模板补上服务端上下文 advertised 的 captureMode(single_snapshot_v1 = 单次快照额度;删掉该字段 = 持续采集)。
//  ④ 轮询不随设备作用域重启(state/live.ts usePolling 新增 deps):首次进入时 target 异步才到,首轮只拿到 null,
//     授权上下文要等满 30s 周期才出现——模板空白、「创建授权」灰掉且 tooltip 把原因说错。
import { useEffect, useState } from 'react'
import { createCaptureGrant, getCaptureGrantContext, getCaptureGrants, getObservations, revokeCaptureGrant } from '../api/endpoints'
import { ApiError } from '../api/client'
import type { CaptureGrantContext } from '../api/types'
import { usePolling } from '../state/live'
import { useTarget } from '../state/target'
import { Freshness, Glyph } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage, fmtMs } from '../ui/util'

/** 服务端认可的单次快照模式(sqlite.CaptureSingleSnapshot);模板只在上下文列出它时带上。 */
const SINGLE_SNAPSHOT = 'single_snapshot_v1'

/** 授权体模板:除服务端上下文给出的字段外,其余为占位串,提交前必须替换。 */
export function grantTemplate(target: string, ctx: CaptureGrantContext): Record<string, unknown> {
  const modes = Array.isArray(ctx.supportedCaptureModes) ? ctx.supportedCaptureModes : []
  const body: Record<string, unknown> = {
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
  // captureMode 是可选字段:缺省 = 持续采集;single_snapshot_v1 = 该授权只占一次快照额度(用后 budgetSpent)。
  return modes.includes(SINGLE_SNAPSHOT) ? { captureMode: SINGLE_SNAPSHOT, ...body } : body
}

/** 策略状态 → 徽记(server policyState 原样显示;徽记只负责让人一眼分清三类)。 */
export function policyView(state: string | undefined, enabled: boolean | undefined): { cls: string; label: string; hint: string } {
  switch (state) {
    case 'ready':
      return { cls: 'is-ok t-ok', label: 'ready', hint: '该设备已有可接受匹配快照的有效授权;授权有时效,不用即撤。' }
    case 'approval_required':
      return { cls: 'is-warn t-warn', label: 'approval_required', hint: '该设备尚无可接受快照的有效授权:按设备采集档案填写下方授权体并创建。' }
    case 'disabled':
      return { cls: 'is-idle t-idle', label: 'disabled', hint: '服务端未启用采集观测(启动旗标关闭),本页只读。' }
    default:
      return enabled === false
        ? { cls: 'is-idle t-idle', label: 'disabled', hint: '服务端未启用采集观测(启动旗标关闭),本页只读。' }
        : { cls: 'is-idle t-idle', label: '…', hint: '读取中。' }
  }
}

interface CreatedGrant {
  grantId: string
  validUntil?: number
  captureMode?: string
}

type OpResult = { ok: true; value: unknown } | { ok: false }

export default function Capture() {
  const toast = useToast()
  const target = useTarget()
  // 三个轮询都随 target 重启:作用域是异步到的(设备台账首台/深链),不重启则首轮只会拿到 null,
  // 授权上下文要等满 30s 周期才来(2026-11-28 真点击 E2E 首次暴露)。
  const grants = usePolling(() => (target ? getCaptureGrants(target) : Promise.resolve(null)), 15000, [target])
  const obs = usePolling(() => (target ? getObservations({ target }) : Promise.resolve(null)), 8000, [target])
  const ctx = usePolling(() => (target ? getCaptureGrantContext(target) : Promise.resolve(null)), 30000, [target])
  const [grantBody, setGrantBody] = useState('')
  const [touched, setTouched] = useState(false)
  const [busy, setBusy] = useState(false)
  const [created, setCreated] = useState<CreatedGrant | null>(null)

  const page = obs.data as { policyState?: string; enabled?: boolean; snapshotSemantics?: string } | null
  const policyState = page?.policyState
  // 三种「未启用」:留存面整体未开(各接口 503)/ 留开但采集旗标关(policyState=disabled)/ 上下文自报 enabled=false。
  const retention503 = grants.error instanceof ApiError && grants.error.status === 503
  const off = retention503 || policyState === 'disabled' || ctx.data?.enabled === false
  const ready = !!ctx.data?.expectedOwner
  const pv = policyView(off ? 'disabled' : policyState, page?.enabled ?? ctx.data?.enabled)
  const shownPolicy = off ? 'disabled' : (policyState ?? '')

  // 模板只生成一次(操作者改过就不再覆盖):必须拿到授权上下文才有真实字段可填。
  useEffect(() => {
    if (touched || grantBody || !target || !ctx.data?.expectedOwner) return
    setGrantBody(JSON.stringify(grantTemplate(target, ctx.data), null, 2))
  }, [ctx.data, target, grantBody, touched])

  // 授权动作后 grants 与 obs 一起刷新:policyState 在观测读回里,只刷 grants 会让徽记晚 8s 才变。
  const op = async (fn: () => Promise<unknown>, ok: string, confirmText?: string): Promise<OpResult> => {
    if (confirmText && !confirm(confirmText)) return { ok: false }
    setBusy(true)
    try {
      const value = await fn()
      toast.say(ok)
      await Promise.all([grants.refresh(), obs.refresh()])
      return { ok: true, value }
    } catch (e) {
      toast.say(errMessage(e), 'fault')
      return { ok: false }
    } finally {
      setBusy(false)
    }
  }

  const create = async () => {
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
    const r = await op(() => createCaptureGrant(body), '授权已创建')
    if (!r.ok) return
    const v = r.value as Record<string, unknown> | null
    if (v && typeof v === 'object' && typeof v.grantId === 'string') {
      setCreated({
        grantId: v.grantId,
        validUntil: typeof v.validUntil === 'number' ? v.validUntil : undefined,
        captureMode: typeof v.captureMode === 'string' ? v.captureMode : undefined,
      })
    }
  }

  const revoke = async (id: string) => {
    const r = await op(() => revokeCaptureGrant(id), `已撤销 ${id.slice(0, 8)}…`, `撤销授权 ${id.slice(0, 8)}…?此动作入审计。`)
    if (r.ok) setCreated((c) => (c?.grantId === id ? null : c))
  }

  const createTitle = off
    ? '服务端未启用采集观测,无法建授权'
    : !ready
      ? '尚未取到授权上下文(设备无当前可信归属,或未登记消息回调接收器)'
      : undefined

  return (
    <div>
      <div className="page-head">
        <h2>采集观测</h2>
        <span className="page-sub">授权与读回均入审计 · 设备 {target ? <span className="mono">{target.slice(0, 12)}…</span> : '（读取中）'}</span>
        <span className="spacer" />
        <Freshness lastAt={obs.lastAt} onRefresh={obs.refresh} />
      </div>

      <div className="notice" role="status" data-testid="capture-policy" data-policy={shownPolicy} style={{ marginTop: 12 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
          <span>策略状态</span>
          <Glyph cls={pv.cls} label={pv.label} />
          {page?.snapshotSemantics && <span className="mono" style={{ fontSize: 11 }}>{page.snapshotSemantics}</span>}
        </div>
        <div className="field-hint" style={{ marginTop: 4 }}>{pv.hint}</div>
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
        {created && (
          <div className="notice" role="status" data-testid="capture-grant-created" style={{ marginTop: 12, marginBottom: 0 }}>
            <div>
              已建立授权 <b className="mono">{created.grantId}</b> · 有效至 {fmtMs(created.validUntil)} ·{' '}
              {created.captureMode ?? '持续采集(未限定 captureMode)'}。撤销时把 grantId 填入下方。
            </div>
          </div>
        )}
        <GrantOps disabled={busy || off || !target} onRevoke={revoke} />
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
            尖括号字段(approvalRef、profileId、profileHash、appVersion、title)与 roomType 是待替换的模板值,须按设备采集档案逐项替换;
            captureMode={SINGLE_SNAPSHOT} 为单次快照额度(服务端 supportedCaptureModes 列出),删掉该字段即持续采集。
          </div>
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          <button
            className="btn btn-primary"
            data-testid="capture-create"
            disabled={busy || off || !ready || !grantBody}
            title={createTitle}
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

function GrantOps({ disabled, onRevoke }: { disabled: boolean; onRevoke: (grantId: string) => Promise<void> }) {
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
      <button className="btn btn-sm btn-danger" data-testid="capture-revoke" disabled={disabled || id.length < 4} onClick={() => void onRevoke(id.trim())}>
        撤销授权
      </button>
    </div>
  )
}
