// getCommandDetail 归约单测:拍平服务端嵌套响应 {command, events, results},并从 results 里最近一条
// exec_result 推导 errorCode / lastError。2026-11-26 无头 E2E 发现的「详情抽屉字段全 —、E15 面板永不出现」
// 就是这个归约缺失导致的。api() 在模块边界打桩,零网络。
import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('./client', () => ({
  api: vi.fn(),
  apiText: vi.fn(),
}))

import { api } from './client'
import {
  createBatch,
  deleteBatchRow,
  getCommandDetail,
  getCronCreation,
  getFileDomains,
  putFileDomains,
  updateBatchRow,
} from './endpoints'

const apiMock = vi.mocked(api)

beforeEach(() => {
  apiMock.mockReset()
})

describe('SR-11 外链域名白名单端点:请求形状(契约 = file_domains.go)', () => {
  it('getFileDomains:GET /settings/file-domains,无选项(默认 GET、无 body)', async () => {
    apiMock.mockResolvedValueOnce({ domains: [{ domain: 'a.com', addedBy: 'admin', addedAtMs: 1 }], count: 1 })
    await expect(getFileDomains()).resolves.toMatchObject({ count: 1 })
    expect(apiMock).toHaveBeenCalledWith('/api/v1/admin/settings/file-domains')
  })

  it('putFileDomains:PUT /settings/file-domains,体恰为 {domains:[…]}(服务端 DisallowUnknownFields;空数组 = 清空)', async () => {
    apiMock.mockResolvedValueOnce({ domains: [], count: 0, changed: true, added: [], removed: ['a.com'] })
    const r = await putFileDomains(['a.com', 'b.net'])
    expect(apiMock).toHaveBeenCalledWith('/api/v1/admin/settings/file-domains', {
      method: 'PUT',
      body: { domains: ['a.com', 'b.net'] },
    })
    expect(r).toMatchObject({ changed: true, removed: ['a.com'] })
    await putFileDomains([])
    expect(apiMock).toHaveBeenLastCalledWith('/api/v1/admin/settings/file-domains', { method: 'PUT', body: { domains: [] } })
  })

  it('服务端 400 INVALID_FILE_DOMAIN 原样抛出(ApiError 不被吞),界面据此提示', async () => {
    apiMock.mockRejectedValueOnce(new Error('第 1 项 "https://x" 非法:须为小写域名'))
    await expect(putFileDomains(['https://x'])).rejects.toThrow(/非法/)
  })
})

describe('getCommandDetail:嵌套响应拍平', () => {
  it('{command:{…}, events, results} → 顶层即指令字段,events/results 保留,commandId 取内层', async () => {
    apiMock.mockResolvedValue({
      command: { commandId: 'c-1', state: 'succeeded', type: 203, target: 'dev-1' },
      events: [{ edge: 'E03', toState: 'succeeded' }],
      results: [],
    })
    const d = await getCommandDetail('c-1')
    expect(d).toMatchObject({ commandId: 'c-1', state: 'succeeded', type: 203, target: 'dev-1' })
    expect(d.events).toEqual([{ edge: 'E03', toState: 'succeeded' }])
    expect(d.results).toEqual([])
    expect(apiMock).toHaveBeenCalledWith('/api/v1/admin/commands/c-1')
  })

  it('已是扁平的响应同样成立(对扁平形态不破坏)', async () => {
    apiMock.mockResolvedValue({ commandId: 'c-2', state: 'queued', events: [{ edge: 'E01' }] })
    const d = await getCommandDetail('c-2')
    expect(d).toMatchObject({ commandId: 'c-2', state: 'queued' })
    expect(d.events).toEqual([{ edge: 'E01' }])
  })

  it('内层缺 commandId 时用 URL 上的 id 回填;内层给了空串也回填', async () => {
    apiMock.mockResolvedValueOnce({ command: { state: 'queued' } })
    expect((await getCommandDetail('url-id')).commandId).toBe('url-id')

    apiMock.mockResolvedValueOnce({ command: { commandId: '' } })
    expect((await getCommandDetail('url-id-2')).commandId).toBe('url-id-2')
  })

  it('非对象响应(null / 数组 / 字符串)原样透传,不抛', async () => {
    apiMock.mockResolvedValueOnce(null)
    expect(await getCommandDetail('x')).toBeNull()
    apiMock.mockResolvedValueOnce([1, 2])
    expect(await getCommandDetail('x')).toEqual([1, 2])
    apiMock.mockResolvedValueOnce('str')
    expect(await getCommandDetail('x')).toBe('str')
  })

  it('command 是数组时不当内层用(退回 raw)', async () => {
    apiMock.mockResolvedValue({ command: ['not', 'an', 'object'], state: 'running' })
    const d = await getCommandDetail('c-3')
    expect(d.state).toBe('running')
    expect(d.commandId).toBe('c-3')
  })

  it('events/results 在顶层而非内层时也能取到', async () => {
    apiMock.mockResolvedValue({
      command: { commandId: 'c-4' },
      events: [{ edge: 'E02' }],
      results: [{ kind: 'exec_result', payload: { errorCode: 7 } }],
    })
    const d = await getCommandDetail('c-4')
    expect(d.events).toEqual([{ edge: 'E02' }])
    expect(d.errorCode).toBe(7)
  })
})

