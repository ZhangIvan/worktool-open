// 批次(建批/详情/改行/删行/乐观锁)与定时任务(编辑/乐观锁/创建对账)视图单测。
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('../api/endpoints', () => ({
  getBatches: vi.fn(),
  getBatch: vi.fn(),
  createBatch: vi.fn(),
  updateBatchRow: vi.fn(),
  deleteBatchRow: vi.fn(),
  submitBatch: vi.fn(),
  cancelBatch: vi.fn(),
  getCronJobs: vi.fn(),
  createCronJob: vi.fn(),
  previewCronJob: vi.fn(),
  updateCronJob: vi.fn(),
  setCronJobEnabled: vi.fn(),
  deleteCronJob: vi.fn(),
  getCronCreation: vi.fn(),
  getDevices: vi.fn(),
}))

vi.mock('../state/catalog', () => ({
  useCatalog: () => ({
    commands: [
      { type: 513, name: '查询设备资源', risk: 'L0' },
      { type: 306, name: '查询聊天记录', risk: 'L0' },
    ],
    byType: new Map([
      [513, { type: 513, name: '查询设备资源', risk: 'L0' }],
      [306, { type: 306, name: '查询聊天记录', risk: 'L0' }],
    ]),
    statusLegend: {},
    riskLegend: { L0: '低风险（只读查询）' },
  }),
  cmdLabel: (_cat: unknown, t: number | undefined | null) => (t === 513 ? '查询设备资源 513' : t === 306 ? '查询聊天记录 306' : String(t ?? '—')),
  riskText: (_cat: unknown, r: string | undefined) => (r === 'L0' ? '低风险' : r ?? '—'),
  stateText: (_cat: unknown, s: string | undefined | null) => s ?? '—',
}))

import * as ep from '../api/endpoints'
import { AuthProvider } from '../state/auth'
import { ToastProvider } from '../ui/Toast'
import Batches, {
  MAX_BATCH_NOTE,
  MAX_BATCH_ROWS,
  isBatchLockConflict,
  isBatchRowEditable,
  validateBatchDraft,
} from './Batches'
import type { DraftRowForm } from './Batches'
import Cron, {
  buildCronUpdatePatch,
  formatCronCreationKey,
  formatWindowDuration,
  isCronLockConflict,
} from './Cron'

function wrap(ui: React.ReactElement) {
  return render(
    <MemoryRouter>
      <AuthProvider>
        <ToastProvider>{ui}</ToastProvider>
      </AuthProvider>
    </MemoryRouter>,
  )
}

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.setItem('wt-next.adminToken', 'test-admin-tok')
  vi.mocked(ep.getDevices).mockResolvedValue({
    devices: [{ deviceId: 'dev-offline-1', robotId: 'r1', deviceName: '离线', status: 'active', online: false } as never],
    count: 1,
  })
})

afterEach(() => {
  vi.restoreAllMocks()
})

// ---- 纯函数单测:批次建批校验 / 行可编辑性 / 乐观锁判定 ----

