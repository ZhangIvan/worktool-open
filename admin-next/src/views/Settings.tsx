// 设置:guard 限流 / 熔断(含参数调参+复位) / 通讯加密 / 事件回调开关 / L1 接收人白名单 /
// 查询留存策略 / 配置三态收敛 / SR-11 外链资源域名白名单 / 令牌(只读+轮换)。
// 治理面动作少而重:每个动作都入审计。
// 2026-11-27 契约对齐:PUT /settings/guard 只收 {l1WindowSeconds, l1MaxPerTx, whitelistDefaultDeny}
// (此前把快照整对象连同 source/configState 回传 → 拒未知字段 400);令牌轮换前缀须为 8..64 位
// 小写 hex,新令牌原文仅响应这一次返回(此前被丢弃 → 轮换成功却拿不到新令牌)。
// 2026-11-29 R15-FILE-DOMAIN:外链域名白名单此前没有任何管理面(生产上带 fileUrl 的指令全拒且无法放行),
// 本页加「外链资源域名白名单」块:逐行输入 → 保存 = PUT /settings/file-domains 整体替换(幂等)。
// 2026-12-03 设置面契约缺口落地:补齐 L1 接收人白名单、事件回调开关(与三态收敛同页共享 GET /settings)、
// 熔断器参数表单、D2 查询留存策略(含乐观锁版本冲突提示)与配置三态本地域收敛。
import { useMemo, useState } from 'react'
import { ApiError } from '../api/client'
import {
  getDevices,
  getFileDomains,
  getQueryRetentionSettings,
  getSettings,
  getTokens,
  getWhitelist,
  putBreakerSettings,
  putEncryptionSettings,
  putEventCallbackSettings,
  putFileDomains,
  putGuardSettings,
  putQueryRetentionSettings,
  reconcileConfigDomain,
  resetBreaker,
  rotateToken,
  whitelistOp,
} from '../api/endpoints'
import type { LocalConfigDomain } from '../api/endpoints'
import type { FileDomainRow, GuardSettings, GuardSettingsBody, RotatedToken } from '../api/types'
import { usePolling } from '../state/live'
import { DataTable, Freshness, Glyph } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { ago, errMessage, fmtMs, stateGlyph } from '../ui/util'
import { MAX_FILE_DOMAINS, describeDomainErrors, domainLines, parseDomainLines } from './fileDomains'

const DEFAULT_GUARD: GuardSettingsBody = { l1WindowSeconds: 60, l1MaxPerTx: 10, whitelistDefaultDeny: false }

interface BreakerFormValues {
  windowSeconds: number
  minSamples: number
  threshold: number
  cooldownSeconds: number
  closeSamples: number
}

interface BreakerDraft {
  windowSeconds: string
  minSamples: string
  threshold: string
  cooldownSeconds: string
  closeSamples: string
}

const DEFAULT_BREAKER: BreakerFormValues = {
  windowSeconds: 60,
  minSamples: 10,
  threshold: 0.5,
  cooldownSeconds: 30,
  closeSamples: 3,
}

interface ConfigStateView {
  versions?: { desired?: number; persisted?: number; runtime?: number }
  runtimeStatus?: string
  state?: string
  restartRestored?: boolean
  lastAppliedMs?: number
  note?: string
}

interface ReconcileOutcome {
  status: 'applied' | 'failed'
  replay?: boolean
  detail: string
}

const LOCAL_CONFIG_DOMAINS: ReadonlyArray<{ domain: LocalConfigDomain; label: string }> = [
  { domain: 'guard', label: 'guard 限流策略' },
  { domain: 'encryption', label: '通讯加密' },
  { domain: 'event_callbacks', label: '事件回调开关' },
]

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

function breakerDraftFromSnapshot(b: Record<string, unknown> | undefined): BreakerDraft {
  const num = (k: keyof BreakerFormValues) =>
    typeof b?.[k] === 'number' && Number.isFinite(b[k] as number) ? String(b[k]) : String(DEFAULT_BREAKER[k])
  return {
    windowSeconds: num('windowSeconds'),
    minSamples: num('minSamples'),
    threshold: num('threshold'),
    cooldownSeconds: num('cooldownSeconds'),
    closeSamples: num('closeSamples'),
  }
}

