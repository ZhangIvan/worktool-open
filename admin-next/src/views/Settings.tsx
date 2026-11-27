// 设置:guard 限流 / 熔断 / 加密 / 令牌(只读+轮换)。白名单、机器人回调绑定、设备配置下发、
// 事件回调开关等契约层已备、本页尚无界面(登记在 R15-RELEASE-GATE-E2E §11)。
// 治理面动作少而重:每个动作都入审计。
// 2026-11-27 契约对齐:PUT /settings/guard 只收 {l1WindowSeconds, l1MaxPerTx, whitelistDefaultDeny}
// (此前把快照整对象连同 source/configState 回传 → 拒未知字段 400);令牌轮换前缀须为 8..64 位
// 小写 hex,新令牌原文仅响应这一次返回(此前被丢弃 → 轮换成功却拿不到新令牌)。
import { useState } from 'react'
import { getSettings, getTokens, putEncryptionSettings, putGuardSettings, resetBreaker, rotateToken } from '../api/endpoints'
import type { GuardSettings, GuardSettingsBody, RotatedToken } from '../api/types'
import { usePolling } from '../state/live'
import { Freshness } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { errMessage } from '../ui/util'

const DEFAULT_GUARD: GuardSettingsBody = { l1WindowSeconds: 60, l1MaxPerTx: 10, whitelistDefaultDeny: false }

/** 取快照里可编辑的三字段(缺失时用服务端默认值,与 console.go handleSettings 的 default 分支一致)。 */
function editableGuard(g: Partial<GuardSettings> | undefined): GuardSettingsBody {
  return {
    l1WindowSeconds: typeof g?.l1WindowSeconds === 'number' ? g.l1WindowSeconds : DEFAULT_GUARD.l1WindowSeconds,
    l1MaxPerTx: typeof g?.l1MaxPerTx === 'number' ? g.l1MaxPerTx : DEFAULT_GUARD.l1MaxPerTx,
    whitelistDefaultDeny: typeof g?.whitelistDefaultDeny === 'boolean' ? g.whitelistDefaultDeny : DEFAULT_GUARD.whitelistDefaultDeny,
  }
}

function isGuardBody(v: unknown): v is GuardSettingsBody {
  if (!v || typeof v !== 'object' || Array.isArray(v)) return false
  const o = v as Record<string, unknown>
  return (
    Object.keys(o).length === 3 &&
    typeof o.l1WindowSeconds === 'number' &&
    typeof o.l1MaxPerTx === 'number' &&
    typeof o.whitelistDefaultDeny === 'boolean'
  )
}

