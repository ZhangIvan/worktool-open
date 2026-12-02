// 设备台账:列表 + 暂停/恢复/解绑 + 配对码签发 + 详情抽屉(含运行时段与 601 下发) + 机器人注册表与令牌。
// 2026-11-27 契约对齐(admin.go pairingCodeResponse):配对码响应是 {pairingCode, expiresAt, ttlSeconds},
// 没有 expiresInMs(此前有效期后缀永不显示)。
import { useCallback, useEffect, useMemo, useState } from 'react'
import { ApiError } from '../api/client'
import {
  deleteRobotBinding,
  deviceAction,
  getDevices,
  getRobotOpenAPITokens,
  getRobots,
  getSettings,
  issuePairingCode,
  issueRobotOpenAPIToken,
  putDeviceRuntimeWindow,
  putRobotBinding,
  reconcileDeviceRuntimeWindow,
  registerRobot,
  revokeRobotOpenAPITokens,
} from '../api/endpoints'
import type { IssuedRobotOpenAPIToken, RobotOpenAPITokenRow } from '../api/endpoints'
import type { Device, Loose, PairingCodeIssued, SettingsSnapshot } from '../api/types'
import { usePolling } from '../state/live'
import { DataTable, Drawer, Freshness, Glyph, KeyValues } from '../ui/kit'
import type { Column } from '../ui/kit'
import { useToast } from '../ui/Toast'
import { ago, errMessage, fmtMs, shortId, stateGlyph } from '../ui/util'

const ROBOT_ID_RE = /^[A-Za-z0-9_-]{1,128}$/

/** 校验机器人 ID(镜像 sqlite.ValidRegistryID:1..128 位字母/数字/_/-,排除保留名 admin/approver)。 */
export function validateRobotId(raw: string): string | null {
  const id = raw.trim()
  if (!id) return '请输入机器人 ID'
  if (!ROBOT_ID_RE.test(id)) return '须为 1..128 位字母、数字、下划线或连字符([A-Za-z0-9_-])'
  if (id === 'admin' || id === 'approver') return 'admin / approver 为系统保留名,不可登记'
  return null
}

/** 校验设备运行时段起止分钟(0..1439 整数;start>end = 跨零点窗,服务端同口径;start==end 无意义拒绝)。 */
export function validateRuntimeWindow(
  startRaw: string,
  endRaw: string,
): { ok: true; startMinute: number; endMinute: number; crossMidnight: boolean } | { ok: false; error: string } {
  const sTrim = startRaw.trim()
  const eTrim = endRaw.trim()
  if (!/^\d+$/.test(sTrim) || !/^\d+$/.test(eTrim)) {
    return { ok: false, error: '开始/结束分钟须为 0..1439 的整数' }
  }
  const startMinute = Number(sTrim)
  const endMinute = Number(eTrim)
  if (
    !Number.isSafeInteger(startMinute) ||
    !Number.isSafeInteger(endMinute) ||
    startMinute < 0 ||
    startMinute > 1439 ||
    endMinute < 0 ||
    endMinute > 1439
  ) {
    return { ok: false, error: '开始/结束分钟须在 0..1439 范围内' }
  }
  if (startMinute === endMinute) {
    return { ok: false, error: '开始与结束分钟不能相同(跨零点窗以 start>end 表达)' }
  }
  return { ok: true, startMinute, endMinute, crossMidnight: startMinute > endMinute }
}

/** 当日分钟数(0..1439) → HH:MM 展示文本。 */
export function formatMinuteOfDay(m: number): string {
  if (!Number.isInteger(m) || m < 0 || m > 1439) return '—'
  const hh = String(Math.floor(m / 60)).padStart(2, '0')
  const mm = String(m % 60).padStart(2, '0')
  return `${hh}:${mm}`
}

export interface RegisteredRobotRow {
  robotId: string
  deviceId: string
  createdMs: number
}

export interface DeviceRuntimeConfigEntry {
  domain: string
  deviceId: string
  runtimeWindow?: {
    enabled: boolean
    startMinute: number
    endMinute: number
  }
  configState?: {
    versions?: { desired?: number; persisted?: number; runtime?: number }
    runtimeStatus?: string
    state?: string
    restartRestored?: boolean
    lastAppliedMs?: number
    note?: string
  }
}

