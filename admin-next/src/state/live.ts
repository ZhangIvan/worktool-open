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
    const tick = async () => {
      if (stopped) return
      if (document.visibilityState === 'visible') {
        await refresh()
      }
      if (!stopped) timer = setTimeout(tick, intervalMs)
    }
    void tick()
    const onVis = () => {
      if (document.visibilityState === 'visible' && !timer) void tick()
    }
    document.addEventListener('visibilitychange', onVis)
    return () => {
      stopped = true
      if (timer) clearTimeout(timer)
      document.removeEventListener('visibilitychange', onVis)
    }
  }, [intervalMs, refresh, ...deps])

  return { data, error, loading, refresh, lastAt }
}