export default function Settings() {
  const toast = useToast()
  const st = usePolling(getSettings, 30000)
  const tokens = usePolling(getTokens, 30000)
  const [busy, setBusy] = useState(false)
  const [guardText, setGuardText] = useState<string | null>(null)
  const [rotated, setRotated] = useState<RotatedToken | null>(null)

  const guardSource = st.data?.guard as Partial<GuardSettings> | undefined
  const guardDraft = guardText ?? JSON.stringify(editableGuard(guardSource), null, 2)

  const saveGuard = async () => {
    let parsed: unknown
    try {
      parsed = JSON.parse(guardDraft)
    } catch {
      toast.say('guard 配置不是合法 JSON', 'fault')
      return
    }
    if (!isGuardBody(parsed)) {
      toast.say('guard 配置须恰为 {l1WindowSeconds, l1MaxPerTx, whitelistDefaultDeny} 三个字段(服务端拒未知字段)', 'fault')
      return
    }
    setBusy(true)
    try {
      await putGuardSettings(parsed)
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
      await Promise.all([st.refresh(), tokens.refresh()])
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
        <span className="page-sub">全部操作入审计</span>
        <span className="spacer" />
        <Freshness lastAt={st.lastAt} onRefresh={st.refresh} />
      </div>

      <div className="panel">
        <div className="panel-title">guard 限流策略(配对面/配对码)</div>
        <textarea rows={8} value={guardDraft} onChange={(e) => setGuardText(e.target.value)} className="mono" spellCheck={false} />
        <div className="field-hint" style={{ marginTop: 6 }}>
          只接受 l1WindowSeconds(1..3600)、l1MaxPerTx(1..1000)、whitelistDefaultDeny 三个字段;
          来源({guardSource?.source ?? 'default'})与配置状态由服务端维护,不要写进来。
          <button className="btn btn-sm btn-ghost" style={{ marginLeft: 8 }} onClick={() => setGuardText(null)}>还原为当前值</button>
        </div>
        <div style={{ marginTop: 10 }}>
          <button className="btn btn-primary" disabled={busy || !st.data} onClick={saveGuard}>保存 guard</button>
        </div>
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">熔断器</div>
        <pre className="codeblock">{JSON.stringify(st.data?.breaker ?? { note: '快照无熔断节(可能未接线)' }, null, 2)}</pre>
        <button className="btn" disabled={busy} onClick={() => act(resetBreaker, '熔断已人工复位', '人工复位熔断器?此动作入审计。')}>人工复位</button>
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">通讯加密(FR-43)</div>
        <pre className="codeblock">{JSON.stringify(st.data?.encryption ?? {}, null, 2)}</pre>
        <div style={{ display: 'flex', gap: 8 }}>
          <button className="btn" disabled={busy} onClick={() => act(() => putEncryptionSettings({ enabled: true }), '已请求开启加密')}>开启</button>
          <button className="btn" disabled={busy} onClick={() => act(() => putEncryptionSettings({ enabled: false }), '已请求关闭加密', '关闭会话加密?设备需重新协商。')}>关闭</button>
        </div>
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">API 令牌(只读投影:仅 hash 前 8 位)</div>
        <pre className="codeblock" style={{ maxHeight: 260, overflowY: 'auto' }}>{JSON.stringify(tokens.data?.tokens ?? {}, null, 2)}</pre>
        <p className="field-hint">
          轮换:填某枚令牌的 hash 前 8 位(或更长的小写 hex 前缀)后点击。只轮换 robot 兼容面令牌;
          管理令牌与审批令牌不得经此轮换(分持纪律)。旧令牌即刻失效,新令牌只显示一次。
        </p>
        <PrefixRotate
          disabled={busy}
          onRotate={async (p) => {
            setBusy(true)
            try {
              const r = await rotateToken(p)
              setRotated(r)
              toast.say(`已轮换 ${p}:新令牌见下方(仅此一次显示)`)
              await tokens.refresh()
            } catch (e) {
              toast.say(errMessage(e), 'fault')
            } finally {
              setBusy(false)
            }
          }}
        />
        {rotated && (
          <div className="notice is-warn" role="status" style={{ marginTop: 12 }}>
            <div>
              新令牌(机器人 <b className="mono">{rotated.robotId}</b> · 作用域 <b className="mono">{rotated.scope}</b> · 前身{' '}
              <b className="mono">{rotated.rotatedFrom}</b>):<b>只显示这一次</b>,旧令牌已失效,请立即保存到密钥管理。
            </div>
            <pre className="codeblock" data-testid="rotated-token" style={{ marginTop: 8 }}>{rotated.token}</pre>
            <button className="btn btn-sm btn-ghost" onClick={() => setRotated(null)}>我已保存,收起</button>
          </div>
        )}
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">设置快照(全量)</div>
        <pre className="codeblock">{JSON.stringify(st.data ?? {}, null, 2)}</pre>
      </div>
    </div>
  )
}

const PREFIX_PATTERN = /^[0-9a-f]{8,64}$/

function PrefixRotate({ disabled, onRotate }: { disabled: boolean; onRotate: (prefix: string) => Promise<void> }) {
  const [p, setP] = useState('')
  const ok = PREFIX_PATTERN.test(p.trim())
  return (
    <div style={{ display: 'flex', gap: 8, marginTop: 4, alignItems: 'center' }}>
      <input value={p} onChange={(e) => setP(e.target.value)} placeholder="hash 前 8 位(小写 hex)" className="mono fb-input" style={{ width: 'auto', flex: 1 }} />
      <button className="btn btn-danger" disabled={disabled || !ok} title={ok ? undefined : '前缀须为 8..64 位小写 hex'} onClick={() => onRotate(p.trim())}>
        轮换
      </button>
    </div>
  )
}