/** 从 GET /settings 快照的 deviceConfigs 节提取指定设备的 runtime_window 条目。 */
export function extractDeviceRuntimeConfig(
  settings: SettingsSnapshot | null | undefined,
  deviceId: string,
): DeviceRuntimeConfigEntry | null {
  const list = settings?.deviceConfigs
  if (!Array.isArray(list)) return null
  const wantDomain = `device.${deviceId}.runtime_window`
  const hit = list.find((item) => item && typeof item === 'object' && item.domain === wantDomain)
  if (!hit) return null
  const rwRaw = hit.runtimeWindow as Record<string, unknown> | undefined
  const runtimeWindow =
    rwRaw &&
    typeof rwRaw === 'object' &&
    typeof rwRaw.enabled === 'boolean' &&
    typeof rwRaw.startMinute === 'number' &&
    typeof rwRaw.endMinute === 'number'
      ? { enabled: rwRaw.enabled, startMinute: rwRaw.startMinute, endMinute: rwRaw.endMinute }
      : undefined
  const csRaw = hit.configState as DeviceRuntimeConfigEntry['configState'] | undefined
  return {
    domain: String(hit.domain),
    deviceId: typeof hit.deviceId === 'string' ? hit.deviceId : deviceId,
    runtimeWindow,
    configState: csRaw,
  }
}

function formatApiError(e: unknown): { code?: string; message: string } {
  if (e instanceof ApiError) return { code: e.code, message: e.message }
  if (e && typeof e === 'object' && 'code' in e && 'message' in e) {
    return { code: String((e as { code: unknown }).code), message: String((e as { message: unknown }).message) }
  }
  return { message: errMessage(e) }
}