describe('Batches 纯函数校验与乐观锁判定', () => {
  const row = (patch: Partial<DraftRowForm> = {}): DraftRowForm => ({
    id: 'id-1',
    childKey: 'row-1',
    target: 'dev-1',
    type: 513,
    paramsText: '{}',
    approvalId: '',
    dryRun: false,
    ...patch,
  })

  it('合法草稿通过校验,并透传 fallbackTarget / approvalId / dryRun', () => {
    const res = validateBatchDraft('巡检批次', [row({ target: '', approvalId: 'app-1', dryRun: true })], 'dev-fallback')
    expect(res.errors).toEqual([])
    expect(res.payloadRows).toEqual([
      { childKey: 'row-1', target: 'dev-fallback', type: 513, params: {}, approvalId: 'app-1', dryRun: true },
    ])
  })

  it('拒绝空行/超 100 行/超长 note/重复 childKey/非法 childKey/缺 target/非法 JSON 参数', () => {
    expect(validateBatchDraft('x'.repeat(MAX_BATCH_NOTE + 1), [row()], '').errors[0]).toMatch(/128/)
    expect(validateBatchDraft('', [], '').errors[0]).toMatch(/1\.\.100/)
    const tooMany = Array.from({ length: MAX_BATCH_ROWS + 1 }, (_, i) => row({ id: `id-${i}`, childKey: `r-${i}` }))
    expect(validateBatchDraft('', tooMany, '').errors[0]).toMatch(/1\.\.100/)

    const dup = validateBatchDraft('', [row({ id: '1', childKey: 'k1' }), row({ id: '2', childKey: 'k1' })], '')
    expect(dup.errors.some((e) => /重复行键/.test(e))).toBe(true)

    const badKey = validateBatchDraft('', [row({ childKey: 'bad|key' }), row({ id: '2', childKey: 'has space' })], '')
    expect(badKey.errors).toHaveLength(2)

    expect(validateBatchDraft('', [row({ target: '' })], '').errors[0]).toMatch(/目标设备/)
    expect(validateBatchDraft('', [row({ paramsText: 'not-json' })], '').errors[0]).toMatch(/合法 JSON/)
    expect(validateBatchDraft('', [row({ paramsText: '[]' })], '').errors[0]).toMatch(/JSON 对象/)
    expect(validateBatchDraft('', [row({ paramsText: 'null' })], '').errors[0]).toMatch(/JSON 对象/)
  })

  it('isBatchRowEditable:仅未关闭批次的 unsubmitted/rejected 且无 commandId 行可改', () => {
    expect(isBatchRowEditable('open', { childKey: 'r1', target: 'd', type: 513, state: 'unsubmitted' })).toBe(true)
    expect(isBatchRowEditable('open', { childKey: 'r1', target: 'd', type: 513, state: 'rejected' })).toBe(true)
    expect(isBatchRowEditable('open', { childKey: 'r1', target: 'd', type: 513, state: 'queued', commandId: 'c1' })).toBe(false)
    expect(isBatchRowEditable('open', { childKey: 'r1', target: 'd', type: 513, state: 'awaiting_approval' })).toBe(false)
    expect(isBatchRowEditable('closed', { childKey: 'r1', target: 'd', type: 513, state: 'unsubmitted' })).toBe(false)
  })

  it('isBatchLockConflict:识别 409 REVISION_CONFLICT 与 412', () => {
    expect(isBatchLockConflict({ status: 409, code: 'REVISION_CONFLICT' })).toBe(true)
    expect(isBatchLockConflict({ status: 412, code: 'HTTP_412' })).toBe(true)
    expect(isBatchLockConflict({ status: 400, code: 'INVALID_BODY' })).toBe(false)
    expect(isBatchLockConflict(new Error('network'))).toBe(false)
  })
})

// ---- 纯函数单测:Cron 部分更新 / 乐观锁 / 幂等键 ----

describe('Cron 纯函数部分更新与对账辅助', () => {
  const baseJob = {
    jobId: 'job-1',
    name: '晨检',
    target: 'dev-1',
    type: 513,
    cronExpr: '0 9 * * 1-5',
    timezone: 'Asia/Shanghai',
    approvalId: '',
    enabled: true,
    nextFireMs: 1764800000000,
  }

  it('未改任何字段时 changedCount=0;仅改 timezone 时请求体只含 timezone + expectedNextFireMs 且不含 riskClass', () => {
    const noop = buildCronUpdatePatch(baseJob, {
      name: '晨检',
      target: 'dev-1',
      type: 513,
      cronExpr: '0 9 * * 1-5',
      timezone: 'Asia/Shanghai',
      approvalId: '',
      paramsText: '',
    })
    expect(noop.changedCount).toBe(0)
    expect(noop.body).toBeUndefined()

    const tzOnly = buildCronUpdatePatch(baseJob, {
      name: '晨检',
      target: 'dev-1',
      type: 513,
      cronExpr: '0 9 * * 1-5',
      timezone: 'UTC',
      approvalId: '',
      paramsText: '',
    })
    expect(tzOnly.error).toBeUndefined()
    expect(tzOnly.changedCount).toBe(1)
    expect(tzOnly.body).toEqual({ timezone: 'UTC', expectedNextFireMs: 1764800000000 })
    expect('riskClass' in (tzOnly.body ?? {})).toBe(false)
  })

  it('拒绝 Local 时区、空名称、非法覆盖参数 JSON', () => {
    expect(
      buildCronUpdatePatch(baseJob, {
        name: '晨检',
        target: 'dev-1',
        type: 513,
        cronExpr: '0 9 * * 1-5',
        timezone: 'Local',
        approvalId: '',
        paramsText: '',
      }).error,
    ).toMatch(/Local/)

    expect(
      buildCronUpdatePatch(baseJob, {
        name: '晨检',
        target: 'dev-1',
        type: 513,
        cronExpr: '0 9 * * 1-5',
        timezone: 'Asia/Shanghai',
        approvalId: '',
        paramsText: '[1,2]',
      }).error,
    ).toMatch(/JSON 对象/)
  })

  it('isCronLockConflict / formatCronCreationKey / formatWindowDuration', () => {
    expect(isCronLockConflict({ status: 409, code: 'CRON_JOB_CONFLICT' })).toBe(true)
    expect(isCronLockConflict({ status: 412 })).toBe(true)
    expect(isCronLockConflict({ status: 400, code: 'INVALID_TIMEZONE' })).toBe(false)
    expect(formatCronCreationKey(1764720000000, 'a'.repeat(32))).toBe('cc1.1764720000000.' + 'a'.repeat(32))
    expect(formatCronCreationKey(1764720000000)).toMatch(/^cc1\.1764720000000\.[0-9a-f]{32}$/)
    expect(formatWindowDuration(86400000)).toBe('24 小时')
  })
})

