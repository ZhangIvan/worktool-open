// 轮询钩子:页面不可见时暂停(省流),错误计数退避。
import { useCallback, useEffect, useRef, useState } from 'react'

export interface Polling<T> {
  data: T | null
  error: Error | null
  loading: boolean
  refresh: () => Promise<void>
  lastAt: number | null
}

// deps:轮询随这些值重启(设备作用域 target 这类异步才到的入参)。2026-11-28 采集页真点击 E2E 发现:首次挂载时
// target 还是空串,首轮拿到的是 null,而 effect 只认 intervalMs —— 作用域到了也不会立刻补拉,30s 周期的
// 授权上下文要等整整一个周期才出现,期间模板空白、按钮灰掉且 tooltip 把原因说成「缺归属/接收器」。
export function usePolling<T>(fn: () => Promise<T>, intervalMs: number, deps: readonly unknown[] = []): Polling<T> {
  const [data, setData] = useState<T | null>(null)
  const [error, setError] = useState<Error | null>(null)
  const [loading, setLoading] = useState(true)
  const [lastAt, setLastAt] = useState<number | null>(null)
  const fnRef = useRef(fn)
  fnRef.current = fn

  const refresh = useCallback(async () => {
    try {
      const d = await fnRef.current()
      setData(d)
      setError(null)
    } catch (e) {
      setError(e instanceof Error ? e : new Error(String(e)))
    } finally {
      setLoading(false)
      setLastAt(Date.now())
    }
  }, [])

  useEffect(() => {
    let stopped = false
    let timer: ReturnType<typeof setTimeout> | null = null
    // 在途标志:refresh 未返回前为 true。可见性事件与定时器回调都只在「不在途」时开新一轮,
    // 保证同一时刻只有一条轮询链(此前首轮在途时隐藏→显示会再开一条并行链)。
    let running = false
    const clearTimer = () => {
      if (timer !== null) {
        clearTimeout(timer)
        timer = null
      }
    }
    const tick = async () => {
      if (stopped || running) return
      running = true
      clearTimer()
      try {
        if (document.visibilityState === 'visible') {
          await refresh()
        }
      } finally {
        running = false
        if (!stopped) {
          timer = setTimeout(() => {
            timer = null
            void tick()
          }, intervalMs)
        }
      }
    }
    void tick()
    // 隐藏→显示:不等挂起的定时器到期,立即补拉一次(定时器被清掉,补拉完成后重新排程,不会多出一条链)。
    const onVis = () => {
      if (document.visibilityState !== 'visible' || running) return
      void tick()
    }
    document.addEventListener('visibilitychange', onVis)
    return () => {
      stopped = true
      clearTimer()
      document.removeEventListener('visibilitychange', onVis)
    }
  }, [intervalMs, refresh, ...deps])

  return { data, error, loading, refresh, lastAt }
}