export default function Devices() {
  const toast = useToast()
  const poll = usePolling(getDevices, 10000)
  const [selId, setSelId] = useState<string | null>(null)
  const [pairing, setPairing] = useState<PairingCodeIssued | null>(null)
  const [busy, setBusy] = useState(false)

  const devices = poll.data?.devices ?? []
  const sel = useMemo(() => (selId ? devices.find((d) => d.deviceId === selId) ?? null : null), [devices, selId])

  const act = async (d: Device, action: 'pause' | 'resume' | 'unbind') => {
    if (action === 'unbind' && !confirm(`解绑 ${d.deviceName || d.deviceId}?设备需重新配对入列。`)) return
    setBusy(true)
    try {
      await deviceAction(d.deviceId, action)
      toast.say(`${d.deviceName || shortId(d.deviceId)} ${action === 'pause' ? '已暂停' : action === 'resume' ? '已恢复' : '已解绑'}`)
      await poll.refresh()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const issue = async () => {
    setBusy(true)
    try {
      const r = await issuePairingCode()
      setPairing(r)
      toast.say('配对码已签发(单次有效,TTL 10 分钟)')
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const cols = useMemo<Column<Device>[]>(
    () => [
      {
        key: 'name',
        header: '设备',
        render: (d) => (
          <div>
            <b>{d.deviceName || '(未命名)'}</b>
            <div className="cell-sub mono">{shortId(d.deviceId, 14)}</div>
          </div>
        ),
      },
      {
        key: 'state',
        header: '状态',
        render: (d) => (
          <div style={{ display: 'grid', gap: 3 }}>
            <Glyph {...(d.online ? { cls: 'is-run t-run', label: '会话在线' } : { cls: 'is-idle t-idle', label: '离线' })} />
            <Glyph {...stateGlyph(d.status)} />
          </div>
        ),
      },
      { key: 'robot', header: '绑定机器人', render: (d) => (d.robotId ? <span className="mono">{shortId(d.robotId)}</span> : <span className="soft">未绑定</span>) },
      { key: 'ver', header: '客户端 / 企微', render: (d) => (
        <div className="muted" style={{ fontSize: 12 }}>
          {d.clientVersion || '—'} {d.wecomVersion ? <span className="cell-sub">企微 {d.wecomVersion}</span> : null}
        </div>
      ) },
      { key: 'epoch', header: '纪元', num: true, render: (d) => <span className="num">{d.epoch}</span> },
      { key: 'session', header: '最近会话', render: (d) => ago(d.lastSessionMs) },
      { key: 'paired', header: '配对于', render: (d) => <span className="muted num" style={{ fontSize: 12 }}>{fmtMs(d.pairedAtMs)}</span> },
      {
        key: 'ops',
        header: '操作',
        render: (d) => (
          <span style={{ display: 'inline-flex', gap: 6 }} onClick={(e) => e.stopPropagation()}>
            {d.status === 'paused' ? (
              <button className="btn btn-sm" disabled={busy} onClick={() => act(d, 'resume')}>恢复</button>
            ) : (
              <button className="btn btn-sm" disabled={busy} onClick={() => act(d, 'pause')}>暂停</button>
            )}
            <button className="btn btn-sm btn-danger" disabled={busy} onClick={() => act(d, 'unbind')}>解绑</button>
          </span>
        ),
      },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [busy, devices],
  )

  return (
    <div>
      <div className="page-head">
        <h2>设备台账</h2>
        <span className="page-sub">{devices.length} 台</span>
        <span className="spacer" />
        <Freshness lastAt={poll.lastAt} onRefresh={poll.refresh} />
        <button className="btn btn-primary" disabled={busy} onClick={issue}>
          签发配对码
        </button>
      </div>

      {pairing && (
        <div className="notice">
          新配对码:<b className="paircode">{pairing.pairingCode}</b>
          {pairing.ttlSeconds ? (
            <span className="muted" data-testid="pairing-ttl">
              (有效期 {pairing.ttlSeconds}s{pairing.expiresAt ? `,至 ${fmtMs(pairing.expiresAt)}` : ''})
            </span>
          ) : null}
          <div className="field-hint">App 配对面填:服务器地址 + 此码;单次有效,泄露即作废。</div>
          <button className="btn btn-sm btn-ghost" style={{ marginTop: 6 }} onClick={() => setPairing(null)}>收起</button>
        </div>
      )}

      {poll.error && <div className="notice is-fault">设备面拉取失败:{poll.error.message}</div>}

      <DataTable
        columns={cols}
        rows={devices}
        loading={poll.loading}
        rowKey={(d) => d.deviceId}
        onRowClick={(d) => setSelId(d.deviceId)}
        emptyHint="先签发配对码,再在 App 内完成配对"
        emptyTitle="舰队还没有设备"
      />

      <div className="section-gap" />
      <RobotsSection devices={devices} onBindingChanged={poll.refresh} />

      {sel && (
        <Drawer title={sel.deviceName || shortId(sel.deviceId)} onClose={() => setSelId(null)}>
          <KeyValues
            items={[
              ['设备 ID', sel.deviceId],
              ['机器人', sel.robotId || '未绑定'],
              ['状态', <Glyph key="s" {...stateGlyph(sel.status)} />],
              ['会话', sel.online ? '在线(网关活连接)' : '离线'],
              ['令牌版本', String(sel.tokenVersion)],
              ['纪元', String(sel.epoch)],
              ['配对于', fmtMs(sel.pairedAtMs)],
              ['最近更新', fmtMs(sel.updatedAtMs)],
              ['最近会话', fmtMs(sel.lastSessionMs)],
              ['客户端版本', sel.clientVersion || '—'],
              ['企微版本', sel.wecomVersion || '—'],
            ]}
          />
          <div style={{ marginTop: 18, display: 'flex', gap: 8 }}>
            {sel.status === 'paused' ? (
              <button className="btn btn-primary" disabled={busy} onClick={() => act(sel, 'resume')}>恢复调度</button>
            ) : (
              <button className="btn" disabled={busy} onClick={() => act(sel, 'pause')}>暂停调度</button>
            )}
            <button className="btn btn-danger" disabled={busy} onClick={() => act(sel, 'unbind')}>解绑</button>
          </div>
          <p className="field-hint" style={{ marginTop: 14 }}>
            暂停后的行为:新指令提交返回 409 拒收,v2 网关跳过本轮冲刷;v1 兼容面不检查此状态。
          </p>

          <div className="section-gap" />
          <DeviceRuntimeWindowPanel key={sel.deviceId} device={sel} />
        </Drawer>
      )}
    </div>
  )
}

/** 机器人注册表区:列表 / 登记 / 绑定 / 解绑 / 行内 OpenAPI 令牌。 */
function RobotsSection({ devices, onBindingChanged }: { devices: Device[]; onBindingChanged: () => Promise<void> }) {
  const toast = useToast()
  const [loading, setLoading] = useState(true)
  const [robots, setRobots] = useState<RegisteredRobotRow[]>([])
  const [disabledNotice, setDisabledNotice] = useState<{ code: string; message: string } | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [newRobotId, setNewRobotId] = useState('')
  const [bindDraft, setBindDraft] = useState<Record<string, string>>({})
  const [busy, setBusy] = useState(false)
  const [tokenRobotId, setTokenRobotId] = useState<string | null>(null)

  const loadRobots = useCallback(async () => {
    setLoading(true)
    try {
      const r = await getRobots()
      const raw = Array.isArray(r?.robots) ? r.robots : []
      const parsed: RegisteredRobotRow[] = raw
        .filter((x): x is Record<string, unknown> => Boolean(x && typeof x === 'object'))
        .map((x) => ({
          robotId: String(x.robotId ?? ''),
          deviceId: typeof x.deviceId === 'string' ? x.deviceId : '',
          createdMs: typeof x.createdMs === 'number' ? x.createdMs : 0,
        }))
        .filter((x) => x.robotId !== '')
      setRobots(parsed)
      setDisabledNotice(null)
      setLoadError(null)
    } catch (e) {
      const info = formatApiError(e)
      if (info.code === 'ROBOT_REGISTRY_DISABLED') {
        setDisabledNotice({ code: info.code, message: info.message })
        setLoadError(null)
        setRobots([])
        setTokenRobotId(null)
      } else {
        setDisabledNotice(null)
        setLoadError(info.code ? `${info.code}: ${info.message}` : info.message)
      }
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    void loadRobots()
  }, [loadRobots])

  const idProblem = newRobotId.trim() ? validateRobotId(newRobotId) : null
  const canRegister = !busy && !disabledNotice && !loading && newRobotId.trim() !== '' && idProblem === null

  const onRegister = async () => {
    const id = newRobotId.trim()
    const err = validateRobotId(id)
    if (err) {
      toast.say(err, 'fault')
      return
    }
    setBusy(true)
    try {
      await registerRobot(id)
      toast.say(`机器人 ${id} 已登记`)
      setNewRobotId('')
      await loadRobots()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const onBind = async (robotId: string, deviceId: string) => {
    if (!deviceId) {
      toast.say('请先选择目标设备', 'fault')
      return
    }
    setBusy(true)
    try {
      const res = await putRobotBinding(robotId, { deviceId })
      toast.say(res?.changed === false ? `机器人 ${robotId} 绑定无变化` : `机器人 ${robotId} 已绑定到 ${shortId(deviceId, 14)}`)
      await Promise.all([loadRobots(), onBindingChanged()])
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const onUnbind = async (r: RegisteredRobotRow) => {
    if (!confirm(`解绑机器人 ${r.robotId} 与设备 ${r.deviceId}?`)) return
    setBusy(true)
    try {
      await deleteRobotBinding(r.robotId)
      toast.say(`机器人 ${r.robotId} 已解绑`)
      await Promise.all([loadRobots(), onBindingChanged()])
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const deviceNameById = useMemo(() => {
    const map = new Map<string, string>()
    for (const d of devices) map.set(d.deviceId, d.deviceName)
    return map
  }, [devices])

  const robotCols = useMemo<Column<RegisteredRobotRow>[]>(
    () => [
      {
        key: 'robotId',
        header: '机器人 ID',
        render: (r) => <span className="mono">{r.robotId}</span>,
      },
      {
        key: 'deviceId',
        header: '绑定设备',
        render: (r) => {
          if (!r.deviceId) return <span className="soft">未绑定</span>
          const name = deviceNameById.get(r.deviceId)
          return (
            <div>
              {name ? <b>{name}</b> : null}
              <div className={name ? 'cell-sub mono' : 'mono'}>{r.deviceId}</div>
            </div>
          )
        },
      },
      {
        key: 'createdMs',
        header: '登记时间',
        render: (r) => <span className="muted num" style={{ fontSize: 12 }}>{fmtMs(r.createdMs)}</span>,
      },
      {
        key: 'ops',
        header: '操作',
        render: (r) => {
          const chosen = bindDraft[r.robotId] ?? (r.deviceId || devices[0]?.deviceId || '')
          const tokensOpen = tokenRobotId === r.robotId
          return (
            <span style={{ display: 'inline-flex', gap: 6, flexWrap: 'wrap', alignItems: 'center' }}>
              <select
                aria-label={`选择 ${r.robotId} 绑定设备`}
                data-testid={`robot-bind-select-${r.robotId}`}
                className="fb-input"
                style={{ width: 'auto', minWidth: 160 }}
                disabled={busy || Boolean(disabledNotice) || devices.length === 0}
                value={chosen}
                onChange={(e) => setBindDraft((prev) => ({ ...prev, [r.robotId]: e.target.value }))}
              >
                {devices.length === 0 ? (
                  <option value="">无可用设备</option>
                ) : (
                  devices.map((d) => (
                    <option key={d.deviceId} value={d.deviceId}>
                      {d.deviceName ? `${d.deviceName} (${shortId(d.deviceId, 12)})` : d.deviceId}
                    </option>
                  ))
                )}
              </select>
              <button
                className="btn btn-sm"
                data-testid={`robot-bind-btn-${r.robotId}`}
                disabled={busy || Boolean(disabledNotice) || !chosen}
                onClick={() => void onBind(r.robotId, chosen)}
              >
                绑定
              </button>
              <button
                className="btn btn-sm btn-danger"
                data-testid={`robot-unbind-btn-${r.robotId}`}
                disabled={busy || Boolean(disabledNotice) || !r.deviceId}
                onClick={() => void onUnbind(r)}
              >
                解绑
              </button>
              <button
                className="btn btn-sm"
                data-testid={`robot-tokens-btn-${r.robotId}`}
                disabled={busy}
                aria-pressed={tokensOpen}
                onClick={() => setTokenRobotId(tokensOpen ? null : r.robotId)}
              >
                {tokensOpen ? '收起令牌' : '令牌'}
              </button>
            </span>
          )
        },
      },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [bindDraft, busy, devices, deviceNameById, disabledNotice, tokenRobotId],
  )

  return (
    <div className="panel" data-testid="robots-panel">
      <div className="panel-title" style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
        <span>
          机器人注册表{' '}
          <span className="cnt" data-testid="robots-count">
            {loading ? '…' : disabledNotice ? '未启用' : `${robots.length} 个`}
          </span>
        </span>
        <span style={{ flex: 1 }} />
        <button className="btn btn-sm btn-ghost" disabled={loading || busy} onClick={() => void loadRobots()}>
          刷新
        </button>
      </div>

      {disabledNotice && (
        <div className="notice is-warn" role="status" data-testid="robot-registry-disabled">
          <div>
            机器人注册表未启用(需服务端启动参数 <code className="mono">-enable-robot-registry</code>),登记、绑定与解绑操作已禁用。
          </div>
          <div className="field-hint" style={{ marginTop: 4 }}>
            服务端原话:<span className="mono">{disabledNotice.code}</span> — {disabledNotice.message}
          </div>
        </div>
      )}

      {loadError && (
        <div className="notice is-fault" role="alert" data-testid="robot-registry-error">
          机器人注册表读取失败:{loadError}
        </div>
      )}

      <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginBottom: 10 }}>
        <input
          type="text"
          className="fb-input"
          style={{ flex: 1, maxWidth: 320 }}
          placeholder="新机器人 ID(字母/数字/_/-,非 admin/approver)"
          data-testid="robot-register-input"
          disabled={busy || Boolean(disabledNotice)}
          value={newRobotId}
          onChange={(e) => setNewRobotId(e.target.value)}
        />
        <button
          className="btn btn-primary btn-sm"
          data-testid="robot-register-btn"
          disabled={!canRegister}
          onClick={() => void onRegister()}
        >
          登记机器人
        </button>
      </div>
      {idProblem && !disabledNotice && (
        <div className="field-hint" style={{ color: 'var(--fault)', marginBottom: 10 }} data-testid="robot-register-error">
          {idProblem}
        </div>
      )}

      {!disabledNotice && (
        <div data-testid="robots-table">
          <DataTable
            columns={robotCols}
            rows={robots}
            loading={loading}
            rowKey={(r) => r.robotId}
            emptyTitle="尚未登记机器人"
            emptyHint="在上方输入 robotId 并点击「登记机器人」"
          />
        </div>
      )}

      {tokenRobotId && !disabledNotice && (
        <RobotTokensPanel key={tokenRobotId} robotId={tokenRobotId} onClose={() => setTokenRobotId(null)} />
      )}
    </div>
  )
}

/** 机器人行内 OpenAPI 令牌管理子面板:列表 / 签发(原文只显示一次) / 吊销。 */
function RobotTokensPanel({ robotId, onClose }: { robotId: string; onClose: () => void }) {
  const toast = useToast()
  const [loading, setLoading] = useState(true)
  const [tokens, setTokens] = useState<RobotOpenAPITokenRow[]>([])
  const [loadError, setLoadError] = useState<string | null>(null)
  const [tenant, setTenant] = useState('')
  const [busy, setBusy] = useState(false)
  const [issued, setIssued] = useState<IssuedRobotOpenAPIToken | null>(null)

  const loadTokens = useCallback(async () => {
    setLoading(true)
    try {
      const res = await getRobotOpenAPITokens(robotId)
      setTokens(Array.isArray(res?.tokens) ? res.tokens : [])
      setLoadError(null)
    } catch (e) {
      setLoadError(errMessage(e))
    } finally {
      setLoading(false)
    }
  }, [robotId])

  useEffect(() => {
    void loadTokens()
  }, [loadTokens])

  const onIssue = async () => {
    setBusy(true)
    try {
      const t = tenant.trim()
      const res = await issueRobotOpenAPIToken(robotId, t ? { tenant: t } : undefined)
      setIssued(res)
      toast.say(`已签发令牌(${robotId}):原文见下方,仅显示一次`)
      await loadTokens()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const onRevokeAll = async () => {
    if (!confirm(`吊销机器人 ${robotId} 的全部活跃 OpenAPI 令牌?调用方将立即失效。`)) return
    setBusy(true)
    try {
      const res = await revokeRobotOpenAPITokens(robotId)
      toast.say(`已吊销 ${res?.revoked ?? 0} 枚活跃令牌`)
      await loadTokens()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const tokenCols = useMemo<Column<RobotOpenAPITokenRow>[]>(
    () => [
      { key: 'hashPrefix', header: '哈希前缀', render: (t) => <span className="mono">{t.hashPrefix}</span> },
      { key: 'tenant', header: '租户', render: (t) => <span className="mono">{t.tenant || 'default'}</span> },
      { key: 'status', header: '状态', render: (t) => <Glyph {...stateGlyph(t.status)} /> },
      { key: 'createdMs', header: '签发于', render: (t) => <span className="muted num" style={{ fontSize: 12 }}>{fmtMs(t.createdMs)}</span> },
      {
        key: 'lastUsedMs',
        header: '最近使用',
        render: (t) => <span className="muted num" style={{ fontSize: 12 }}>{t.lastUsedMs ? fmtMs(t.lastUsedMs) : '未使用'}</span>,
      },
    ],
    [],
  )

  return (
    <div className="panel" data-testid="robot-tokens-panel" style={{ marginTop: 14, background: 'var(--surface-2)' }}>
      <div className="panel-title" style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
        <span>
          机器人令牌 · <span className="mono">{robotId}</span>{' '}
          <span className="cnt">{loading ? '…' : `${tokens.length} 枚`}</span>
        </span>
        <span style={{ flex: 1 }} />
        <button className="btn btn-sm btn-ghost" disabled={loading || busy} onClick={() => void loadTokens()}>
          刷新
        </button>
        <button className="btn btn-sm btn-ghost" onClick={onClose}>
          收起
        </button>
      </div>

      <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap', marginBottom: 10 }}>
        <input
          type="text"
          className="fb-input"
          style={{ width: 180 }}
          placeholder="租户(默认 default)"
          data-testid="robot-token-tenant"
          disabled={busy}
          value={tenant}
          onChange={(e) => setTenant(e.target.value)}
        />
        <button
          className="btn btn-sm btn-primary"
          data-testid="robot-token-issue"
          disabled={busy}
          onClick={() => void onIssue()}
        >
          签发令牌
        </button>
        <button
          className="btn btn-sm btn-danger"
          data-testid="robot-token-revoke"
          disabled={busy}
          onClick={() => void onRevokeAll()}
        >
          吊销全部活跃令牌
        </button>
      </div>

      {issued && (
        <div className="notice is-warn" role="status" data-testid="issued-robot-token-notice" style={{ marginBottom: 10 }}>
          <div>
            新令牌(机器人 <b className="mono">{issued.robotId}</b>
            {issued.tenant ? <> · 租户 <b className="mono">{issued.tenant}</b></> : null}
            {issued.scope ? <> · 作用域 <b className="mono">{issued.scope}</b></> : null}):
            <b>只显示这一次</b>,服务端仅存哈希不可再查,请立即保存到密钥管理。
          </div>
          {issued.note ? <div className="field-hint" style={{ marginTop: 4 }}>{issued.note}</div> : null}
          <pre className="codeblock" data-testid="issued-robot-token" style={{ marginTop: 8 }}>{issued.token}</pre>
          <button
            className="btn btn-sm btn-ghost"
            style={{ marginTop: 6 }}
            data-testid="issued-robot-token-dismiss"
            onClick={() => setIssued(null)}
          >
            我已保存,收起
          </button>
        </div>
      )}

      {loadError && (
        <div className="notice is-fault" role="alert" style={{ marginBottom: 10 }}>
          令牌列表拉取失败:{loadError}
        </div>
      )}

      <div data-testid="robot-tokens-table">
        <DataTable
          columns={tokenCols}
          rows={tokens}
          loading={loading}
          rowKey={(t, i) => `${t.hashPrefix}-${t.createdMs}-${i}`}
          emptyTitle="该机器人暂无令牌"
          emptyHint="点击上方「签发令牌」创建兼容面 OpenAPI 令牌"
        />
      </div>
    </div>
  )
}

/** 设备抽屉内的「运行时段」面板:读回 / 校验保存 / 下发到设备(601 reconcile)。 */
function DeviceRuntimeWindowPanel({ device }: { device: Device }) {
  const toast = useToast()
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [entry, setEntry] = useState<DeviceRuntimeConfigEntry | null>(null)
  const [enabled, setEnabled] = useState(false)
  const [startStr, setStartStr] = useState('480')
  const [endStr, setEndStr] = useState('1080')
  const [busy, setBusy] = useState(false)
  const [saveResult, setSaveResult] = useState<Loose | null>(null)
  const [reconcileResult, setReconcileResult] = useState<
    { ok: true; data: Loose } | { ok: false; code?: string; message: string } | null
  >(null)

  const load = useCallback(async () => {
    setLoading(true)
    try {
      const snap = await getSettings()
      const found = extractDeviceRuntimeConfig(snap, device.deviceId)
      setEntry(found)
      if (found?.runtimeWindow) {
        setEnabled(found.runtimeWindow.enabled)
        setStartStr(String(found.runtimeWindow.startMinute))
        setEndStr(String(found.runtimeWindow.endMinute))
      }
      setLoadError(null)
    } catch (e) {
      setLoadError(errMessage(e))
    } finally {
      setLoading(false)
    }
  }, [device.deviceId])

  useEffect(() => {
    void load()
  }, [load])

  const check = validateRuntimeWindow(startStr, endStr)

  const onSave = async () => {
    if (!check.ok) {
      toast.say(check.error, 'fault')
      return
    }
    setBusy(true)
    try {
      const res = await putDeviceRuntimeWindow(device.deviceId, {
        enabled,
        startMinute: check.startMinute,
        endMinute: check.endMinute,
      })
      setSaveResult(res)
      toast.say('运行时段已保存')
      await load()
    } catch (e) {
      toast.say(errMessage(e), 'fault')
    } finally {
      setBusy(false)
    }
  }

  const onReconcile = async () => {
    setBusy(true)
    try {
      const res = await reconcileDeviceRuntimeWindow(device.deviceId)
      setReconcileResult({ ok: true, data: res })
      toast.say(res?.replay ? '运行时段下发已命中同版本重放(601)' : '运行时段已下发到设备(601)')
      await load()
    } catch (e) {
      const info = formatApiError(e)
      setReconcileResult({ ok: false, code: info.code, message: info.message })
      toast.say(info.code ? `${info.code}: ${info.message}` : info.message, 'fault')
    } finally {
      setBusy(false)
    }
  }

  const versions = entry?.configState?.versions
  const notifyObj = (saveResult?.notify && typeof saveResult.notify === 'object'
    ? saveResult.notify
    : null) as Record<string, unknown> | null

  return (
    <div className="panel" data-testid="runtime-window-panel">
      <div className="panel-title" style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
        <span>运行时段 (runtime_window)</span>
        <span style={{ flex: 1 }} />
        <button className="btn btn-sm btn-ghost" disabled={loading || busy} onClick={() => void load()}>
          刷新
        </button>
      </div>

      {loadError && (
        <div className="notice is-fault" role="alert" style={{ marginBottom: 10 }}>
          读取设备运行时段失败:{loadError}
        </div>
      )}

      <div className="field-hint" style={{ marginBottom: 10 }} data-testid="rw-config-state">
        {loading ? (
          '正在读取配置快照…'
        ) : entry ? (
          <>
            三态版本:desired=<b className="mono">{versions?.desired ?? 0}</b> · persisted=
            <b className="mono">{versions?.persisted ?? 0}</b> · runtime=
            <b className="mono">{versions?.runtime ?? 0}</b>
            {entry.configState?.runtimeStatus ? <> · 状态 <span className="mono">{entry.configState.runtimeStatus}</span></> : null}
            {entry.configState?.state ? <> ({entry.configState.state})</> : null}
          </>
        ) : (
          '尚未配置运行时段(desired=0);保存后写入期望值,再点「下发到设备」投递 601 配置指令。'
        )}
      </div>

      <div className="field">
        <label className="check">
          <input
            type="checkbox"
            data-testid="rw-enabled"
            disabled={busy}
            checked={enabled}
            onChange={(e) => setEnabled(e.target.checked)}
          />
          启用运行时段限制
        </label>
      </div>

      <div className="field-row">
        <div className="field">
          <label htmlFor="rw-start">开始分钟 (0..1439)</label>
          <input
            id="rw-start"
            type="number"
            min={0}
            max={1439}
            step={1}
            className="mono"
            data-testid="rw-start"
            disabled={busy}
            value={startStr}
            onChange={(e) => setStartStr(e.target.value)}
          />
          <span className="field-hint">
            对应时间:{/^\d+$/.test(startStr.trim()) ? formatMinuteOfDay(Number(startStr.trim())) : '—'}
          </span>
        </div>
        <div className="field">
          <label htmlFor="rw-end">结束分钟 (0..1439)</label>
          <input
            id="rw-end"
            type="number"
            min={0}
            max={1439}
            step={1}
            className="mono"
            data-testid="rw-end"
            disabled={busy}
            value={endStr}
            onChange={(e) => setEndStr(e.target.value)}
          />
          <span className="field-hint">
            对应时间:{/^\d+$/.test(endStr.trim()) ? formatMinuteOfDay(Number(endStr.trim())) : '—'}
            {/* 审计 M2:服务端允许 start>end(跨零点窗),界面同口径并标明 */}
            {Number(startStr) > Number(endStr) && /^\d+$/.test(startStr.trim()) && /^\d+$/.test(endStr.trim()) ? '(跨零点)' : ''}
          </span>
        </div>
      </div>

      {!check.ok && (
        <div className="notice is-fault" role="alert" data-testid="rw-validation-error" style={{ marginBottom: 10 }}>
          {check.error}
        </div>
      )}

      <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', alignItems: 'center' }}>
        <button
          className="btn btn-primary btn-sm"
          data-testid="rw-save"
          disabled={busy || !check.ok}
          onClick={() => void onSave()}
        >
          保存运行时段
        </button>
        <button
          className="btn btn-sm"
          data-testid="rw-reconcile"
          disabled={busy}
          onClick={() => void onReconcile()}
        >
          下发到设备
        </button>
        {!device.online && (
          <span className="soft" style={{ fontSize: 11.5 }}>
            当前设备离线:下发 601 将排队等待设备上线回报
          </span>
        )}
      </div>

      {notifyObj && (
        <div className="field-hint" style={{ marginTop: 10 }} data-testid="rw-save-result">
          保存联动(307):dispatched=<span className="mono">{String(Boolean(notifyObj.dispatched))}</span>
          {notifyObj.commandId ? <> · commandId=<span className="mono">{String(notifyObj.commandId)}</span></> : null}
          {notifyObj.error ? <> · error=<span className="mono">{String(notifyObj.error)}</span></> : null}
        </div>
      )}

      {reconcileResult && (
        <div
          className={reconcileResult.ok ? 'notice' : 'notice is-fault'}
          role={reconcileResult.ok ? 'status' : 'alert'}
          data-testid="rw-reconcile-result"
          style={{ marginTop: 12, marginBottom: 0 }}
        >
          {reconcileResult.ok ? (
            <>
              <div>
                601 下发返回:dispatched=<b className="mono">{String(Boolean(reconcileResult.data.dispatched))}</b>
                {reconcileResult.data.replay ? <> · <b className="mono">replay=true</b></> : null}
                {reconcileResult.data.commandId ? (
                  <> · commandId=<b className="mono">{String(reconcileResult.data.commandId)}</b></>
                ) : null}
              </div>
              {typeof reconcileResult.data.note === 'string' && reconcileResult.data.note ? (
                <div className="field-hint" style={{ marginTop: 4 }}>{reconcileResult.data.note}</div>
              ) : null}
              <pre className="codeblock">{JSON.stringify(reconcileResult.data, null, 2)}</pre>
            </>
          ) : (
            <div>
              下发失败:
              {reconcileResult.code ? <b className="mono">{reconcileResult.code}</b> : null}
              {reconcileResult.code ? ' — ' : ''}
              {reconcileResult.message}
            </div>
          )}
        </div>
      )}
    </div>
  )
}