describe('getCommandDetail:errorCode / lastError 由 results 推导', () => {
  it('取「最近一条」携带 errorCode 的 exec_result:后覆盖前', async () => {
    apiMock.mockResolvedValue({
      command: { commandId: 'c' },
      results: [
        { kind: 'exec_result', payload: { errorCode: 5 } },
        { kind: 'exec_result', payload: { errorCode: 9 } },
      ],
    })
    expect((await getCommandDetail('c')).errorCode).toBe(9)
  })

  it('errorCode 0 显式表示成功 → null(不保留之前的非零码)', async () => {
    apiMock.mockResolvedValue({
      command: { commandId: 'c' },
      results: [
        { kind: 'exec_result', payload: { errorCode: 5 } },
        { kind: 'exec_result', payload: { errorCode: 0 } },
      ],
    })
    expect((await getCommandDetail('c')).errorCode).toBeNull()
  })

  it('不携带 errorCode 的 exec_result 与非 exec_result 行不改变已得值', async () => {
    apiMock.mockResolvedValue({
      command: { commandId: 'c' },
      results: [
        { kind: 'exec_result', payload: { errorCode: 11 } },
        { kind: 'exec_result', payload: { foo: 1 } },
        { kind: 'query_result', payload: { errorCode: 99 } },
      ],
    })
    expect((await getCommandDetail('c')).errorCode).toBe(11)
  })

  it('无任何携带码的行:errorCode 为 undefined(与列表口径同源:未推导)', async () => {
    apiMock.mockResolvedValue({ command: { commandId: 'c' }, results: [{ kind: 'query_result' }] })
    expect((await getCommandDetail('c')).errorCode).toBeUndefined()
  })

  it('字符串数字码被 Number() 归一;非数字码(NaN)→ null', async () => {
    apiMock.mockResolvedValueOnce({ command: {}, results: [{ kind: 'exec_result', payload: { errorCode: '42' } }] })
    expect((await getCommandDetail('c')).errorCode).toBe(42)
    apiMock.mockResolvedValueOnce({ command: {}, results: [{ kind: 'exec_result', payload: { errorCode: 'abc' } }] })
    expect((await getCommandDetail('c')).errorCode).toBeNull()
  })

  it('lastError 取最后一条非空字符串;空串不覆盖', async () => {
    apiMock.mockResolvedValue({
      command: { commandId: 'c' },
      results: [
        { kind: 'exec_result', lastError: 'first' },
        { kind: 'exec_result', lastError: '' },
        { kind: 'exec_result', lastError: 'second' },
        { kind: 'exec_result', lastError: '' },
      ],
    })
    expect((await getCommandDetail('c')).lastError).toBe('second')
  })

  it('results 含 null 行不崩', async () => {
    apiMock.mockResolvedValue({ command: { commandId: 'c' }, results: [null, { kind: 'exec_result', payload: { errorCode: 3 } }] })
    expect((await getCommandDetail('c')).errorCode).toBe(3)
  })
})

