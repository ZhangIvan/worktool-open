// Toast 单测:renderHook + 假定时器。断言的是可见契约(入列、fault 样式、4.2s 自动清除、多条叠加顺序、
// 各自独立计时),而不是内部 id。卸载一节:挂起的自动清除定时器随 Provider 一起清掉(此前会空转 4.2s 后才自然清零)。
import { act, renderHook } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ToastProvider, useToast } from './Toast'

async function advance(ms: number) {
  await act(async () => {
    await vi.advanceTimersByTimeAsync(ms)
  })
}

function toasts(): HTMLElement[] {
  return [...document.querySelectorAll<HTMLElement>('.toast-dock .toast')]
}
const msgs = () => toasts().map((el) => el.textContent)
const classes = () => toasts().map((el) => el.className)

function mount() {
  return renderHook(() => useToast(), { wrapper: ToastProvider })
}

beforeEach(() => {
  vi.useFakeTimers()
})

afterEach(() => {
  vi.useRealTimers()
})

describe('useToast.say:入列与样式', () => {
  it('默认 kind=ok:入列到 toast-dock(aria-live=polite),className 恰为 toast,文案原样', () => {
    const { result } = mount()
    act(() => {
      result.current.say('已入队')
    })
    const dock = document.querySelector('.toast-dock')
    expect(dock?.getAttribute('aria-live')).toBe('polite')
    expect(msgs()).toEqual(['已入队'])
    expect(classes()).toEqual(['toast'])
  })

  it('fault:className 为 "toast is-fault"', () => {
    const { result } = mount()
    act(() => {
      result.current.say('服务端 500', 'fault')
    })
    expect(classes()).toEqual(['toast is-fault'])
  })

  it('say / api 引用稳定(useCallback、useMemo 依赖为空):重渲染不换函数', () => {
    const { result, rerender } = mount()
    const first = result.current
    rerender()
    expect(result.current).toBe(first)
    expect(result.current.say).toBe(first.say)
  })
})

describe('useToast.say:自动清除', () => {
  it('4200ms 后清除:4199ms 仍在,再过 1ms 消失;定时器随之清零', async () => {
    const { result } = mount()
    act(() => {
      result.current.say('a')
    })
    expect(vi.getTimerCount()).toBe(1)
    await advance(4199)
    expect(msgs()).toEqual(['a'])
    await advance(1)
    expect(msgs()).toEqual([])
    expect(vi.getTimerCount()).toBe(0)
  })

  it('多条叠加:按调用顺序追加,先发的在上、后发的在下', () => {
    const { result } = mount()
    act(() => {
      result.current.say('一')
      result.current.say('二')
      result.current.say('三', 'fault')
    })
    expect(msgs()).toEqual(['一', '二', '三'])
    expect(classes()).toEqual(['toast', 'toast', 'toast is-fault'])
    expect(vi.getTimerCount()).toBe(3)
  })

  it('各自独立计时:先发的先消失、不影响后发的;全部到期后无残留定时器', async () => {
    const { result } = mount()
    act(() => {
      result.current.say('一')
    })
    await advance(2000)
    act(() => {
      result.current.say('二')
    })
    await advance(2200)
    expect(msgs()).toEqual(['二'])
    expect(vi.getTimerCount()).toBe(1)
    await advance(2000)
    expect(msgs()).toEqual([])
    expect(vi.getTimerCount()).toBe(0)
  })

  it('已到期的定时器从挂起集合移除:全部到期后卸载,无定时器可清也不出错', async () => {
    const { result, unmount } = mount()
    act(() => {
      result.current.say('a')
    })
    await advance(4200)
    expect(vi.getTimerCount()).toBe(0)
    expect(() => unmount()).not.toThrow()
    expect(vi.getTimerCount()).toBe(0)
  })
})

describe('useToast:卸载与 Provider 边界', () => {
  it('卸载即清掉全部挂起的自动清除定时器(getTimerCount 为 0),页面无残留节点', async () => {
    const { result, unmount } = mount()
    act(() => {
      result.current.say('a')
      result.current.say('b', 'fault')
    })
    expect(vi.getTimerCount()).toBe(2)
    expect(msgs()).toEqual(['a', 'b'])
    unmount()
    expect(vi.getTimerCount()).toBe(0)
    // 推进到原本的清除时刻:没有任何回调再醒来(定时器数保持 0、节点不存在)
    await advance(4200)
    expect(vi.getTimerCount()).toBe(0)
    expect(document.querySelector('.toast-dock')).toBeNull()
  })

  it('部分到期后卸载:剩余挂起的定时器同样被清', async () => {
    const { result, unmount } = mount()
    act(() => {
      result.current.say('一')
    })
    await advance(2000)
    act(() => {
      result.current.say('二')
    })
    expect(vi.getTimerCount()).toBe(2)
    unmount()
    expect(vi.getTimerCount()).toBe(0)
    await advance(4200)
    expect(vi.getTimerCount()).toBe(0)
  })

  it('Provider 外使用:抛错而不是静默 no-op', () => {
    const errSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    try {
      expect(() => renderHook(() => useToast())).toThrow(/ToastProvider/)
    } finally {
      errSpy.mockRestore()
    }
  })
})