// ---- 组件交互单测:Batches ----

describe('Batches 视图:建批 → 详情 → 编辑行/乐观锁冲突 → 删除行', () => {
  it('建批提交后打开详情抽屉并展示 draftRevision 与行清单', async () => {
    vi.mocked(ep.getBatches)
      .mockResolvedValueOnce({ batches: [], count: 0 })
      .mockResolvedValue({
        batches: [{ batchId: 'b-new-1', note: '双行批次', status: 'open', rowCount: 2, createdAtMs: 1764720000000 }],
        count: 1,
      })
    vi.mocked(ep.createBatch).mockResolvedValueOnce({ batchId: 'b-new-1', status: 'open', rowCount: 2 })
    vi.mocked(ep.getBatch).mockResolvedValueOnce({
      batchId: 'b-new-1',
      note: '双行批次',
      status: 'open',
      rowCount: 2,
      draftRevision: '1122334455667788',
      summary: { unsubmitted: 2, queued: 0, succeeded: 0, failed: 0, unknown: 0, awaitingApproval: 0, inFlight: 0 },
      rows: [
        { childKey: 'row-1', target: 'dev-offline-1', type: 513, state: 'unsubmitted', params: {} },
        { childKey: 'row-2', target: 'dev-offline-1', type: 513, state: 'unsubmitted', params: {} },
      ],
    })

    wrap(<Batches />)
    await waitFor(() => expect(ep.getBatches).toHaveBeenCalledTimes(1))

    fireEvent.change(screen.getByTestId('batch-create-note'), { target: { value: '双行批次' } })
    fireEvent.click(screen.getByTestId('batch-draft-add'))
    fireEvent.change(screen.getByTestId('batch-draft-target-0'), { target: { value: 'dev-offline-1' } })
    fireEvent.change(screen.getByTestId('batch-draft-target-1'), { target: { value: 'dev-offline-1' } })
    fireEvent.click(screen.getByTestId('batch-create-submit'))

    await waitFor(() => expect(ep.createBatch).toHaveBeenCalledTimes(1))
    expect(ep.createBatch).toHaveBeenCalledWith({
      note: '双行批次',
      rows: [
        { childKey: 'row-1', target: 'dev-offline-1', type: 513, params: {} },
        { childKey: 'row-2', target: 'dev-offline-1', type: 513, params: {} },
      ],
    })

    await waitFor(() => expect(screen.getByTestId('batch-draft-revision').textContent).toContain('1122334455667788'))
    expect(screen.getByTestId('batch-row-row-1')).toBeTruthy()
    expect(screen.getByTestId('batch-row-row-2')).toBeTruthy()
  })

  it('行编辑遇 409 REVISION_CONFLICT / 412 提示「已被他人修改，请刷新」并保留本地编辑,点击刷新后读回最新指纹', async () => {
    vi.mocked(ep.getBatches).mockResolvedValue({
      batches: [{ batchId: 'b-lock', note: '锁测试', status: 'open', rowCount: 2, createdAtMs: 1764720000000 }],
      count: 1,
    })
    vi.mocked(ep.getBatch)
      .mockResolvedValueOnce({
        batchId: 'b-lock',
        note: '锁测试',
        status: 'open',
        rowCount: 2,
        draftRevision: 'aaaa000011112222',
        summary: { unsubmitted: 1, queued: 1 },
        rows: [
          { childKey: 'r1', target: 'dev-1', type: 513, state: 'unsubmitted', params: { k: 'old' } },
          { childKey: 'r2', target: 'dev-1', type: 513, state: 'queued', commandId: 'cmd-already' },
        ],
      })
      .mockResolvedValueOnce({
        batchId: 'b-lock',
        note: '锁测试',
        status: 'open',
        rowCount: 2,
        draftRevision: 'bbbb999988887777',
        summary: { unsubmitted: 1, queued: 1 },
        rows: [
          { childKey: 'r1', target: 'dev-other', type: 513, state: 'unsubmitted', params: { k: 'other' } },
          { childKey: 'r2', target: 'dev-1', type: 513, state: 'queued', commandId: 'cmd-already' },
        ],
      })
    vi.mocked(ep.updateBatchRow).mockRejectedValueOnce(
      Object.assign(new Error('批次草稿已被其他操作变更'), {
        status: 409,
        code: 'REVISION_CONFLICT',
        body: { draftRevision: 'bbbb999988887777' },
      }),
    )

    wrap(<Batches />)
    await waitFor(() => expect(screen.getByTestId('batch-detail-btn-b-lock')).toBeTruthy())
    fireEvent.click(screen.getByTestId('batch-detail-btn-b-lock'))

    await waitFor(() => expect(screen.getByTestId('batch-row-edit-r1')).toBeTruthy())
    // 已受理行 r2 不提供编辑/删除按钮
    expect(screen.queryByTestId('batch-row-edit-r2')).toBeNull()
    expect(screen.queryByTestId('batch-row-delete-r2')).toBeNull()

    fireEvent.click(screen.getByTestId('batch-row-edit-r1'))
    fireEvent.change(screen.getByTestId('batch-edit-target'), { target: { value: 'dev-mine' } })
    fireEvent.click(screen.getByTestId('batch-row-save'))

    await waitFor(() => expect(screen.getByTestId('batch-conflict-notice')).toBeTruthy())
    expect(screen.getByTestId('batch-conflict-notice').textContent).toContain('已被他人修改，请刷新')
    // 本地编辑保留,不静默覆盖
    expect((screen.getByTestId('batch-edit-target') as HTMLInputElement).value).toBe('dev-mine')
    expect(ep.updateBatchRow).toHaveBeenCalledWith(
      'b-lock',
      'r1',
      expect.objectContaining({ target: 'dev-mine', type: 513 }),
      'aaaa000011112222',
      'test-admin-tok',
    )

    fireEvent.click(screen.getByTestId('batch-conflict-refresh'))
    await waitFor(() => expect(screen.getByTestId('batch-draft-revision').textContent).toContain('bbbb999988887777'))
    expect(screen.queryByTestId('batch-conflict-notice')).toBeNull()
  })

  it('删除未提交草稿行携 draftRevision,成功后读回详情', async () => {
    vi.spyOn(window, 'confirm').mockReturnValue(true)
    vi.mocked(ep.getBatches).mockResolvedValue({
      batches: [{ batchId: 'b-del', note: '删行测试', status: 'open', rowCount: 1, createdAtMs: 1764720000000 }],
      count: 1,
    })
    vi.mocked(ep.getBatch)
      .mockResolvedValueOnce({
        batchId: 'b-del',
        note: '删行测试',
        status: 'open',
        rowCount: 1,
        draftRevision: '1234567890abcdef',
        summary: { unsubmitted: 1 },
        rows: [{ childKey: 'r-del', target: 'dev-1', type: 513, state: 'unsubmitted' }],
      })
      .mockResolvedValueOnce({
        batchId: 'b-del',
        note: '删行测试',
        status: 'open',
        rowCount: 0,
        draftRevision: 'fedcba0987654321',
        summary: { unsubmitted: 0 },
        rows: [],
      })
    vi.mocked(ep.deleteBatchRow).mockResolvedValueOnce({ state: 'deleted', rowCount: 0 })

    wrap(<Batches />)
    await waitFor(() => expect(screen.getByTestId('batch-detail-btn-b-del')).toBeTruthy())
    fireEvent.click(screen.getByTestId('batch-detail-btn-b-del'))
    await waitFor(() => expect(screen.getByTestId('batch-row-delete-r-del')).toBeTruthy())

    fireEvent.click(screen.getByTestId('batch-row-delete-r-del'))
    await waitFor(() => expect(ep.deleteBatchRow).toHaveBeenCalledWith('b-del', 'r-del', '1234567890abcdef', 'test-admin-tok'))
    await waitFor(() => expect(screen.getByTestId('batch-draft-revision').textContent).toContain('fedcba0987654321'))
  })
})

