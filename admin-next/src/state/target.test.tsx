// useTarget 单测:设备作用域的优先级与生命周期。endpoints 在模块边界打桩(零网络);
// 路由用 MemoryRouter + 一个把 navigate 交给测试的探针,这样 ?target= 可以在用例中途到达/撤走,
// 精确触发 effect 清理 → 「迟到响应被丢弃」这条判别力最强的契约。
// MemoryRouter 与 App 的 HashRouter 一样不开 v7 future flags,React Router 的 Future Flag 警告是预期噪音。
import { act, renderHook } from '@testing-library/react'
import { useEffect } from 'react'
import type { ReactNode } from 'react'
import { MemoryRouter, useNavigate } from 'react-router-dom'
import type { NavigateFunction } from 'react-router-dom'
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { getDevicesMock } = vi.hoisted(() => ({ getDevicesMock: vi.fn() }))
vi.mock('../api/endpoints', () => ({ getDevices: getDevicesMock }))

import { useTarget } from './target'

let navigate!: NavigateFunction
function CaptureNavigate() {
  const nav = useNavigate()
  useEffect(() => {
    navigate = nav
  }, [nav])
  return null
}

/** 挂载 useTarget;路径经 MemoryRouter(不改 jsdom 的真实地址栏)。 */
function mount(entry = '/') {
  return renderHook(() => useTarget(), {
    wrapper: ({ children }: { children: ReactNode }) => (
      <MemoryRouter initialEntries={[entry]}>
        <CaptureNavigate />
        {children}
      </MemoryRouter>
    ),
  })
}

function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

const flush = async () => {
  await act(async () => {
    await Promise.resolve()
    await Promise.resolve()
  })
}

/** Node 在本轮微任务清空后才派发 unhandledRejection;让出一个宏任务再断言。
 *  不依赖 @types/node(未安装),经 globalThis 取 process。 */
const nodeProcess = (globalThis as unknown as {
  process: {
    on(ev: 'unhandledRejection', fn: (r: unknown) => void): void
    off(ev: 'unhandledRejection', fn: (r: unknown) => void): void
  }
}).process

beforeEach(() => {
  getDevicesMock.mockReset()
})

describe('useTarget:显式 ?target= 优先', () => {
  it('?target=dev-1:同步返回 dev-1,且不请求设备台账', () => {
    const { result } = mount('/queue?target=dev-1')
    expect(result.current).toBe('dev-1')
    expect(getDevicesMock).not.toHaveBeenCalled()
  })

  it('?target=(空值)视为未指定:回退设备台账', async () => {
    getDevicesMock.mockResolvedValue({ devices: [{ deviceId: 'dev-a' }] })
    const { result } = mount('/queue?target=')
    expect(getDevicesMock).toHaveBeenCalledTimes(1)
    await flush()
    expect(result.current).toBe('dev-a')
  })

  it('首台设备已到位后深链 ?target= 到达:显式值优先且不再请求;撤掉后仍沿用首台值(并再拉一次台账)', async () => {
    getDevicesMock.mockResolvedValue({ devices: [{ deviceId: 'dev-a' }, { deviceId: 'dev-b' }] })
    const { result } = mount('/')
    expect(result.current).toBe('')
    await flush()
    expect(result.current).toBe('dev-a')

    await act(async () => {
      navigate('/?target=dev-x')
    })
    expect(result.current).toBe('dev-x')
    expect(getDevicesMock).toHaveBeenCalledTimes(1)

    await act(async () => {
      navigate('/')
    })
    expect(result.current).toBe('dev-a')
    expect(getDevicesMock).toHaveBeenCalledTimes(2)
  })
})

describe('useTarget:设备台账首台回退', () => {
  it('无 target:挂载即请求一次;首台 deviceId 落位(只取第一台)', async () => {
    getDevicesMock.mockResolvedValue({ devices: [{ deviceId: 'dev-a' }, { deviceId: 'dev-b' }], count: 2 })
    const { result } = mount()
    expect(result.current).toBe('')
    expect(getDevicesMock).toHaveBeenCalledTimes(1)
    await flush()
    expect(result.current).toBe('dev-a')
  })

  it('台账为空数组 / 响应缺 devices / 响应为 null:返回空串,不崩', async () => {
    getDevicesMock.mockResolvedValueOnce({ devices: [], count: 0 })
    const a = mount()
    await flush()
    expect(a.result.current).toBe('')
    a.unmount()

    getDevicesMock.mockResolvedValueOnce({})
    const b = mount()
    await flush()
    expect(b.result.current).toBe('')
    b.unmount()

    getDevicesMock.mockResolvedValueOnce(null)
    const c = mount()
    await flush()
    expect(c.result.current).toBe('')
  })

  it('getDevices 拒绝:吞掉错误,保持空串,不产生未处理的 Promise 拒绝', async () => {
    getDevicesMock.mockRejectedValue(new Error('network down'))
    const unhandled: unknown[] = []
    const onUnhandled = (r: unknown) => {
      unhandled.push(r)
    }
    nodeProcess.on('unhandledRejection', onUnhandled)
    try {
      const { result } = mount()
      await flush()
      await new Promise((r) => setTimeout(r, 0))
      expect(result.current).toBe('')
      expect(unhandled).toEqual([])
    } finally {
      nodeProcess.off('unhandledRejection', onUnhandled)
    }
  })
})

describe('useTarget:effect 清理后到达的迟到响应', () => {
  it('卸载后才 resolve:不抛错、不再请求(React 18 对已卸载组件的 setState 静默忽略,本例本身不具判别力;判别力在下一例)', async () => {
    const d = deferred<{ devices: { deviceId: string }[] }>()
    getDevicesMock.mockReturnValueOnce(d.promise)
    const { result, unmount } = mount()
    expect(getDevicesMock).toHaveBeenCalledTimes(1)
    unmount()
    await act(async () => {
      d.resolve({ devices: [{ deviceId: 'late' }] })
    })
    expect(result.current).toBe('')
    expect(getDevicesMock).toHaveBeenCalledTimes(1)
  })

  it('?target= 到达触发清理后旧一轮才 resolve:被丢弃;之后撤掉 target 不会闪出陈旧设备', async () => {
    const d = deferred<{ devices: { deviceId: string }[] }>()
    getDevicesMock.mockReturnValueOnce(d.promise)
    const { result } = mount()
    expect(result.current).toBe('')
    expect(getDevicesMock).toHaveBeenCalledTimes(1)

    await act(async () => {
      navigate('/?target=dev-x')
    })
    expect(result.current).toBe('dev-x')

    // 旧一轮此刻才到:不得写进 first
    await act(async () => {
      d.resolve({ devices: [{ deviceId: 'dev-stale' }] })
    })
    expect(result.current).toBe('dev-x')
    expect(getDevicesMock).toHaveBeenCalledTimes(1)

    // 撤掉 target:新一轮 getDevices 发出但在途,此刻只能返回 ''——不得是上一轮的 dev-stale
    getDevicesMock.mockReturnValueOnce(new Promise(() => {}))
    await act(async () => {
      navigate('/')
    })
    expect(getDevicesMock).toHaveBeenCalledTimes(2)
    expect(result.current).toBe('')
  })
})
