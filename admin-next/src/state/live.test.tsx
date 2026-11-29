// usePolling 单测:用假定时器 + 可控 Promise 精确控制「调用完成」与「间隔到期」两个时刻,
// 断言的是行为契约(立即拉一次 / 按间隔重复 / deps 变化停旧起新并换闭包 / 卸载不泄漏定时器),
// 而不是实现细节。2026-11-28 采集页真点击 E2E 发现的那条缺陷(deps 变化不重启)正是这里要钉死的。
import { act, renderHook } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { usePolling } from './live'
import { mockVisibility } from '../test/setup'

/** 可控 Promise:测试决定 fn 何时完成,从而把「排定时器」与「调用完成」解耦。 */
function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

/** 让已排队的微任务跑完(act 内的 await 已经 flush 一轮,这里再多让几轮以防链式 then)。 */
const flush = async () => {
  await act(async () => {
    await Promise.resolve()
    await Promise.resolve()
  })
}

async function advance(ms: number) {
  await act(async () => {
    await vi.advanceTimersByTimeAsync(ms)
  })
}

beforeEach(() => {
  vi.useFakeTimers()
})

afterEach(() => {
  vi.useRealTimers()
})

describe('usePolling:首轮与间隔', () => {
  it('挂载即调用一次 fn(不等间隔),loading 由 true 变 false,data 落位', async () => {
    const fn = vi.fn(async () => 'first')
    const { result } = renderHook(() => usePolling(fn, 1000))
    // 同步渲染后 tick() 已被 void 调用,fn 立刻被请求
    expect(fn).toHaveBeenCalledTimes(1)
    expect(result.current.loading).toBe(true)
    expect(result.current.data).toBeNull()

    await flush()
    expect(result.current.loading).toBe(false)
    expect(result.current.data).toBe('first')
    expect(result.current.error).toBeNull()
    expect(typeof result.current.lastAt).toBe('number')
  })

  it('按 intervalMs 重复:间隔未到不调用,到期后调用第二次;间隔从上次「完成」起算', async () => {
    const fn = vi.fn(async () => 1)
    const { result } = renderHook(() => usePolling(fn, 1000))
    await flush()
    expect(fn).toHaveBeenCalledTimes(1)

    // 定时器在 refresh 完成后才排,所以此刻才刚开始计 1000ms
    await advance(999)
    expect(fn).toHaveBeenCalledTimes(1)
    await advance(1)
    expect(fn).toHaveBeenCalledTimes(2)

    await advance(1000)
    expect(fn).toHaveBeenCalledTimes(3)
    expect(result.current.loading).toBe(false)
  })

  it('页面不可见时不拉取;回到可见时立即补拉一次(不等挂起的定时器到期),并恢复排程', async () => {
    const fn = vi.fn(async () => 'x')
    mockVisibility('hidden')
    const { result } = renderHook(() => usePolling(fn, 1000))
    await flush()
    // 隐藏态:首轮不调用,但定时器照排(到期时仍按可见性判断)
    expect(fn).toHaveBeenCalledTimes(0)
    expect(vi.getTimerCount()).toBe(1)

    // 隐藏期间定时器到期:仍不拉取,再排下一个
    await advance(1000)
    expect(fn).toHaveBeenCalledTimes(0)
    expect(vi.getTimerCount()).toBe(1)

    // 回到可见:此刻有一个挂起定时器,但补拉不得等它到期 —— 不推进任何时间、不等微任务 fn 就应被调用
    // (此前的实现把 timer 赋值后从不置回 null,onVis 永远不触发,最坏要等满一个 intervalMs)
    act(() => {
      mockVisibility('visible')
    })
    expect(fn).toHaveBeenCalledTimes(1)
    expect(vi.getTimerCount()).toBe(0)
    await flush()
    expect(result.current.data).toBe('x')
    // 补拉完成后恢复排程:恰好一个定时器,到期再拉一次
    expect(vi.getTimerCount()).toBe(1)
    await advance(1000)
    expect(fn).toHaveBeenCalledTimes(2)
  })

  it('稳定态下隐藏→显示同样立即补拉(不等间隔),且只留一个定时器', async () => {
    const fn = vi.fn(async () => 'x')
    const { result } = renderHook(() => usePolling(fn, 30_000))
    await flush()
    expect(fn).toHaveBeenCalledTimes(1)
    expect(vi.getTimerCount()).toBe(1)

    mockVisibility('hidden')
    await advance(10_000)
    expect(fn).toHaveBeenCalledTimes(1)

    // 采集页场景:隐藏 10s 后回来,不该再等剩下的 20s
    act(() => {
      mockVisibility('visible')
    })
    expect(fn).toHaveBeenCalledTimes(2)
    await flush()
    expect(result.current.data).toBe('x')
    expect(vi.getTimerCount()).toBe(1)
    await advance(20_000)
    expect(fn).toHaveBeenCalledTimes(2)
    await advance(10_000)
    expect(fn).toHaveBeenCalledTimes(3)
  })

  it('首轮在途时隐藏→显示:不重入、不开并行的第二条轮询链;在途完成后只排一个定时器', async () => {
    const d = deferred<string>()
    const fn = vi.fn(() => d.promise)
    const { result } = renderHook(() => usePolling(fn, 1000))
    expect(fn).toHaveBeenCalledTimes(1)
    expect(vi.getTimerCount()).toBe(0)

    // 首轮还没返回就来回切可见性:此前 timer 仍为 null,onVis 会再开一条 tick → fn 并发第二次
    mockVisibility('hidden')
    mockVisibility('visible')
    mockVisibility('hidden')
    mockVisibility('visible')
    expect(fn).toHaveBeenCalledTimes(1)
    expect(vi.getTimerCount()).toBe(0)

    await act(async () => {
      d.resolve('first')
    })
    await flush()
    expect(fn).toHaveBeenCalledTimes(1)
    expect(vi.getTimerCount()).toBe(1)
    expect(result.current.data).toBe('first')
  })

  it('fn 抛错时 error 落位、data 不被清空、loading 结束,且后续间隔照常继续', async () => {
    let n = 0
    const fn = vi.fn(async () => {
      n += 1
      if (n === 2) throw new Error('boom')
      return `v${n}`
    })
    const { result } = renderHook(() => usePolling(fn, 500))
    await flush()
    expect(result.current.data).toBe('v1')

    await advance(500)
    expect(result.current.error).toBeInstanceOf(Error)
    expect(result.current.error?.message).toBe('boom')
    // 出错不清空上一次成功的数据(页面不闪空)
    expect(result.current.data).toBe('v1')
    expect(result.current.loading).toBe(false)

    await advance(500)
    expect(result.current.error).toBeNull()
    expect(result.current.data).toBe('v3')
  })

  it('fn reject 非 Error 值时包装为 Error(String(e))', async () => {
    const fn = vi
      .fn<() => Promise<string>>()
      .mockRejectedValueOnce('plain-string')
      .mockResolvedValue('ok')
    const { result } = renderHook(() => usePolling(fn, 500))
    await flush()
    expect(result.current.error).toBeInstanceOf(Error)
    expect(result.current.error?.message).toBe('plain-string')
  })
})

