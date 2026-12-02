// 设备台账扩展区单测:机器人注册表(未启用禁用 + 启用登记/绑定/解绑)、机器人行内 OpenAPI 令牌
// (列表/签发一次显示/吊销)、设备抽屉运行时段(0..1439 & start<end 校验 / 保存读回 / 601 reconcile)。
// 用全局 fetch 打桩(不打桩 endpoints/client),连真实请求 URL、方法、Bearer 头、JSON 请求体与 ApiError 归约一并核验。
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { configureAuth } from '../api/client'
import { ToastProvider } from '../ui/Toast'
import Devices, {
  extractDeviceRuntimeConfig,
  formatMinuteOfDay,
  validateRobotId,
  validateRuntimeWindow,
} from './Devices'

interface RecordedCall {
  url: string
  method: string
  auth?: string
  body?: unknown
}

function jsonResp(data: unknown, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

const SAMPLE_DEVICES = [
  {
    deviceId: 'dev-alpha-01',
    robotId: 'bot-alpha',
    deviceName: '测试机甲',
    status: 'active',
    online: false,
    tokenVersion: 1,
    epoch: 2,
    pairedAtMs: 1700000000000,
    updatedAtMs: 1700000100000,
    lastSessionMs: 0,
    clientVersion: '2.1.0',
    clientVersionReportedAtMs: 0,
    wecomVersion: '5.0.13',
    wecomVersionReportedAtMs: 0,
  },
  {
    deviceId: 'dev-beta-02',
    robotId: '',
    deviceName: '测试机乙',
    status: 'active',
    online: true,
    tokenVersion: 1,
    epoch: 1,
    pairedAtMs: 1700000200000,
    updatedAtMs: 1700000300000,
    lastSessionMs: 1700000300000,
    clientVersion: '2.1.0',
    clientVersionReportedAtMs: 0,
    wecomVersion: '5.0.13',
    wecomVersionReportedAtMs: 0,
  },
]

function mountDevices() {
  return render(
    <ToastProvider>
      <Devices />
    </ToastProvider>,
  )
}

beforeEach(() => {
  configureAuth(() => 'admin-test-tok', () => {})
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('Devices 纯函数校验与提取', () => {
  it('validateRobotId:合法字符放行,保留名与非法字符拒绝', () => {
    expect(validateRobotId('bot_01-a')).toBeNull()
    expect(validateRobotId('  bot-2  ')).toBeNull()
    expect(validateRobotId('')).toMatch(/请输入/)
    expect(validateRobotId('bad space')).toMatch(/字母/)
    expect(validateRobotId('a'.repeat(129))).toMatch(/1\.\.128/)
    expect(validateRobotId('admin')).toMatch(/保留名/)
    expect(validateRobotId('approver')).toMatch(/保留名/)
  })

  it('validateRuntimeWindow:0..1439 整数;start>end=跨零点窗放行;start==end 拒绝', () => {
    expect(validateRuntimeWindow('0', '1439')).toEqual({ ok: true, startMinute: 0, endMinute: 1439, crossMidnight: false })
    expect(validateRuntimeWindow('540', '1080')).toEqual({ ok: true, startMinute: 540, endMinute: 1080, crossMidnight: false })
    expect(validateRuntimeWindow('1320', '360')).toEqual({ ok: true, startMinute: 1320, endMinute: 360, crossMidnight: true })
    expect(validateRuntimeWindow('600', '600').ok).toBe(false)
    expect(validateRuntimeWindow('-1', '600').ok).toBe(false)
    expect(validateRuntimeWindow('0', '1440').ok).toBe(false)
    expect(validateRuntimeWindow('10.5', '600').ok).toBe(false)
    expect(validateRuntimeWindow('', '600').ok).toBe(false)
  })

  it('formatMinuteOfDay 与 extractDeviceRuntimeConfig', () => {
    expect(formatMinuteOfDay(0)).toBe('00:00')
    expect(formatMinuteOfDay(545)).toBe('09:05')
    expect(formatMinuteOfDay(1439)).toBe('23:59')
    expect(formatMinuteOfDay(1440)).toBe('—')
    expect(formatMinuteOfDay(-1)).toBe('—')

    const extracted = extractDeviceRuntimeConfig(
      {
        deviceConfigs: [
          {
            domain: 'device.dev-alpha-01.runtime_window',
            deviceId: 'dev-alpha-01',
            runtimeWindow: { enabled: true, startMinute: 480, endMinute: 1080 },
            configState: { versions: { desired: 2, persisted: 1, runtime: 1 }, runtimeStatus: 'pending' },
          },
        ],
      },
      'dev-alpha-01',
    )
    expect(extracted?.runtimeWindow).toEqual({ enabled: true, startMinute: 480, endMinute: 1080 })
    expect(extracted?.configState?.versions?.desired).toBe(2)
    expect(extractDeviceRuntimeConfig({ deviceConfigs: [] }, 'dev-alpha-01')).toBeNull()
  })
})

describe('机器人注册表区:默认旗标未启用 vs 启用后完整操作', () => {
  it('未启用(-enable-robot-registry 关闭 → 409 ROBOT_REGISTRY_DISABLED):展示服务端原话并禁用操作', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/v1/admin/devices') return jsonResp({ devices: SAMPLE_DEVICES, count: 2 })
        if (url === '/api/v1/admin/robots') {
          return jsonResp(
            { error: 'ROBOT_REGISTRY_DISABLED', message: 'Robot registry operation could not be completed safely.' },
            409,
          )
        }
        return jsonResp({}, 404)
      }),
    )

    mountDevices()
    const notice = await screen.findByTestId('robot-registry-disabled')
    expect(notice.textContent).toContain('ROBOT_REGISTRY_DISABLED')
    expect(notice.textContent).toContain('Robot registry operation could not be completed safely.')
    expect(notice.textContent).toContain('-enable-robot-registry')
    expect((screen.getByTestId('robot-register-input') as HTMLInputElement).disabled).toBe(true)
    expect((screen.getByTestId('robot-register-btn') as HTMLButtonElement).disabled).toBe(true)
    expect(screen.getByTestId('robots-count').textContent).toBe('未启用')
  })

  it('已启用:列表、登记校验与 POST /robots、绑定 POST /binding、解绑确认弹窗与 DELETE /binding', async () => {
    const calls: RecordedCall[] = []
    let robotsState = [
      { robotId: 'bot-alpha', deviceId: 'dev-alpha-01', createdMs: 1700000001000 },
      { robotId: 'bot-free', deviceId: '', createdMs: 1700000002000 },
    ]
    const confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(true)

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        const method = init?.method ?? 'GET'
        const headers = (init?.headers ?? {}) as Record<string, string>
        const body = init?.body ? JSON.parse(String(init.body)) : undefined
        calls.push({ url, method, auth: headers['Authorization'], body })

        if (url === '/api/v1/admin/devices') return jsonResp({ devices: SAMPLE_DEVICES, count: 2 })
        if (url === '/api/v1/admin/robots' && method === 'GET') {
          return jsonResp({ enabled: true, robots: robotsState, count: robotsState.length })
        }
        if (url === '/api/v1/admin/robots' && method === 'POST') {
          const rid = String((body as { robotId: string }).robotId)
          robotsState = [...robotsState, { robotId: rid, deviceId: '', createdMs: 1700000009000 }]
          return jsonResp({ robotId: rid, deviceId: '', createdMs: 1700000009000 }, 201)
        }
        if (url === '/api/v1/admin/robots/bot-free/binding' && method === 'POST') {
          const did = String((body as { deviceId: string }).deviceId)
          robotsState = robotsState.map((r) => (r.robotId === 'bot-free' ? { ...r, deviceId: did } : r))
          return jsonResp({ robotId: 'bot-free', deviceId: did, changed: true })
        }
        if (url === '/api/v1/admin/robots/bot-alpha/binding' && method === 'DELETE') {
          robotsState = robotsState.map((r) => (r.robotId === 'bot-alpha' ? { ...r, deviceId: '' } : r))
          return jsonResp({ robotId: 'bot-alpha', deviceId: '', changed: true })
        }
        return jsonResp({}, 404)
      }),
    )

    mountDevices()
    const table = await screen.findByTestId('robots-table')
    await waitFor(() => expect(table.textContent).toContain('bot-alpha'))
    expect(table.textContent).toContain('bot-free')

    // 保留名校验拦截
    const input = screen.getByTestId('robot-register-input')
    fireEvent.change(input, { target: { value: 'admin' } })
    expect(screen.getByTestId('robot-register-error').textContent).toMatch(/保留名/)
    expect((screen.getByTestId('robot-register-btn') as HTMLButtonElement).disabled).toBe(true)

    // 登记新机器人
    fireEvent.change(input, { target: { value: 'bot-gamma' } })
    fireEvent.click(screen.getByTestId('robot-register-btn'))
    await waitFor(() => expect(screen.getByTestId('robots-table').textContent).toContain('bot-gamma'))
    const regCall = calls.find((c) => c.url === '/api/v1/admin/robots' && c.method === 'POST')
    expect(regCall).toMatchObject({ auth: 'Bearer admin-test-tok', body: { robotId: 'bot-gamma' } })

    // 绑定 bot-free 到 dev-beta-02
    fireEvent.change(screen.getByTestId('robot-bind-select-bot-free'), { target: { value: 'dev-beta-02' } })
    fireEvent.click(screen.getByTestId('robot-bind-btn-bot-free'))
    await waitFor(() =>
      expect(calls.some((c) => c.url === '/api/v1/admin/robots/bot-free/binding' && c.method === 'POST')).toBe(true),
    )
    const bindCall = calls.find((c) => c.url === '/api/v1/admin/robots/bot-free/binding' && c.method === 'POST')
    expect(bindCall?.body).toEqual({ deviceId: 'dev-beta-02' })

    // 解绑:先测试取消弹窗不发请求
    confirmSpy.mockReturnValueOnce(false)
    fireEvent.click(screen.getByTestId('robot-unbind-btn-bot-alpha'))
    expect(calls.some((c) => c.url === '/api/v1/admin/robots/bot-alpha/binding' && c.method === 'DELETE')).toBe(false)

    // 确认解绑发 DELETE
    confirmSpy.mockReturnValueOnce(true)
    fireEvent.click(screen.getByTestId('robot-unbind-btn-bot-alpha'))
    await waitFor(() =>
      expect(calls.some((c) => c.url === '/api/v1/admin/robots/bot-alpha/binding' && c.method === 'DELETE')).toBe(true),
    )
    await waitFor(() => expect((screen.getByTestId('robot-unbind-btn-bot-alpha') as HTMLButtonElement).disabled).toBe(true))
  })
})

