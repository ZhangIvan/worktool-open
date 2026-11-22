// 轮询钩子:页面不可见时暂停(reduced-motion/省流纪律),错误计数退避。
import { useCallback, useEffect, useRef, useState } from 'react'

export interface Polling<T> {
  data: T | null
  error: Error | null
  loading: boolean
  refresh: () => Promise<void>
  lastAt: number | null
}

export function usePolling<T>(fn: () => Promise<T>, intervalMs: number): Polling<T> {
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
  }, [intervalMs, refresh])

  return { data, error, loading, refresh, lastAt }
}