describe('usePolling:deps 变化', () => {
  it('deps 变化:停掉旧定时器、用新闭包立即补拉一次(不等旧间隔)', async () => {
    const calls: string[] = []
    const { result, rerender } = renderHook(
      ({ target }: { target: string }) =>
        usePolling(async () => {
          calls.push(target)
          return target
        }, 30_000, [target]),
      { initialProps: { target: '' } },
    )
    await flush()
    expect(calls).toEqual([''])

    // 模拟采集页场景:target 异步到达('' → 'dev-1')。若实现只认 intervalMs,这里要等 30s 才补拉。
    // 此时旧 '' 轮询的 30s 定时器在排(计数 1)。deps 变化后必须把它清掉、只留新轮询的那一个:
    // 若不清,到点会用旧闭包再拉一次,且计数会是 2。
    expect(vi.getTimerCount()).toBe(1)
    rerender({ target: 'dev-1' })
    expect(calls).toEqual(['', 'dev-1'])
    expect(vi.getTimerCount()).toBe(0)
    await flush()
    expect(result.current.data).toBe('dev-1')
    expect(vi.getTimerCount()).toBe(1)
  })

  it('deps 变化后旧闭包不再被定时器调用(旧定时器已清,新间隔内只跑新闭包)', async () => {
    const fnOld = vi.fn(async () => 'old')
    const fnNew = vi.fn(async () => 'new')
    let fn = fnOld
    const { rerender } = renderHook(
      ({ scope }: { scope: number }) => usePolling(() => fn(), 1000, [scope]),
      { initialProps: { scope: 1 } },
    )
    await flush()
    expect(fnOld).toHaveBeenCalledTimes(1)

    fn = fnNew
    rerender({ scope: 2 })
    await flush()
    expect(fnNew).toHaveBeenCalledTimes(1)
    expect(fnOld).toHaveBeenCalledTimes(1)

    // 再过一个间隔:若旧定时器没清,fnOld 会在这里再被调一次
    await advance(1000)
    expect(fnNew).toHaveBeenCalledTimes(2)
    expect(fnOld).toHaveBeenCalledTimes(1)
  })

  it('deps 未变化的重渲染不重启轮询、不多拉', async () => {
    const fn = vi.fn(async () => 1)
    const { rerender } = renderHook(
      ({ label }: { label: string }) => usePolling(fn, 1000, [label]),
      { initialProps: { label: 'a' } },
    )
    await flush()
    expect(fn).toHaveBeenCalledTimes(1)

    rerender({ label: 'a' })
    rerender({ label: 'a' })
    await flush()
    expect(fn).toHaveBeenCalledTimes(1)
    await advance(1000)
    expect(fn).toHaveBeenCalledTimes(2)
  })

  it('deps 变化时若旧一轮 fn 仍在途:完成后不得再排旧定时器(不会多出一轮)', async () => {
    const d1 = deferred<string>()
    const d2 = deferred<string>()
    const fn = vi
      .fn<() => Promise<string>>()
      .mockImplementationOnce(() => d1.promise)
      .mockImplementationOnce(() => d2.promise)
      .mockResolvedValue('later')
    const { rerender } = renderHook(
      ({ k }: { k: number }) => usePolling(fn, 1000, [k]),
      { initialProps: { k: 1 } },
    )
    expect(fn).toHaveBeenCalledTimes(1)

    // 第一轮还没完成就换 deps:effect 清理置 stopped,重新起一轮(第二次调用)
    rerender({ k: 2 })
    expect(fn).toHaveBeenCalledTimes(2)

    // 现在让「旧」的第一轮完成——它是 stopped 之后 resolve 的,不得排定时器
    await act(async () => {
      d1.resolve('stale')
    })
    await act(async () => {
      d2.resolve('fresh')
    })
    await flush()

    // 过一个完整间隔:只应有新轮询排的一次,旧轮询若泄漏会多出一次
    await advance(1000)
    expect(fn).toHaveBeenCalledTimes(3)
  })
})