// ---- 组件交互单测:Cron 编辑乐观锁 + 创建回执对账 ----

describe('Cron 视图:任务编辑乐观锁与创建回执对账', () => {
  const sampleJob = {
    jobId: 'job-e1',
    name: '巡检任务',
    target: 'dev-offline-1',
    type: 513,
    cronExpr: '0 9 * * 1-5',
    timezone: 'Asia/Shanghai',
    riskClass: 'L0',
    enabled: true,
    nextFireMs: 1764810000000,
    nextFireLocal: '2025-12-04T09:00:00+08:00',
  }

  it('编辑任务发部分更新 + expectedNextFireMs;409 冲突提示「已被他人修改，请刷新」并保留编辑,刷新后加载新版本', async () => {
    vi.mocked(ep.getCronJobs)
      .mockResolvedValueOnce({ jobs: [sampleJob], count: 1 })
      .mockResolvedValue({
        jobs: [{ ...sampleJob, cronExpr: '30 10 * * 1-5', timezone: 'UTC', nextFireMs: 1764820000000 }],
        count: 1,
      })
    vi.mocked(ep.getCronCreation).mockResolvedValueOnce({
      protocolVersion: 1,
      serverTimeMs: 1764720000000,
      windowMs: 86400000,
    })
    vi.mocked(ep.updateCronJob).mockRejectedValueOnce(
      Object.assign(new Error('任务行已被并发修改'), { status: 409, code: 'CRON_JOB_CONFLICT' }),
    )

    wrap(<Cron />)
    await waitFor(() => expect(screen.getByTestId('cron-edit-btn-job-e1')).toBeTruthy())
    fireEvent.click(screen.getByTestId('cron-edit-btn-job-e1'))

    fireEvent.change(screen.getByTestId('cron-edit-tz'), { target: { value: 'Asia/Tokyo' } })
    fireEvent.click(screen.getByTestId('cron-edit-save'))

    await waitFor(() => expect(screen.getByTestId('cron-edit-conflict')).toBeTruthy())
    expect(screen.getByTestId('cron-edit-conflict').textContent).toContain('已被他人修改，请刷新')
    expect((screen.getByTestId('cron-edit-tz') as HTMLInputElement).value).toBe('Asia/Tokyo')
    expect(ep.updateCronJob).toHaveBeenCalledWith('job-e1', {
      timezone: 'Asia/Tokyo',
      expectedNextFireMs: 1764810000000,
    })

    fireEvent.click(screen.getByTestId('cron-edit-conflict-refresh'))
    await waitFor(() => expect((screen.getByTestId('cron-edit-tz') as HTMLInputElement).value).toBe('UTC'))
    expect((screen.getByTestId('cron-edit-expr') as HTMLInputElement).value).toBe('30 10 * * 1-5')
    expect(screen.queryByTestId('cron-edit-conflict')).toBeNull()
  })

  it('创建对账面板:展示 capabilities 时间窗,按 idempotencyKey 对账成功与 404 未决均如实呈现', async () => {
    const keyOk = 'cc1.1764720000000.' + 'a'.repeat(32)
    const keyMissing = 'cc1.1764720000000.' + 'b'.repeat(32)
    vi.mocked(ep.getCronJobs).mockResolvedValue({ jobs: [], count: 0 })
    vi.mocked(ep.getCronCreation)
      .mockResolvedValueOnce({ protocolVersion: 1, serverTimeMs: 1764720000000, windowMs: 86400000 })
      .mockResolvedValueOnce({
        creation: {
          idempotencyKey: keyOk,
          jobId: 'job-rec-1',
          createdAtMs: 1764720001000,
          expiresAtMs: 1764806400000,
          replayed: true,
          expired: false,
        },
        current: {
          state: 'enabled',
          job: { jobId: 'job-rec-1', name: '对账任务', target: 'dev-1', cronExpr: '0 9 * * *', timezone: 'UTC', enabled: true },
        },
        serverTimeMs: 1764720005000,
      })
      .mockRejectedValueOnce(
        Object.assign(new Error('未找到当前凭据可确认的创建回执；结果仍未知，不能据此重新创建'), {
          status: 404,
          code: 'CRON_CREATION_UNRESOLVED',
        }),
      )

    wrap(<Cron />)
    await waitFor(() => expect(screen.getByTestId('cron-creation-capabilities').textContent).toContain('24 小时'))

    fireEvent.change(screen.getByTestId('cron-reconcile-key'), { target: { value: keyOk } })
    fireEvent.click(screen.getByTestId('cron-reconcile-btn'))
    await waitFor(() => expect(screen.getByTestId('cron-reconcile-result').textContent).toContain('job-rec-1'))
    expect(screen.getByTestId('cron-reconcile-result').textContent).toContain('启用中')

    fireEvent.change(screen.getByTestId('cron-reconcile-key'), { target: { value: keyMissing } })
    fireEvent.click(screen.getByTestId('cron-reconcile-btn'))
    await waitFor(() => expect(screen.getByTestId('cron-reconcile-error').textContent).toContain('CRON_CREATION_UNRESOLVED'))
  })
})
