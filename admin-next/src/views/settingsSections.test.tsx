// Settings 新区块组件单测:覆盖 L1 接收人白名单、事件回调开关、熔断参数表单、
// 查询留存策略(含 503 未启用与 409 版本冲突提示)、配置三态本地域收敛。
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../api/client'
import * as endpoints from '../api/endpoints'
import { ToastProvider } from '../ui/Toast'
import Settings from './Settings'

vi.mock('../api/endpoints', () => ({
  getDevices: vi.fn(),
  getFileDomains: vi.fn(),
  getQueryRetentionSettings: vi.fn(),
  getSettings: vi.fn(),
  getTokens: vi.fn(),
  getWhitelist: vi.fn(),
  putBreakerSettings: vi.fn(),
  putEncryptionSettings: vi.fn(),
  putEventCallbackSettings: vi.fn(),
  putFileDomains: vi.fn(),
  putGuardSettings: vi.fn(),
  putQueryRetentionSettings: vi.fn(),
  reconcileConfigDomain: vi.fn(),
  resetBreaker: vi.fn(),
  rotateToken: vi.fn(),
  whitelistOp: vi.fn(),
}))

const mocks = vi.mocked(endpoints)

function baseSettings() {
  return {
    guard: {
      l1WindowSeconds: 60,
      l1MaxPerTx: 10,
      whitelistDefaultDeny: false,
      source: 'default',
      configState: { versions: { desired: 1, persisted: 1, runtime: 1 }, runtimeStatus: 'applied', state: 'applied' },
    },
    breaker: {
      state: 'closed',
      windowSeconds: 60,
      minSamples: 10,
      threshold: 0.5,
      cooldownSeconds: 30,
      closeSamples: 3,
      source: 'default',
    },
    encryption: {
      enabled: false,
      enforced: false,
      configState: { versions: { desired: 2, persisted: 2, runtime: 2 }, runtimeStatus: 'applied', state: 'applied' },
    },
    eventCallbacks: {
      pushEventCallback: true,
      pushImage: false,
      source: 'default',
      configState: { versions: { desired: 0, persisted: 0, runtime: 0 }, runtimeStatus: 'unreportable' },
    },
    deviceConfigs: [],
    counts: { activeTokens: 1, whitelistEntries: 1 },
  }
}

function setupDefaultMocks() {
  mocks.getSettings.mockResolvedValue(baseSettings())
  mocks.getTokens.mockResolvedValue({ tokens: [], count: 0 })
  mocks.getFileDomains.mockResolvedValue({ domains: [], count: 0 })
  mocks.getDevices.mockResolvedValue({
    devices: [
      {
        deviceId: 'dev-alpha',
        robotId: 'rob-1',
        deviceName: '测试机甲',
        status: 'active',
        online: false,
        tokenVersion: 1,
        epoch: 0,
        pairedAtMs: 1,
        updatedAtMs: 1,
        lastSessionMs: 0,
        clientVersion: '',
        clientVersionReportedAtMs: 0,
        wecomVersion: '',
        wecomVersionReportedAtMs: 0,
      },
      {
        deviceId: 'dev-beta',
        robotId: 'rob-2',
        deviceName: '测试机乙',
        status: 'active',
        online: false,
        tokenVersion: 1,
        epoch: 0,
        pairedAtMs: 1,
        updatedAtMs: 1,
        lastSessionMs: 0,
        clientVersion: '',
        clientVersionReportedAtMs: 0,
        wecomVersion: '',
        wecomVersionReportedAtMs: 0,
      },
    ],
    count: 2,
  })
  mocks.getWhitelist.mockImplementation(async (target: string) => ({
    target,
    recipients: target === 'dev-alpha' ? ['核心群'] : ['乙机群'],
    count: 1,
  }))
  mocks.getQueryRetentionSettings.mockResolvedValue({
    mode: 'A',
    version: 3,
    enabled: true,
    query514Enabled: false,
    query508Enabled: false,
    query239Enabled: false,
  })
}

function renderSettings() {
  return render(
    <ToastProvider>
      <Settings />
    </ToastProvider>,
  )
}

let confirmSpy: { mockRestore(): void } | undefined

beforeEach(() => {
  vi.clearAllMocks()
  setupDefaultMocks()
  confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(true)
})

afterEach(() => {
  confirmSpy?.mockRestore()
})