describe('机器人行内 OpenAPI 令牌:列表 / 签发(仅显示一次) / 吊销', () => {
  it('打开行内令牌面板 → 签发显示一次并可收起/切换清空 → 吊销全部活跃令牌', async () => {
    const calls: RecordedCall[] = []
    let tokenRows: Array<{ hashPrefix: string; tenant: string; status: string; createdMs: number }> = [
      { hashPrefix: 'aabbcc112233', tenant: 'default', status: 'active', createdMs: 1700000010000 },
    ]
    let seq = 0
    vi.spyOn(window, 'confirm').mockReturnValue(true)

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        const method = init?.method ?? 'GET'
        const headers = (init?.headers ?? {}) as Record<string, string>
        const body = init?.body ? JSON.parse(String(init.body)) : undefined
        calls.push({ url, method, auth: headers['Authorization'], body })

        if (url === '/api/v1/admin/devices') return jsonResp({ devices: SAMPLE_DEVICES, count: 2 })
        if (url === '/api/v1/admin/robots') {
          return jsonResp({
            enabled: true,
            robots: [
              { robotId: 'bot-alpha', deviceId: 'dev-alpha-01', createdMs: 1700000001000 },
              { robotId: 'bot-second', deviceId: '', createdMs: 1700000002000 },
            ],
            count: 2,
          })
        }
        if (url === '/api/v1/admin/robots/bot-alpha/openapi-tokens' && method === 'GET') {
          return jsonResp({ robotId: 'bot-alpha', tokens: tokenRows, count: tokenRows.length })
        }
        if (url === '/api/v1/admin/robots/bot-second/openapi-tokens' && method === 'GET') {
          return jsonResp({ robotId: 'bot-second', tokens: [], count: 0 })
        }
        if (url === '/api/v1/admin/robots/bot-alpha/openapi-tokens' && method === 'POST') {
          seq += 1
          const rawTok = `plain-once-secret-${seq}`
          const tnt = (body as { tenant?: string } | undefined)?.tenant ?? 'default'
          tokenRows = [{ hashPrefix: `newprefix000${seq}`, tenant: tnt, status: 'active', createdMs: 1700000020000 }, ...tokenRows]
          return jsonResp(
            { token: rawTok, robotId: 'bot-alpha', tenant: tnt, scope: 'robot', createdMs: 1700000020000 },
            201,
          )
        }
        if (url === '/api/v1/admin/robots/bot-alpha/openapi-tokens' && method === 'DELETE') {
          const active = tokenRows.filter((x) => x.status === 'active').length
          tokenRows = tokenRows.map((x) => ({ ...x, status: 'revoked' }))
          return jsonResp({ robotId: 'bot-alpha', revoked: active })
        }
        return jsonResp({}, 404)
      }),
    )

    mountDevices()
    await waitFor(() => expect(screen.getByTestId('robot-tokens-btn-bot-alpha')).toBeTruthy())
    fireEvent.click(screen.getByTestId('robot-tokens-btn-bot-alpha'))

    const panel = await screen.findByTestId('robot-tokens-panel')
    await waitFor(() => expect(panel.textContent).toContain('aabbcc112233'))

    // 签发令牌(带租户)
    fireEvent.change(within(panel).getByTestId('robot-token-tenant'), { target: { value: 'ops-team' } })
    fireEvent.click(within(panel).getByTestId('robot-token-issue'))
    const tokEl = await screen.findByTestId('issued-robot-token')
    expect(tokEl.textContent).toBe('plain-once-secret-1')
    expect(screen.getByTestId('issued-robot-token-notice').textContent).toContain('只显示这一次')
    expect(calls.find((c) => c.url === '/api/v1/admin/robots/bot-alpha/openapi-tokens' && c.method === 'POST')?.body).toEqual({
      tenant: 'ops-team',
    })
    await waitFor(() => expect(panel.textContent).toContain('newprefix0001'))

    // 收起后一次性令牌原文从 DOM 彻底消失
    fireEvent.click(screen.getByTestId('issued-robot-token-dismiss'))
    expect(screen.queryByTestId('issued-robot-token')).toBeNull()
    expect(panel.textContent).not.toContain('plain-once-secret-1')

    // 再次签发,切换到另一个机器人后原令牌不串台且重新切回不再显示
    fireEvent.click(within(panel).getByTestId('robot-token-issue'))
    await waitFor(() => expect(screen.getByTestId('issued-robot-token').textContent).toBe('plain-once-secret-2'))
    fireEvent.click(screen.getByTestId('robot-tokens-btn-bot-second'))
    await waitFor(() => expect(screen.getByTestId('robot-tokens-panel').textContent).toContain('bot-second'))
    expect(screen.queryByTestId('issued-robot-token')).toBeNull()

    // 切回 bot-alpha 吊销全部活跃令牌
    fireEvent.click(screen.getByTestId('robot-tokens-btn-bot-alpha'))
    await waitFor(() => expect(screen.getByTestId('robot-tokens-panel').textContent).toContain('newprefix0002'))
    expect(screen.queryByTestId('issued-robot-token')).toBeNull()
    fireEvent.click(screen.getByTestId('robot-token-revoke'))
    await waitFor(() =>
      expect(calls.some((c) => c.url === '/api/v1/admin/robots/bot-alpha/openapi-tokens' && c.method === 'DELETE')).toBe(
        true,
      ),
    )
    await waitFor(() => expect(screen.getByTestId('robot-tokens-table').textContent).toContain('revoked'))
  })
})