describe('usePolling:intervalMs 变化(如实断言现有实现)', () => {
  it('intervalMs 变化会重启轮询:立即补拉一次并按新间隔排程(与 deps 同等待遇)', async () => {
    const fn = vi.fn(async () => 1)
    const { rerender } = renderHook(
      ({ ms }: { ms: number }) => usePolling(fn, ms),
      { initialProps: { ms: 5000 } },
    )
    await flush()
    expect(fn).toHaveBeenCalledTimes(1)

    rerender({ ms: 100 })
    // intervalMs 在 effect 依赖里:变化即重启并立即补拉
    expect(fn).toHaveBeenCalledTimes(2)
    await flush()

    await advance(100)
    expect(fn).toHaveBeenCalledTimes(3)
    await advance(100)
    expect(fn).toHaveBeenCalledTimes(4)
    // 旧的 5000ms 节奏不再生效:5000ms 内若仍按旧间隔则不会在 100ms 处命中上面两次
  })
})

describe('usePolling:卸载清理', () => {
  it('卸载后不再调用 fn(挂起定时器已清)', async () => {
    const fn = vi.fn(async () => 1)
    const { unmount } = renderHook(() => usePolling(fn, 1000))
    await flush()
    expect(fn).toHaveBeenCalledTimes(1)
    expect(vi.getTimerCount()).toBe(1)

    unmount()
    // 资源层面的断言:定时器真的被清掉,而不是靠着 stopped 标志「空转」到页面关闭
    expect(vi.getTimerCount()).toBe(0)
    await advance(5000)
    expect(fn).toHaveBeenCalledTimes(1)
  })

  it('卸载时若 fn 在途:其完成后不再排定时器(先看定时器数,再推进时间)', async () => {
    const d = deferred<string>()
    const fn = vi.fn(() => d.promise)
    const { unmount } = renderHook(() => usePolling(fn, 1000))
    expect(fn).toHaveBeenCalledTimes(1)

    unmount()
    expect(vi.getTimerCount()).toBe(0)
    await act(async () => {
      d.resolve('late')
    })
    await flush()
    // 关键断言:在途那轮完成后没有新的定时器被排上(若先 advance,泄漏的定时器会被消费掉,断言就空转了)
    expect(vi.getTimerCount()).toBe(0)
    await advance(10_000)
    expect(fn).toHaveBeenCalledTimes(1)
    expect(vi.getTimerCount()).toBe(0)
  })

  it('卸载后移除 visibilitychange 监听:同一个处理函数被 removeEventListener 掉,切可见不再触发拉取', async () => {
    const addSpy = vi.spyOn(document, 'addEventListener')
    const removeSpy = vi.spyOn(document, 'removeEventListener')
    const fn = vi.fn(async () => 1)
    const { unmount } = renderHook(() => usePolling(fn, 1000))
    await flush()
    expect(fn).toHaveBeenCalledTimes(1)

    const added = addSpy.mock.calls.filter(([t]) => t === 'visibilitychange').map(([, l]) => l)
    expect(added).toHaveLength(1)

    unmount()
    // 资源层面的断言:监听真的被摘掉(同一引用),而不是靠 stopped 标志把回调变成空转
    const removed = removeSpy.mock.calls.filter(([t]) => t === 'visibilitychange').map(([, l]) => l)
    expect(removed).toEqual(added)

    addSpy.mockRestore()
    removeSpy.mockRestore()
    mockVisibility('hidden')
    mockVisibility('visible')
    await flush()
    expect(fn).toHaveBeenCalledTimes(1)
    expect(vi.getTimerCount()).toBe(0)
  })

  it('稳定态下任何时刻至多只有一个挂起定时器', async () => {
    const fn = vi.fn(async () => 1)
    renderHook(() => usePolling(fn, 1000))
    await flush()
    for (let i = 0; i < 5; i += 1) {
      expect(vi.getTimerCount()).toBe(1)
      await advance(1000)
    }
    expect(fn).toHaveBeenCalledTimes(6)
  })
})

describe('usePolling:refresh 手动触发', () => {
  it('refresh 可手动再拉,不影响定时器节奏', async () => {
    const fn = vi.fn(async () => 'r')
    const { result } = renderHook(() => usePolling(fn, 1000))
    await flush()
    expect(fn).toHaveBeenCalledTimes(1)

    await act(async () => {
      await result.current.refresh()
    })
    expect(fn).toHaveBeenCalledTimes(2)
    expect(vi.getTimerCount()).toBe(1)
  })
})