describe('Settings: L1 接收人白名单', () => {
  it('默认选中首台设备并带 ?target= 拉取列表;切换设备后重新按新 target 查询', async () => {
    renderSettings()
    await waitFor(() => expect(screen.getByTestId('whitelist-table').textContent).toContain('核心群'))
    expect(mocks.getWhitelist).toHaveBeenCalledWith('dev-alpha')

    fireEvent.change(screen.getByTestId('whitelist-target'), { target: { value: 'dev-beta' } })
    await waitFor(() => expect(screen.getByTestId('whitelist-table').textContent).toContain('乙机群'))
    expect(mocks.getWhitelist).toHaveBeenCalledWith('dev-beta')
  })

  it('新增调用 POST {target, recipient},移除调用 DELETE {target, recipient}', async () => {
    mocks.whitelistOp.mockResolvedValue({ target: 'dev-alpha', recipient: '新接收人' })
    renderSettings()
    await waitFor(() => expect(screen.getByTestId('whitelist-table').textContent).toContain('核心群'))

    fireEvent.change(screen.getByTestId('whitelist-recipient-input'), { target: { value: '  新接收人  ' } })
    fireEvent.click(screen.getByTestId('whitelist-add'))
    await waitFor(() =>
      expect(mocks.whitelistOp).toHaveBeenCalledWith('POST', { target: 'dev-alpha', recipient: '新接收人' }),
    )

    fireEvent.click(screen.getByTestId('whitelist-remove'))
    await waitFor(() =>
      expect(mocks.whitelistOp).toHaveBeenCalledWith('DELETE', { target: 'dev-alpha', recipient: '核心群' }),
    )
  })

  it('白名单查询或新增失败时在区块内如实显示错误', async () => {
    mocks.whitelistOp.mockRejectedValueOnce(new ApiError(400, 'INVALID_INPUT', 'recipient 非法'))
    renderSettings()
    await waitFor(() => expect(screen.getByTestId('whitelist-table').textContent).toContain('核心群'))

    fireEvent.change(screen.getByTestId('whitelist-recipient-input'), { target: { value: '坏名字' } })
    fireEvent.click(screen.getByTestId('whitelist-add'))
    await waitFor(() => expect(screen.getByTestId('whitelist-action-error').textContent).toContain('recipient 非法'))
  })
})

describe('Settings: 事件回调开关', () => {
  it('渲染快照开关状态;点击切换发送 PUT {pushEventCallback, pushImage} 并刷新快照', async () => {
    mocks.putEventCallbackSettings.mockResolvedValueOnce({
      pushEventCallback: false,
      pushImage: false,
      source: 'persisted',
    })
    renderSettings()
    const evSwitch = (await screen.findByTestId('event-cb-push-event')) as HTMLInputElement
    const imgSwitch = screen.getByTestId('event-cb-push-image') as HTMLInputElement
    await waitFor(() => expect(evSwitch.disabled).toBe(false))
    expect(evSwitch.checked).toBe(true)
    expect(imgSwitch.checked).toBe(false)

    fireEvent.click(evSwitch)
    await waitFor(() =>
      expect(mocks.putEventCallbackSettings).toHaveBeenCalledWith({
        pushEventCallback: false,
        pushImage: false,
      }),
    )
    expect(mocks.getSettings.mock.calls.length).toBeGreaterThanOrEqual(2)
  })

  it('切换失败时展示错误提示', async () => {
    mocks.putEventCallbackSettings.mockRejectedValueOnce(new ApiError(503, 'SETTINGS_UNCERTAIN', '持久化待确认'))
    renderSettings()
    const imgSwitch = (await screen.findByTestId('event-cb-push-image')) as HTMLInputElement
    await waitFor(() => expect(imgSwitch.disabled).toBe(false))

    fireEvent.click(imgSwitch)
    await waitFor(() => expect(screen.getByTestId('event-cb-error').textContent).toContain('持久化待确认'))
  })
})

describe('Settings: 熔断器参数表单', () => {
  it('校验越界参数并禁用保存;合法五字段保存后提交准确数值载荷', async () => {
    mocks.putBreakerSettings.mockResolvedValueOnce({ applied: true })
    renderSettings()
    await waitFor(() => expect((screen.getByTestId('breaker-windowSeconds') as HTMLInputElement).value).toBe('60'))

    // 非法值: windowSeconds < 10
    fireEvent.change(screen.getByTestId('breaker-windowSeconds'), { target: { value: '3' } })
    expect(screen.getByTestId('breaker-errors').textContent).toContain('windowSeconds')
    expect((screen.getByTestId('breaker-save') as HTMLButtonElement).disabled).toBe(true)

    // 改为合法五字段并提交
    fireEvent.change(screen.getByTestId('breaker-windowSeconds'), { target: { value: '120' } })
    fireEvent.change(screen.getByTestId('breaker-minSamples'), { target: { value: '20' } })
    fireEvent.change(screen.getByTestId('breaker-threshold'), { target: { value: '0.6' } })
    fireEvent.change(screen.getByTestId('breaker-cooldownSeconds'), { target: { value: '45' } })
    fireEvent.change(screen.getByTestId('breaker-closeSamples'), { target: { value: '5' } })

    fireEvent.click(screen.getByTestId('breaker-save'))
    await waitFor(() =>
      expect(mocks.putBreakerSettings).toHaveBeenCalledWith({
        windowSeconds: 120,
        minSamples: 20,
        threshold: 0.6,
        cooldownSeconds: 45,
        closeSamples: 5,
      }),
    )
  })
})