/** 与 console.go handleBreakerSettings 同尺校验。 */
function validateBreakerDraft(d: BreakerDraft): { values: BreakerFormValues | null; errors: string[] } {
  const errors: string[] = []
  const parseIntField = (raw: string, label: string, min: number, max: number): number => {
    const t = raw.trim()
    if (!t || !/^-?\d+$/.test(t)) {
      errors.push(`${label}须为整数(${min}~${max})`)
      return NaN
    }
    const n = Number(t)
    if (!Number.isInteger(n) || n < min || n > max) {
      errors.push(`${label}须在 ${min}~${max} 之间`)
      return NaN
    }
    return n
  }
  const windowSeconds = parseIntField(d.windowSeconds, '统计窗口 windowSeconds', 10, 3600)
  const minSamples = parseIntField(d.minSamples, '最少样本 minSamples', 1, 1000)
  const tRaw = d.threshold.trim()
  const threshold = tRaw === '' ? NaN : Number(tRaw)
  if (!Number.isFinite(threshold) || threshold <= 0 || threshold > 1) {
    errors.push('失败率阈值 threshold 须在 (0, 1] 之间')
  }
  const cooldownSeconds = parseIntField(d.cooldownSeconds, '冷却时长 cooldownSeconds', 5, 3600)
  const closeSamples = parseIntField(d.closeSamples, '闭合样本 closeSamples', 1, 100)
  if (errors.length > 0) return { values: null, errors }
  return {
    values: { windowSeconds, minSamples, threshold, cooldownSeconds, closeSamples },
    errors: [],
  }
}

function extractConfigState(v: unknown): ConfigStateView | undefined {
  if (!v || typeof v !== 'object' || Array.isArray(v)) return undefined
  return v as ConfigStateView
}