describe('设备抽屉「运行时段」:读回 / 校验 / 保存后读回 / 下发到设备(含离线与错误态)', () => {
  it('校验拦截、PUT 保存后重新 GET /settings 读回、POST reconcile 展示 200 返回与 409 错误', async () => {
    const calls: RecordedCall[] = []
    let savedEntry: Record<string, unknown> | null = null
    let reconcileAttempt = 0

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        const method = init?.method ?? 'GET'
        const headers = (init?.headers ?? {}) as Record<string, string>
        const body = init?.body ? JSON.parse(String(init.body)) : undefined
        calls.push({ url, method, auth: headers['Authorization'], body })

        if (url === '/api/v1/admin/devices') return jsonResp({ devices: SAMPLE_DEVICES, count: 2 })
        if (url === '/api/v1/admin/robots') {
          return jsonResp({ error: 'ROBOT_REGISTRY_DISABLED', message: 'Robot registry operation could not be completed safely.' }, 409)
        }
        if (url === '/api/v1/admin/settings' && method === 'GET') {
          return jsonResp({ deviceConfigs: savedEntry ? [savedEntry] : [] })
        }
        if (url === '/api/v1/admin/settings/device/dev-alpha-01/runtime-window' && method === 'PUT') {
          const b = body as { enabled: boolean; startMinute: number; endMinute: number }
          savedEntry = {
            domain: 'device.dev-alpha-01.runtime_window',
            deviceId: 'dev-alpha-01',
            runtimeWindow: b,
            configState: { versions: { desired: 1, persisted: 0, runtime: 0 }, runtimeStatus: 'pending', state: 'pending' },
          }
          return jsonResp({
            applied: true,
            domain: 'device.dev-alpha-01.runtime_window',
            deviceId: 'dev-alpha-01',
            runtimeWindow: b,
            configState: savedEntry.configState,
            notify: { dispatched: true, replay: false, commandId: 'cmd-307-1', error: '' },
          })
        }
        if (url === '/api/v1/admin/settings/device.dev-alpha-01.runtime_window/reconcile' && method === 'POST') {
          reconcileAttempt += 1
          if (reconcileAttempt === 1) {
            return jsonResp(
              { error: 'NOTHING_TO_RECONCILE', message: '无待收敛期望版本（desired=0）' },
              409,
            )
          }
          return jsonResp({
            domain: 'device.dev-alpha-01.runtime_window',
            dispatched: true,
            replay: false,
            commandId: 'cmd-601-offline',
            commandType: 601,
            versions: { desired: 1, persisted: 0, runtime: 0 },
            runtimeStatus: 'pending',
            note: '下发≠生效：persisted/runtime 由设备 configAck 与 301 configVersions 双回报推进',
          })
        }
        return jsonResp({}, 404)
      }),
    )

    mountDevices()
    const row = await screen.findByText('测试机甲')
    fireEvent.click(row)

    const panel = await screen.findByTestId('runtime-window-panel')
    await waitFor(() => expect(within(panel).getByTestId('rw-config-state').textContent).toContain('desired=0'))

    // 未保存前点下发 → 如实展示 409 NOTHING_TO_RECONCILE
    fireEvent.click(within(panel).getByTestId('rw-reconcile'))
    const errRes = await screen.findByTestId('rw-reconcile-result')
    expect(errRes.textContent).toContain('NOTHING_TO_RECONCILE')
    expect(errRes.textContent).toContain('desired=0')

    // start == end → 标错并禁用保存(start > end 是服务端允许的跨零点窗,审计 M2)
    fireEvent.change(within(panel).getByTestId('rw-start'), { target: { value: '1000' } })
    fireEvent.change(within(panel).getByTestId('rw-end'), { target: { value: '1000' } })
    expect(within(panel).getByTestId('rw-validation-error').textContent).toContain('不能相同')
    expect((within(panel).getByTestId('rw-save') as HTMLButtonElement).disabled).toBe(true)

    // 填合法值保存
    fireEvent.click(within(panel).getByTestId('rw-enabled'))
    fireEvent.change(within(panel).getByTestId('rw-start'), { target: { value: '540' } })
    fireEvent.change(within(panel).getByTestId('rw-end'), { target: { value: '1080' } })
    expect(within(panel).queryByTestId('rw-validation-error')).toBeNull()

    const settingsCallsBefore = calls.filter((c) => c.url === '/api/v1/admin/settings' && c.method === 'GET').length
    fireEvent.click(within(panel).getByTestId('rw-save'))

    await waitFor(() =>
      expect(calls.filter((c) => c.url === '/api/v1/admin/settings' && c.method === 'GET').length).toBeGreaterThan(
        settingsCallsBefore,
      ),
    )
    const putCall = calls.find(
      (c) => c.url === '/api/v1/admin/settings/device/dev-alpha-01/runtime-window' && c.method === 'PUT',
    )
    expect(putCall).toMatchObject({
      auth: 'Bearer admin-test-tok',
      body: { enabled: true, startMinute: 540, endMinute: 1080 },
    })
    expect(within(panel).getByTestId('rw-config-state').textContent).toContain('desired=1')
    expect(within(panel).getByTestId('rw-save-result').textContent).toContain('cmd-307-1')

    // 保存后点「下发到设备」→ 200 返回如实展示(含 commandId 与 note)
    fireEvent.click(within(panel).getByTestId('rw-reconcile'))
    await waitFor(() => expect(within(panel).getByTestId('rw-reconcile-result').textContent).toContain('cmd-601-offline'))
    expect(within(panel).getByTestId('rw-reconcile-result').textContent).toContain('下发≠生效')
    expect(
      calls.some(
        (c) => c.url === '/api/v1/admin/settings/device.dev-alpha-01.runtime_window/reconcile' && c.method === 'POST',
      ),
    ).toBe(true)
  })
})