describe('Settings: 查询留存策略(乐观锁)', () => {
  it('展示 mode/version/enabled;切换并保存时携带 expectedVersion', async () => {
    mocks.putQueryRetentionSettings.mockResolvedValueOnce({ mode: 'B', version: 4, enabled: true })
    renderSettings()
    await waitFor(() => expect(screen.getByTestId('query-retention-version').textContent).toBe('v3'))
    expect(screen.getByTestId('query-retention-mode-badge').textContent).toContain('模式 A')
    expect(screen.getByTestId('query-retention-enabled').textContent).toContain('已启用')

    fireEvent.change(screen.getByTestId('query-retention-mode'), { target: { value: 'B' } })
    fireEvent.click(screen.getByTestId('query-retention-save'))
    await waitFor(() =>
      expect(mocks.putQueryRetentionSettings).toHaveBeenCalledWith({
        mode: 'B',
        expectedVersion: 3,
      }),
    )
  })

  it('409 CONFIG_CHANGED 时明确提示「配置已被他人修改，请刷新」,不静默覆盖重发', async () => {
    mocks.putQueryRetentionSettings.mockRejectedValueOnce(
      new ApiError(409, 'CONFIG_CHANGED', 'Reload the current configuration before saving'),
    )
    renderSettings()
    await waitFor(() => expect(screen.getByTestId('query-retention-version').textContent).toBe('v3'))

    fireEvent.change(screen.getByTestId('query-retention-mode'), { target: { value: 'B' } })
    fireEvent.click(screen.getByTestId('query-retention-save'))
    await waitFor(() =>
      expect(screen.getByTestId('query-retention-conflict').textContent).toContain('配置已被他人修改，请刷新'),
    )
    // 严格只发一次 PUT,绝不静默重试覆盖
    expect(mocks.putQueryRetentionSettings).toHaveBeenCalledTimes(1)
  })

  it('服务端 503 QUERY_RETENTION_DISABLED 时展示只读未启用提示', async () => {
    mocks.getQueryRetentionSettings.mockRejectedValue(
      new ApiError(503, 'QUERY_RETENTION_DISABLED', 'Synthetic query retention candidate is not enabled'),
    )
    renderSettings()
    await waitFor(() =>
      expect(screen.getByTestId('query-retention-disabled').textContent).toContain('-enable-query-retention'),
    )
    expect(screen.queryByTestId('query-retention-save')).toBeNull()
  })
})

describe('Settings: 配置三态收敛', () => {
  it('三域收敛按钮调用对应 domain,成功展示 applied、失败展示 failed', async () => {
    mocks.reconcileConfigDomain
      .mockResolvedValueOnce({
        domain: 'guard',
        reconciled: true,
        replay: false,
        versions: { desired: 1, persisted: 1, runtime: 1 },
        runtimeStatus: 'applied',
      })
      .mockRejectedValueOnce(new ApiError(409, 'CONFIG_RECONCILE_FAILED', '收敛失败:持久化值损坏'))
      .mockResolvedValueOnce({
        domain: 'event_callbacks',
        reconciled: true,
        replay: true,
        versions: { desired: 0, persisted: 0, runtime: 0 },
        runtimeStatus: 'applied',
      })

    renderSettings()
    await waitFor(() => expect((screen.getByTestId('reconcile-btn-guard') as HTMLButtonElement).disabled).toBe(false))

    fireEvent.click(screen.getByTestId('reconcile-btn-guard'))
    await waitFor(() => expect(screen.getByTestId('reconcile-result-guard').textContent).toContain('applied'))
    expect(mocks.reconcileConfigDomain).toHaveBeenCalledWith('guard')

    fireEvent.click(screen.getByTestId('reconcile-btn-encryption'))
    await waitFor(() => {
      const text = screen.getByTestId('reconcile-result-encryption').textContent ?? ''
      expect(text).toContain('failed')
      expect(text).toContain('持久化值损坏')
    })
    expect(mocks.reconcileConfigDomain).toHaveBeenCalledWith('encryption')

    fireEvent.click(screen.getByTestId('reconcile-btn-event_callbacks'))
    await waitFor(() => {
      const text = screen.getByTestId('reconcile-result-event_callbacks').textContent ?? ''
      expect(text).toContain('applied')
      expect(text).toContain('幂等重放')
    })
    expect(mocks.reconcileConfigDomain).toHaveBeenCalledWith('event_callbacks')
  })
})
