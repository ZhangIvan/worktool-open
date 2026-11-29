// loadCatalog 单例缓存单测:cache / inflight 是模块级变量,每个用例都要拿一份全新的模块实例
// (vi.resetModules + 动态 import),否则首个用例的成功结果会让后面的用例「看起来通过」。
// api() 在模块边界打桩。失败后能否重试一节如实钉现状:inflight 失败后未清空 → 页面生命周期内永不重试,
// 疑似缺陷,本批不改实现。
import { act, renderHook } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { apiMock } = vi.hoisted(() => ({ apiMock: vi.fn() }))
vi.mock('../api/client', () => ({ api: apiMock, apiText: vi.fn() }))

type CatalogModule = typeof import('./catalog')

async function fresh(): Promise<CatalogModule> {
  vi.resetModules()
  return import('./catalog')
}

const RAW = {
  commands: [
    { type: 203, name: '发送文本消息' },
    { type: '201', name: '字符串编号指令' },
    { type: 301, name: '重复编号-旧' },
    { type: 301, name: '重复编号-新' },
  ],
  statusLegend: { queued: '已入队（待会话投递）' },
}

function deferred<T>() {
  let resolve!: (v: T) => void
  const promise = new Promise<T>((res) => {
    resolve = res
  })
  return { promise, resolve }
}

beforeEach(() => {
  apiMock.mockReset()
})

describe('loadCatalog:单例缓存与 in-flight 去重', () => {
  it('首次调用请求 /api/v1/admin/catalog,并归约为 commands / byType(Number 键,同编号后者覆盖)/ 图例', async () => {
    apiMock.mockResolvedValue(RAW)
    const { loadCatalog } = await fresh()
    const cat = await loadCatalog()
    expect(apiMock).toHaveBeenCalledTimes(1)
    expect(apiMock).toHaveBeenCalledWith('/api/v1/admin/catalog')
    expect(cat.commands).toEqual(RAW.commands)
    expect([...cat.byType.keys()]).toEqual([203, 201, 301])
    expect(cat.byType.get(201)?.name).toBe('字符串编号指令')
    expect(cat.byType.get(301)?.name).toBe('重复编号-新')
    expect(cat.statusLegend).toEqual({ queued: '已入队（待会话投递）' })
    expect(cat.riskLegend).toEqual({})
  })

  it('服务端未给 commands / 图例:归约为空数组与空对象(不是 undefined)', async () => {
    apiMock.mockResolvedValue({})
    const { loadCatalog } = await fresh()
    const cat = await loadCatalog()
    expect(cat.commands).toEqual([])
    expect(cat.statusLegend).toEqual({})
    expect(cat.riskLegend).toEqual({})
  })

  it('二次调用不再发请求,且解析到同一个对象引用', async () => {
    apiMock.mockResolvedValue(RAW)
    const { loadCatalog } = await fresh()
    const a = await loadCatalog()
    const b = await loadCatalog()
    expect(apiMock).toHaveBeenCalledTimes(1)
    expect(b).toBe(a)
  })

  it('并发:首个请求未返回前的多次调用共用同一 in-flight 请求(只发一次),全部解析到同一对象', async () => {
    const d = deferred<typeof RAW>()
    apiMock.mockReturnValue(d.promise)
    const { loadCatalog } = await fresh()
    const p1 = loadCatalog()
    const p2 = loadCatalog()
    const p3 = loadCatalog()
    expect(apiMock).toHaveBeenCalledTimes(1)
    d.resolve(RAW)
    const [a, b, c] = await Promise.all([p1, p2, p3])
    expect(b).toBe(a)
    expect(c).toBe(a)
    expect(apiMock).toHaveBeenCalledTimes(1)
  })

  it('响应为空正文(api() 解析为 undefined):归约时 raw.commands 抛 TypeError,loadCatalog 以 TypeError 拒绝(如实钉现状)', async () => {
    apiMock.mockResolvedValue(undefined)
    const { loadCatalog } = await fresh()
    await expect(loadCatalog()).rejects.toBeInstanceOf(TypeError)
  })
})

describe('loadCatalog:失败后的重试(如实钉现状,疑似缺陷未改)', () => {
  it('请求失败:共用 in-flight 的所有调用方都收到同一个错误', async () => {
    apiMock.mockRejectedValue(new Error('network down'))
    const { loadCatalog } = await fresh()
    const p1 = loadCatalog().then(
      () => 'ok',
      (e: unknown) => e,
    )
    const p2 = loadCatalog().then(
      () => 'ok',
      (e: unknown) => e,
    )
    const [e1, e2] = await Promise.all([p1, p2])
    expect(e1).toBeInstanceOf(Error)
    expect((e1 as Error).message).toBe('network down')
    expect(e2).toBe(e1)
    expect(apiMock).toHaveBeenCalledTimes(1)
  })

  it('失败后再调用:不再发请求,直接沿着已失败的 in-flight 拒绝 —— inflight 失败后未清空,页面生命周期内永不重试', async () => {
    apiMock.mockRejectedValueOnce(new Error('network down'))
    const { loadCatalog } = await fresh()
    await expect(
      loadCatalog().then(
        () => 'ok',
        (e: unknown) => e,
      ),
    ).resolves.toBeInstanceOf(Error)

    // 即便此刻服务端已恢复(api 必定成功),第二次调用也救不回来:根本不会再请求
    apiMock.mockResolvedValue(RAW)
    await expect(
      loadCatalog().then(
        () => 'ok',
        (e: unknown) => e,
      ),
    ).resolves.toMatchObject({ message: 'network down' })
    expect(apiMock).toHaveBeenCalledTimes(1)
  })
})

describe('useCatalog:组件钩子', () => {
  it('目录未就绪:首帧返回 null,加载完成后落位为缓存对象', async () => {
    const d = deferred<typeof RAW>()
    apiMock.mockReturnValue(d.promise)
    const { useCatalog } = await fresh()
    const { result } = renderHook(() => useCatalog())
    expect(result.current).toBeNull()
    expect(apiMock).toHaveBeenCalledTimes(1)
    await act(async () => {
      d.resolve(RAW)
    })
    expect(result.current?.commands).toHaveLength(4)
    expect(result.current?.statusLegend.queued).toBe('已入队（待会话投递）')
  })

  it('加载失败:落位为 null(视图各自降级),不抛', async () => {
    apiMock.mockRejectedValue(new Error('boom'))
    const { useCatalog } = await fresh()
    const { result } = renderHook(() => useCatalog())
    await act(async () => {
      await Promise.resolve()
      await Promise.resolve()
    })
    expect(result.current).toBeNull()
  })

  it('缓存已就绪:直接返回缓存,不再发请求', async () => {
    apiMock.mockResolvedValue(RAW)
    const { loadCatalog, useCatalog } = await fresh()
    const cat = await loadCatalog()
    const { result } = renderHook(() => useCatalog())
    expect(result.current).toBe(cat)
    expect(apiMock).toHaveBeenCalledTimes(1)
  })
})
