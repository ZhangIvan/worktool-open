// loadCatalog 单例缓存单测:cache / inflight 是模块级变量,每个用例都要拿一份全新的模块实例
// (vi.resetModules + 动态 import),否则首个用例的成功结果会让后面的用例「看起来通过」。
// api() 在模块边界打桩。失败后:in-flight 被清空,下一次调用重新请求(此前失败后沿用已拒绝的 inflight,永不重试)。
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

  it('响应为空正文(api() 解析为 undefined):归约时 raw.commands 抛 TypeError,loadCatalog 以 TypeError 拒绝', async () => {
    apiMock.mockResolvedValue(undefined)
    const { loadCatalog } = await fresh()
    await expect(loadCatalog()).rejects.toBeInstanceOf(TypeError)
  })
})

describe('loadCatalog:失败后的重试', () => {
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

  it('失败后再调用:重新发请求,服务端恢复后拿到目录并落缓存(不再沿用已失败的 in-flight)', async () => {
    apiMock.mockRejectedValueOnce(new Error('network down'))
    const { loadCatalog } = await fresh()
    await expect(
      loadCatalog().then(
        () => 'ok',
        (e: unknown) => e,
      ),
    ).resolves.toMatchObject({ message: 'network down' })

    // 服务端已恢复:第二次调用必须真的再请求,而不是沿着已拒绝的 in-flight 继续拒绝
    apiMock.mockResolvedValue(RAW)
    const cat = await loadCatalog()
    expect(apiMock).toHaveBeenCalledTimes(2)
    expect(cat.commands).toEqual(RAW.commands)
    expect([...cat.byType.keys()]).toEqual([203, 201, 301])
    // 成功后进入缓存:第三次调用不再请求,且与第二次解析到同一对象
    expect(await loadCatalog()).toBe(cat)
    expect(apiMock).toHaveBeenCalledTimes(2)
  })

  it('连续失败两次都重新请求(第三次才成功):每次失败后 in-flight 都被清空', async () => {
    apiMock.mockRejectedValueOnce(new Error('down 1')).mockRejectedValueOnce(new Error('down 2')).mockResolvedValue(RAW)
    const { loadCatalog } = await fresh()
    await expect(loadCatalog()).rejects.toMatchObject({ message: 'down 1' })
    await expect(loadCatalog()).rejects.toMatchObject({ message: 'down 2' })
    await expect(loadCatalog()).resolves.toMatchObject({ commands: RAW.commands })
    expect(apiMock).toHaveBeenCalledTimes(3)
  })

  it('归约抛错(空正文 TypeError)同样清空 in-flight,下次调用重新请求', async () => {
    apiMock.mockResolvedValueOnce(undefined).mockResolvedValue(RAW)
    const { loadCatalog } = await fresh()
    await expect(loadCatalog()).rejects.toBeInstanceOf(TypeError)
    await expect(loadCatalog()).resolves.toMatchObject({ commands: RAW.commands })
    expect(apiMock).toHaveBeenCalledTimes(2)
  })

  it('失败后的重试窗口内并发调用:仍只发一次请求(新 in-flight 去重)', async () => {
    apiMock.mockRejectedValueOnce(new Error('network down'))
    const { loadCatalog } = await fresh()
    await expect(loadCatalog()).rejects.toMatchObject({ message: 'network down' })

    const d = deferred<typeof RAW>()
    apiMock.mockReturnValue(d.promise)
    const p1 = loadCatalog()
    const p2 = loadCatalog()
    expect(apiMock).toHaveBeenCalledTimes(2)
    d.resolve(RAW)
    const [a, b] = await Promise.all([p1, p2])
    expect(b).toBe(a)
    expect(apiMock).toHaveBeenCalledTimes(2)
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