export default function Settings() {
  const toast = useToast()
  const st = usePolling(getSettings, 30000)
  const tokens = usePolling(getTokens, 30000)
  const devs = usePolling(getDevices, 30000)
  const qr = usePolling(getQueryRetentionSettings, 30000)
  const [busy, setBusy] = useState(false)
  const [guardText, setGuardText] = useState<string | null>(null)
  const [rotated, setRotated] = useState<RotatedToken | null>(null)

  // 熔断器参数表单草稿:null = 跟随服务端快照(轮询不覆盖正在编辑的表单)。
  const [breakerDraftState, setBreakerDraftState] = useState<BreakerDraft | null>(null)
  const [breakerServerError, setBreakerServerError] = useState<string | null>(null)
  const breakerSnap = st.data?.breaker
  const breakerDraft = breakerDraftState ?? breakerDraftFromSnapshot(breakerSnap)
  const breakerValidation = validateBreakerDraft(breakerDraft)

  // 事件回调开关(T3.5)
  const [evError, setEvError] = useState<string | null>(null)
  const evSnap = st.data?.eventCallbacks
  const pushEventCallback = typeof evSnap?.pushEventCallback === 'boolean' ? evSnap.pushEventCallback : true
  const pushImage = typeof evSnap?.pushImage === 'boolean' ? evSnap.pushImage : false
  const evSource = typeof evSnap?.source === 'string' ? evSnap.source : 'default'

  // L1 接收人白名单(FR-53):按设备 target 查询与增删。
  const devices = devs.data?.devices ?? []
  const [wlSelectedTarget, setWlSelectedTarget] = useState('')
  const effectiveTarget =
    wlSelectedTarget && devices.some((d) => d.deviceId === wlSelectedTarget)
      ? wlSelectedTarget
      : (devices[0]?.deviceId ?? '')
  const wl = usePolling(
    () => (effectiveTarget ? getWhitelist(effectiveTarget) : Promise.resolve({ target: '', recipients: [], count: 0 })),
    30000,
    [effectiveTarget],
  )
  const [wlInput, setWlInput] = useState('')
  const [wlActionError, setWlActionError] = useState<string | null>(null)
  // 审计 M3:只采用与当前选中设备匹配的响应,切换设备期间不展示上一设备的接收人(避免误删)
  const wlRecipients = effectiveTarget && wl.data?.target === effectiveTarget ? (wl.data.recipients ?? []) : []
  const wlRows = useMemo(() => wlRecipients.map((recipient) => ({ recipient })), [wlRecipients])

  // 查询留存策略(D2):乐观锁 expectedVersion,409 冲突提示刷新而不静默覆盖。
  const qrDisabled =
    qr.error instanceof ApiError && (qr.error.status === 503 || qr.error.code === 'QUERY_RETENTION_DISABLED')
  const [qrModeDraft, setQrModeDraft] = useState<'A' | 'B' | null>(null)
  // 审计 L3:乐观锁基线 = 用户选择模式时的版本快照,不随后续 30s 轮询漂移(否则会带新版本静默覆盖他人修改)
  const [qrBaseVersion, setQrBaseVersion] = useState<number | null>(null)
  const [qrConflict, setQrConflict] = useState<string | null>(null)
  const [qrServerError, setQrServerError] = useState<string | null>(null)
  const qrMode: 'A' | 'B' = qrModeDraft ?? (qr.data?.mode === 'B' ? 'B' : 'A')

  // 配置三态收敛(T3.10):本地域 guard / encryption / event_callbacks。
  const [reconcileOutcomes, setReconcileOutcomes] = useState<Partial<Record<LocalConfigDomain, ReconcileOutcome>>>({})
  const [reconcilingDomain, setReconcilingDomain] = useState<LocalConfigDomain | null>(null)

  // SR-11 外链域名白名单:fd 为服务端列表(30s 轮询);fdText 非空 = 用户正在编辑(轮询不覆盖草稿)。
  const fd = usePolling(getFileDomains, 30000)
  const [fdText, setFdText] = useState<string | null>(null)
  const [fdServerError, setFdServerError] = useState<string | null>(null)
  const fdRows = fd.data?.domains ?? null
  const fdCurrent = domainLines(fdRows ?? [])
  const fdDraft = fdText ?? fdCurrent
  const fdParsed = parseDomainLines(fdDraft)
  const fdDirty = canon(fdParsed.domains) !== canon(fdCurrent.split('\n').filter(Boolean))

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

  const updateBreakerField = (field: keyof BreakerDraft, value: string) => {
    setBreakerDraftState((prev) => ({ ...(prev ?? breakerDraftFromSnapshot(breakerSnap)), [field]: value }))
    setBreakerServerError(null)
  }

  const saveBreaker = async () => {
    setBreakerServerError(null)
    if (!breakerValidation.values) {
      toast.say('熔断参数有误,未保存', 'fault')
      return
    }
    setBusy(true)
    try {
      await putBreakerSettings(breakerValidation.values as unknown as Record<string, unknown>)
      toast.say('熔断参数已更新')
      setBreakerDraftState(null)
      await st.refresh()
    } catch (e) {
      const msg = errMessage(e)
      setBreakerServerError(msg)
      toast.say(msg, 'fault')
    } finally {
      setBusy(false)
    }
  }

  const toggleEventCallbacks = async (nextEvent: boolean, nextImage: boolean, label: string) => {
    setEvError(null)
    setBusy(true)
    try {
      await putEventCallbackSettings({ pushEventCallback: nextEvent, pushImage: nextImage })
      toast.say(`${label}已更新`)
      await Promise.all([st.refresh(), qr.data ? qr.refresh() : Promise.resolve()])
    } catch (e) {
      const msg = errMessage(e)
      setEvError(msg)
      toast.say(msg, 'fault')
    } finally {
      setBusy(false)
    }
  }

  const addWhitelistRecipient = async () => {
    setWlActionError(null)
    const recipient = wlInput.trim()
    if (!effectiveTarget) {
      toast.say('请先选择目标设备', 'fault')
      return
    }
    if (!recipient || recipient.length > 128) {
      toast.say('接收人必填且不超过 128 字符', 'fault')
      return
    }
    setBusy(true)
    try {
      await whitelistOp('POST', { target: effectiveTarget, recipient })
      setWlInput('')
      toast.say(`已加入白名单:${recipient}`)
      await Promise.all([wl.refresh(), st.refresh()])
    } catch (e) {
      const msg = errMessage(e)
      setWlActionError(msg)
      toast.say(msg, 'fault')
    } finally {
      setBusy(false)
    }
  }

  const removeWhitelistRecipient = async (recipient: string) => {
    if (!effectiveTarget) return
    if (!confirm(`从设备 ${effectiveTarget} 的 L1 白名单移除「${recipient}」?此操作入审计。`)) return
    setWlActionError(null)
    setBusy(true)
    try {
      await whitelistOp('DELETE', { target: effectiveTarget, recipient })
      toast.say(`已移除白名单接收人:${recipient}`)
      await Promise.all([wl.refresh(), st.refresh()])
    } catch (e) {
      const msg = errMessage(e)
      setWlActionError(msg)
      toast.say(msg, 'fault')
    } finally {
      setBusy(false)
    }
  }

  const saveQueryRetention = async () => {
    if (!qr.data) return
    setQrConflict(null)
    setQrServerError(null)
    setBusy(true)
    try {
      await putQueryRetentionSettings({ mode: qrMode, expectedVersion: qrBaseVersion ?? qr.data.version })
      toast.say(`查询留存模式已更新为 ${qrMode}`)
      setQrModeDraft(null)
      setQrBaseVersion(null)
      await qr.refresh()
    } catch (e) {
      if (e instanceof ApiError && (e.status === 409 || e.code === 'CONFIG_CHANGED' || e.code === 'CONFIG_NOT_APPLIED')) {
        const msg = '配置已被他人修改，请刷新'
        setQrConflict(msg)
        toast.say(msg, 'fault')
      } else {
        const msg = errMessage(e)
        setQrServerError(msg)
        toast.say(msg, 'fault')
      }
    } finally {
      setBusy(false)
    }
  }

  const refreshQueryRetention = async () => {
    setQrConflict(null)
    setQrServerError(null)
    setQrModeDraft(null)
    setQrBaseVersion(null)
    await qr.refresh()
  }

  const runReconcile = async (domain: LocalConfigDomain) => {
    setReconcilingDomain(domain)
    setBusy(true)
    try {
      const res = await reconcileConfigDomain(domain)
      const status: 'applied' | 'failed' = res.reconciled === false ? 'failed' : 'applied'
      const v = res.versions
      const verText = v ? `desired=${v.desired ?? 0} / persisted=${v.persisted ?? 0} / runtime=${v.runtime ?? 0}` : ''
      const detail = res.replay ? `幂等重放(${verText})` : `已应用(${verText})`
      setReconcileOutcomes((prev) => ({
        ...prev,
        [domain]: { status, replay: res.replay, detail },
      }))
      toast.say(
        status === 'applied'
          ? `${domain} 收敛已应用${res.replay ? '(幂等重放)' : ''}`
          : `${domain} 收敛未应用`,
        status === 'applied' ? 'ok' : 'fault',
      )
      await st.refresh()
    } catch (e) {
      const msg = errMessage(e)
      setReconcileOutcomes((prev) => ({
        ...prev,
        [domain]: { status: 'failed', detail: msg },
      }))
      toast.say(`${domain} 收敛失败:${msg}`, 'fault')
    } finally {
      setReconcilingDomain(null)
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

  // 保存白名单 = 整体替换:框里缺席的域名会被移除(有移除先确认);界面先拦非法行,服务端仍独立再校验。
  const saveDomains = async () => {
    setFdServerError(null)
    if (fdParsed.errors.length > 0) {
      toast.say(`有 ${fdParsed.errors.length} 行不是合法域名,未保存`, 'fault')
      return
    }
    const removing = fdCurrent.split('\n').filter((d) => d !== '' && !fdParsed.domains.includes(d))
    if (removing.length > 0) {
      const preview = removing.slice(0, 5).join(', ') + (removing.length > 5 ? ' …' : '')
      if (!confirm(`将移除 ${removing.length} 个域名:${preview}。这些域名的 fileUrl 指令会立即被拒收,继续?`)) return
    }
    setBusy(true)
    try {
      const r = await putFileDomains(fdParsed.domains)
      toast.say(r.changed ? `白名单已保存(新增 ${(r.added ?? []).length},移除 ${(r.removed ?? []).length})` : '白名单无变化')
      setFdText(null)
      await fd.refresh()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
      setFdServerError(errMessage(e))
    } finally {
      setBusy(false)
    }
  }

  const wlColumns = useMemo<Column<{ recipient: string }>[]>(
    () => [
      { key: 'recipient', header: '接收人', render: (r) => <span className="mono">{r.recipient}</span> },
      {
        key: 'ops',
        header: '操作',
        width: '100px',
        render: (r) => (
          <button
            className="btn btn-sm btn-danger"
            disabled={busy}
            data-testid="whitelist-remove"
            data-recipient={r.recipient}
            onClick={() => void removeWhitelistRecipient(r.recipient)}
          >
            移除
          </button>
        ),
      },
    ],
    [busy, effectiveTarget],
  )

  const configStateFor = (domain: LocalConfigDomain): ConfigStateView | undefined => {
    if (domain === 'guard') return extractConfigState(st.data?.guard?.configState)
    if (domain === 'encryption') return extractConfigState(st.data?.encryption?.configState)
    return extractConfigState(st.data?.eventCallbacks?.configState)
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
      <div className="panel" data-testid="breaker-panel">
        <div className="panel-title">熔断器</div>
        <pre className="codeblock">{JSON.stringify(st.data?.breaker ?? { note: '快照无熔断节(可能未接线)' }, null, 2)}</pre>
        <div style={{ marginTop: 12 }} data-testid="breaker-form">
          <div className="field-row">
            <div className="field">
              <label htmlFor="breaker-window">统计窗口 windowSeconds(10~3600)</label>
              <input
                id="breaker-window"
                type="number"
                min={10}
                max={3600}
                step={1}
                className="mono"
                value={breakerDraft.windowSeconds}
                onChange={(e) => updateBreakerField('windowSeconds', e.target.value)}
                data-testid="breaker-windowSeconds"
              />
            </div>
            <div className="field">
              <label htmlFor="breaker-min-samples">最少样本 minSamples(1~1000)</label>
              <input
                id="breaker-min-samples"
                type="number"
                min={1}
                max={1000}
                step={1}
                className="mono"
                value={breakerDraft.minSamples}
                onChange={(e) => updateBreakerField('minSamples', e.target.value)}
                data-testid="breaker-minSamples"
              />
            </div>
          </div>
          <div className="field-row">
            <div className="field">
              <label htmlFor="breaker-threshold">失败率阈值 threshold((0, 1])</label>
              <input
                id="breaker-threshold"
                type="number"
                min={0.01}
                max={1}
                step={0.05}
                className="mono"
                value={breakerDraft.threshold}
                onChange={(e) => updateBreakerField('threshold', e.target.value)}
                data-testid="breaker-threshold"
              />
            </div>
            <div className="field">
              <label htmlFor="breaker-cooldown">冷却时长 cooldownSeconds(5~3600)</label>
              <input
                id="breaker-cooldown"
                type="number"
                min={5}
                max={3600}
                step={1}
                className="mono"
                value={breakerDraft.cooldownSeconds}
                onChange={(e) => updateBreakerField('cooldownSeconds', e.target.value)}
                data-testid="breaker-cooldownSeconds"
              />
            </div>
          </div>
          <div className="field-row">
            <div className="field">
              <label htmlFor="breaker-close-samples">闭合样本 closeSamples(1~100)</label>
              <input
                id="breaker-close-samples"
                type="number"
                min={1}
                max={100}
                step={1}
                className="mono"
                value={breakerDraft.closeSamples}
                onChange={(e) => updateBreakerField('closeSamples', e.target.value)}
                data-testid="breaker-closeSamples"
              />
            </div>
          </div>
          {breakerValidation.errors.length > 0 && (
            <div className="notice is-fault" role="alert" data-testid="breaker-errors">
              {breakerValidation.errors.join('；')}
            </div>
          )}
          {breakerServerError && (
            <div className="notice is-fault" role="alert" data-testid="breaker-server-error">
              保存熔断参数失败:{breakerServerError}
            </div>
          )}
        </div>
        <div style={{ display: 'flex', gap: 8, marginTop: 6, flexWrap: 'wrap' }}>
          <button
            className="btn btn-primary"
            disabled={busy || !st.data || breakerValidation.errors.length > 0}
            onClick={saveBreaker}
            data-testid="breaker-save"
          >
            保存熔断参数
          </button>
          <button
            className="btn btn-ghost"
            disabled={busy}
            onClick={() => {
              setBreakerDraftState(null)
              setBreakerServerError(null)
            }}
            data-testid="breaker-reset-draft"
          >
            还原为当前值
          </button>
          <button className="btn" disabled={busy} onClick={() => act(resetBreaker, '熔断已人工复位', '人工复位熔断器?此动作入审计。')}>
            人工复位
          </button>
        </div>
      </div>

      <div className="section-gap" />
      <div className="panel">
        <div className="panel-title">通讯加密(FR-43)</div>
        <pre className="codeblock">{JSON.stringify(st.data?.encryption ?? {}, null, 2)}</pre>
        <div style={{ display: 'flex', gap: 8, marginTop: 10 }}>
          <button className="btn" disabled={busy} onClick={() => act(() => putEncryptionSettings({ enabled: true }), '已请求开启加密')}>开启</button>
          <button className="btn" disabled={busy} onClick={() => act(() => putEncryptionSettings({ enabled: false }), '已请求关闭加密', '关闭会话加密?设备需重新协商。')}>关闭</button>
        </div>
      </div>

      <div className="section-gap" />
      <div className="panel" data-testid="event-callbacks-panel">
        <div className="panel-title">
          事件回调开关(T3.5) <span className="cnt" data-testid="event-cb-source">来源:{evSource}</span>
        </div>
        <p className="field-hint">
          控制事件分发内核的两个实时总门(改即生效,与配置三态同页维护):pushEventCallback 覆盖被动事件 101~105 与查询推送 511~515(默认开);
          pushImage 为图片 fileBase64 回调独立门(默认关)。
        </p>
        {evSource === 'unavailable' && (
          <div className="notice is-warn" role="alert" style={{ marginTop: 8 }}>
            当前事件回调持久化设置不可读;切换任一开关会同时提交两个字段以覆盖修复。
          </div>
        )}
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10, marginTop: 10 }}>
          <label className="check">
            <input
              type="checkbox"
              role="switch"
              checked={pushEventCallback}
              disabled={busy || !st.data}
              onChange={() => void toggleEventCallbacks(!pushEventCallback, pushImage, '事件回调总门')}
              data-testid="event-cb-push-event"
            />
            <span>
              启用被动事件与查询推送回调(<span className="mono">pushEventCallback</span>)
            </span>
            <span className="tag" data-testid="event-cb-push-event-state">{pushEventCallback ? '开' : '关'}</span>
          </label>
          <label className="check">
            <input
              type="checkbox"
              role="switch"
              checked={pushImage}
              disabled={busy || !st.data}
              onChange={() => void toggleEventCallbacks(pushEventCallback, !pushImage, '图片回调独立门')}
              data-testid="event-cb-push-image"
            />
            <span>
              启用图片 base64 回调(<span className="mono">pushImage</span>)
            </span>
            <span className="tag" data-testid="event-cb-push-image-state">{pushImage ? '开' : '关'}</span>
          </label>
        </div>
        {evError && (
          <div className="notice is-fault" role="alert" data-testid="event-cb-error" style={{ marginTop: 10 }}>
            更新事件回调开关失败:{evError}
          </div>
        )}
      </div>

      <div className="section-gap" />
      <div className="panel" data-testid="whitelist-panel">
        <div className="panel-title">
          L1 接收人白名单(FR-53){' '}
          <span className="cnt" data-testid="whitelist-count">
            {effectiveTarget ? `${wlRecipients.length} 条` : '无设备'}
          </span>
        </div>
        <p className="field-hint">
          按设备(target)维护 L1 风险等级指令允许发送的接收人白名单(新增/移除均入审计)。
        </p>
        <div className="field-row" style={{ marginTop: 10 }}>
          <div className="field">
            <label htmlFor="whitelist-target">目标设备(target)</label>
            <select
              id="whitelist-target"
              value={effectiveTarget}
              disabled={devices.length === 0}
              onChange={(e) => {
                setWlSelectedTarget(e.target.value)
                setWlActionError(null)
              }}
              className="mono"
              data-testid="whitelist-target"
            >
              {devices.length === 0 ? (
                <option value="">暂无已配对设备</option>
              ) : (
                devices.map((d) => (
                  <option key={d.deviceId} value={d.deviceId}>
                    {d.deviceName ? `${d.deviceName} (${d.deviceId})` : d.deviceId}
                  </option>
                ))
              )}
            </select>
          </div>
          <div className="field">
            <label htmlFor="whitelist-recipient">新增接收人(≤128 字符)</label>
            <div style={{ display: 'flex', gap: 8 }}>
              <input
                id="whitelist-recipient"
                value={wlInput}
                maxLength={128}
                placeholder="群名或联系人名称"
                onChange={(e) => {
                  setWlInput(e.target.value)
                  setWlActionError(null)
                }}
                data-testid="whitelist-recipient-input"
              />
              <button
                className="btn btn-primary"
                style={{ flex: 'none' }}
                disabled={busy || !effectiveTarget || wlInput.trim() === '' || wlInput.trim().length > 128}
                onClick={addWhitelistRecipient}
                data-testid="whitelist-add"
              >
                新增
              </button>
            </div>
          </div>
        </div>
        {devs.error && (
          <div className="notice is-fault" role="alert" data-testid="whitelist-devices-error">
            读取设备列表失败:{errMessage(devs.error)}
          </div>
        )}
        {wl.error && (
          <div className="notice is-fault" role="alert" data-testid="whitelist-error">
            读取白名单失败:{errMessage(wl.error)}
          </div>
        )}
        {wlActionError && (
          <div className="notice is-fault" role="alert" data-testid="whitelist-action-error">
            白名单操作失败:{wlActionError}
          </div>
        )}
        <div data-testid="whitelist-table">
          <DataTable
            columns={wlColumns}
            rows={effectiveTarget ? wlRows : []}
            loading={Boolean(effectiveTarget) && wl.loading}
            rowKey={(r) => r.recipient}
            emptyTitle={effectiveTarget ? '当前设备暂无白名单接收人' : '尚未配对设备'}
            emptyHint={effectiveTarget ? '在上方输入接收人名称并点击「新增」' : '完成设备配对后可在此维护白名单'}
          />
        </div>
      </div>

      <div className="section-gap" />
      <div className="panel" data-testid="query-retention-panel">
        <div className="panel-title">查询留存策略(D2)</div>
        {qrDisabled ? (
          <div className="notice" role="status" data-testid="query-retention-disabled">
            服务端未启用查询留存(未开启 <span className="mono">-enable-query-retention</span>),当前为只读不可修改态。
          </div>
        ) : qr.error ? (
          <div className="notice is-fault" role="alert" data-testid="query-retention-error">
            读取查询留存配置失败:{errMessage(qr.error)}
          </div>
        ) : !qr.data ? (
          <div className="soft" style={{ fontSize: 12 }}>读取查询留存配置中…</div>
        ) : (
          <>
            <div style={{ display: 'flex', gap: 10, alignItems: 'center', flexWrap: 'wrap', marginBottom: 12 }}>
              <span className="tag tag-acc" data-testid="query-retention-mode-badge">模式 {qr.data.mode}</span>
              <span className="tag num" data-testid="query-retention-version">v{qr.data.version}</span>
              <span data-testid="query-retention-enabled">
                <Glyph
                  cls={qr.data.enabled ? 'is-ok t-ok' : 'is-idle t-idle'}
                  label={qr.data.enabled ? '留存投递已启用' : '留存投递已停用'}
                />
              </span>
              {typeof qr.data.query514Enabled === 'boolean' && (
                <span className="tag">514:{qr.data.query514Enabled ? '开' : '关'}</span>
              )}
              {typeof qr.data.query508Enabled === 'boolean' && (
                <span className="tag">508:{qr.data.query508Enabled ? '开' : '关'}</span>
              )}
              {typeof qr.data.query239Enabled === 'boolean' && (
                <span className="tag">239:{qr.data.query239Enabled ? '开' : '关'}</span>
              )}
            </div>
            <div className="field-row">
              <div className="field">
                <label htmlFor="query-retention-mode">留存模式(mode)</label>
                <select
                  id="query-retention-mode"
                  value={qrMode}
                  disabled={busy}
                  onChange={(e) => {
                    setQrModeDraft(e.target.value === 'B' ? 'B' : 'A')
                    setQrBaseVersion(qr.data?.version ?? null)
                    setQrServerError(null)
                  }}
                  data-testid="query-retention-mode"
                >
                  <option value="A">模式 A</option>
                  <option value="B">模式 B</option>
                </select>
                <div className="field-hint">保存时携带乐观锁 expectedVersion={qr.data.version};并发修改不会静默覆盖。</div>
              </div>
            </div>
            {qrConflict && (
              <div className="notice is-fault" role="alert" data-testid="query-retention-conflict">
                <span>{qrConflict}</span>
                <button
                  className="btn btn-sm"
                  style={{ marginLeft: 10 }}
                  disabled={busy}
                  onClick={() => void refreshQueryRetention()}
                  data-testid="query-retention-conflict-refresh"
                >
                  立即刷新
                </button>
              </div>
            )}
            {qrServerError && (
              <div className="notice is-fault" role="alert" data-testid="query-retention-server-error">
                保存查询留存配置失败:{qrServerError}
              </div>
            )}
            <div style={{ display: 'flex', gap: 8 }}>
              <button
                className="btn btn-primary"
                disabled={busy}
                onClick={saveQueryRetention}
                data-testid="query-retention-save"
              >
                保存留存模式
              </button>
              <button
                className="btn btn-ghost"
                disabled={busy}
                onClick={() => void refreshQueryRetention()}
                data-testid="query-retention-refresh"
              >
                刷新配置
              </button>
            </div>
          </>
        )}
      </div>

      <div className="section-gap" />
      <div className="panel" data-testid="config-reconcile-panel">
        <div className="panel-title">配置三态与收敛(T3.10)</div>
        <p className="field-hint" style={{ marginBottom: 12 }}>
          按当前 desired 版本对本地域重放持久化配置并推进三态版本(desired / persisted / runtime);
          同版本重复触发返回幂等重放,失败保持 pending 由人工再次触发。
        </p>
        <div style={{ overflowX: 'auto' }}>
          <table className="ledger">
            <thead>
              <tr>
                <th>配置域</th>
                <th>三态版本(desired / persisted / runtime)</th>
                <th>当前状态</th>
                <th>最近收敛结果</th>
                <th style={{ width: 110 }}>操作</th>
              </tr>
            </thead>
            <tbody>
              {LOCAL_CONFIG_DOMAINS.map(({ domain, label }) => {
                const cs = configStateFor(domain)
                const v = cs?.versions
                const stateLabel = cs?.state ?? cs?.runtimeStatus ?? 'unreportable'
                const outcome = reconcileOutcomes[domain]
                return (
                  <tr key={domain} data-testid={`reconcile-row-${domain}`}>
                    <td>
                      <div>{label}</div>
                      <div className="cell-sub mono">{domain}</div>
                    </td>
                    <td className="num ta-l">
                      {v ? `${v.desired ?? 0} / ${v.persisted ?? 0} / ${v.runtime ?? 0}` : '—'}
                      {cs?.lastAppliedMs ? (
                        <div className="cell-sub">最近应用:{fmtMs(cs.lastAppliedMs)}</div>
                      ) : null}
                    </td>
                    <td>
                      <Glyph {...stateGlyph(stateLabel === 'applied' ? 'ok' : stateLabel)} />
                      {stateLabel === 'applied' ? (
                        <span className="soft mono" style={{ marginLeft: 6, fontSize: 11 }}>applied</span>
                      ) : null}
                    </td>
                    <td data-testid={`reconcile-result-${domain}`}>
                      {outcome ? (
                        <div>
                          <span className={`tag ${outcome.status === 'applied' ? 'tag-acc' : 'tag-fault'}`}>
                            {outcome.status}
                          </span>{' '}
                          <span className="muted" style={{ fontSize: 12 }}>{outcome.detail}</span>
                        </div>
                      ) : (
                        <span className="soft">—</span>
                      )}
                    </td>
                    <td>
                      <button
                        className="btn btn-sm"
                        disabled={busy || !st.data}
                        onClick={() => void runReconcile(domain)}
                        data-testid={`reconcile-btn-${domain}`}
                      >
                        {reconcilingDomain === domain ? '收敛中…' : '执行收敛'}
                      </button>
                    </td>
                  </tr>
                )
              })}
            </tbody>
          </table>
        </div>
      </div>

      <div className="section-gap" />
      <div className="panel" data-testid="file-domains-panel">
        <div className="panel-title">
          外链资源域名白名单(SR-11) <span className="cnt" data-testid="file-domains-count">{fdRows ? `${fdRows.length}/${MAX_FILE_DOMAINS}` : '…'}</span>
        </div>
        <p className="field-hint">
          含 fileUrl 的指令(224 推送链接 / 210 小程序 / 211 腾讯文档 / 218 文件 …)提交时校验域名 ∈ 此表,子域自动匹配;
          <b>未登记的域名一律拒收(FILE_DOMAIN_NOT_ALLOWED),空表 = 全部拒收</b>。一行一个域名,小写,不带 https:// 、端口、路径。
          「保存白名单」= 整体替换:框里缺席的域名会被移除(入审计 file_domain_allowlist)。
        </p>
        <div className="field" style={{ marginTop: 8 }}>
          <label>域名(一行一个;保存 = 整体替换)</label>
          <textarea
            rows={6}
            value={fdDraft}
            onChange={(e) => {
              setFdText(e.target.value)
              setFdServerError(null)
            }}
            className="mono"
            spellCheck={false}
            placeholder={'cdn.example.com\nstatic.example.net'}
            data-testid="file-domains-text"
          />
        </div>
        {fdParsed.errors.length > 0 && (
          <div className="notice is-fault" role="alert" data-testid="file-domains-errors" style={{ marginTop: 8 }}>
            {fdParsed.errors.length} 行不是合法域名,保存前须改正:{describeDomainErrors(fdParsed.errors)}
          </div>
        )}
        {fdServerError && (
          <div className="notice is-fault" role="alert" data-testid="file-domains-server-error" style={{ marginTop: 8 }}>
            服务端拒绝保存:{fdServerError}
          </div>
        )}
        {fd.error && (
          <div className="notice is-fault" role="alert" style={{ marginTop: 8 }}>
            读取白名单失败:{errMessage(fd.error)}
          </div>
        )}
        <div style={{ marginTop: 10, display: 'flex', gap: 8, alignItems: 'center' }}>
          <button
            className="btn btn-primary"
            disabled={busy || !fdRows || fdParsed.errors.length > 0}
            onClick={saveDomains}
            title={fdParsed.errors.length > 0 ? '先改正标红的非法行' : undefined}
            data-testid="file-domains-save"
          >
            保存白名单
          </button>
          <button className="btn btn-ghost" onClick={() => { setFdText(null); setFdServerError(null) }} data-testid="file-domains-reset">
            还原为当前值
          </button>
          <span className="soft" style={{ fontSize: 11.5 }}>{fdDirty ? '有未保存的修改' : '与当前值一致'}</span>
        </div>
        <div style={{ marginTop: 14 }} data-testid="file-domains-table">
          <DataTable<FileDomainRow>
            columns={FD_COLUMNS}
            rows={fdRows}
            loading={fd.loading}
            rowKey={(r) => r.domain}
            emptyTitle="尚未登记任何域名"
            emptyHint="所有带 fileUrl 的指令都会被拒收(FILE_DOMAIN_NOT_ALLOWED);在上方填入域名后保存"
          />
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

/** 集合比较用:排序后拼接(草稿与当前白名单是否一致与行序无关)。 */
function canon(list: readonly string[]): string {
  return [...list].sort().join('\n')
}

const FD_COLUMNS: Column<FileDomainRow>[] = [
  { key: 'domain', header: '域名', render: (r) => <span className="mono">{r.domain}</span> },
  { key: 'addedBy', header: '添加人', render: (r) => r.addedBy || '—' },
  {
    key: 'addedAtMs',
    header: '添加时间',
    render: (r) => (r.addedAtMs ? `${fmtMs(r.addedAtMs)} · ${ago(r.addedAtMs)}` : '—'),
  },
]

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