describe('批次建批 / 草稿行编辑删行 / 定时任务创建对账端点(契约 = batches_admin.go & cron_creation.go)', () => {
  it('createBatch:POST /batches,体为 {note, rows}', async () => {
    apiMock.mockResolvedValueOnce({ batchId: 'b-1', status: 'open', rowCount: 1 })
    const body = { note: '演练批次', rows: [{ childKey: 'r1', target: 'dev-1', type: 513, params: {} }] }
    await expect(createBatch(body)).resolves.toMatchObject({ batchId: 'b-1', status: 'open' })
    expect(apiMock).toHaveBeenCalledWith('/api/v1/admin/batches', { method: 'POST', body })
  })

  it('updateBatchRow:无 draftRevision 时走 api PUT;有 draftRevision 时携 If-Match 与 Bearer', async () => {
    apiMock.mockResolvedValueOnce({ batchId: 'b-1', childKey: 'r1', state: 'unsubmitted' })
    const rowBody = { target: 'dev-1', type: 513, params: { a: 1 }, dryRun: true }
    await updateBatchRow('b-1', 'r1', rowBody)
    expect(apiMock).toHaveBeenCalledWith('/api/v1/admin/batches/b-1/rows/r1', {
      method: 'PUT',
      body: rowBody,
      bearer: undefined,
    })

    const fetchMock = vi.fn().mockResolvedValueOnce(
      new Response(JSON.stringify({ batchId: 'b-1', childKey: 'r1', state: 'unsubmitted' }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    )
    vi.stubGlobal('fetch', fetchMock)
    try {
      const res = await updateBatchRow('b-1', 'r1', rowBody, '0123456789abcdef', 'adm-tok')
      expect(res).toMatchObject({ state: 'unsubmitted' })
      const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit]
      expect(url).toBe('/api/v1/admin/batches/b-1/rows/r1')
      expect(init.method).toBe('PUT')
      expect(init.body).toBe(JSON.stringify(rowBody))
      expect(init.headers).toMatchObject({
        Accept: 'application/json',
        'Content-Type': 'application/json',
        'If-Match': '0123456789abcdef',
        Authorization: 'Bearer adm-tok',
      })
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('updateBatchRow:服务端返回 409 REVISION_CONFLICT 时抛出带 status/code/body 的错误', async () => {
    const conflictBody = {
      error: 'REVISION_CONFLICT',
      message: '批次草稿已被其他操作变更',
      batchId: 'b-1',
      draftRevision: 'fedcba9876543210',
    }
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValueOnce(
        new Response(JSON.stringify(conflictBody), {
          status: 409,
          headers: { 'Content-Type': 'application/json' },
        }),
      ),
    )
    try {
      await expect(
        updateBatchRow('b-1', 'r1', { target: 'dev-1', type: 513, params: {} }, '0123456789abcdef', 'adm-tok'),
      ).rejects.toMatchObject({
        status: 409,
        code: 'REVISION_CONFLICT',
        message: '批次草稿已被其他操作变更',
        body: conflictBody,
      })
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('deleteBatchRow:无 draftRevision 走 api DELETE;有 draftRevision 携 If-Match 且无 Content-Type', async () => {
    apiMock.mockResolvedValueOnce({ batchId: 'b-1', childKey: 'r1', state: 'deleted' })
    await deleteBatchRow('b-1', 'r1')
    expect(apiMock).toHaveBeenCalledWith('/api/v1/admin/batches/b-1/rows/r1', {
      method: 'DELETE',
      body: undefined,
      bearer: undefined,
    })

    const fetchMock = vi.fn().mockResolvedValueOnce(
      new Response(JSON.stringify({ batchId: 'b-1', childKey: 'r1', state: 'deleted', rowCount: 0, draftRevision: 'aaaa000011112222' }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    )
    vi.stubGlobal('fetch', fetchMock)
    try {
      const res = await deleteBatchRow('b-1', 'r1', '0123456789abcdef', 'adm-tok')
      expect(res).toMatchObject({ state: 'deleted', rowCount: 0 })
      const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit]
      expect(url).toBe('/api/v1/admin/batches/b-1/rows/r1')
      expect(init.method).toBe('DELETE')
      expect(init.body).toBeUndefined()
      const h = init.headers as Record<string, string>
      expect(h['If-Match']).toBe('0123456789abcdef')
      expect(h['Authorization']).toBe('Bearer adm-tok')
      expect(h['Content-Type']).toBeUndefined()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('getCronCreation:支持 ?capabilities=1 与 ?idempotencyKey= 两种查询', async () => {
    apiMock.mockResolvedValueOnce({ protocolVersion: 1, serverTimeMs: 1764720000000, windowMs: 86400000 })
    await expect(getCronCreation({ capabilities: 1 })).resolves.toMatchObject({ protocolVersion: 1, windowMs: 86400000 })
    expect(apiMock).toHaveBeenCalledWith('/api/v1/admin/cron-jobs/creation', { query: { capabilities: 1 } })

    const key = 'cc1.1764720000000.' + 'a'.repeat(32)
    apiMock.mockResolvedValueOnce({ creation: { idempotencyKey: key, jobId: 'j-1' }, current: { state: 'enabled' } })
    await expect(getCronCreation({ idempotencyKey: key })).resolves.toMatchObject({ current: { state: 'enabled' } })
    expect(apiMock).toHaveBeenLastCalledWith('/api/v1/admin/cron-jobs/creation', { query: { idempotencyKey: key } })
  })
})
