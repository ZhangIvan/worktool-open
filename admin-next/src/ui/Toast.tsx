// 轻量 toast:右下角墨色浮条,不遮挡台账。
import { createContext, useCallback, useContext, useMemo, useRef, useState } from 'react'
import type { ReactNode } from 'react'

interface ToastApi {
  say: (msg: string, kind?: 'ok' | 'fault') => void
}

const Ctx = createContext<ToastApi | null>(null)

export function ToastProvider({ children }: { children: ReactNode }) {
  const [items, setItems] = useState<{ id: number; msg: string; kind: 'ok' | 'fault' }[]>([])
  const seq = useRef(0)

  const say = useCallback((msg: string, kind: 'ok' | 'fault' = 'ok') => {
    const id = ++seq.current
    setItems((xs) => [...xs, { id, msg, kind }])
    setTimeout(() => setItems((xs) => xs.filter((x) => x.id !== id)), 4200)
  }, [])

  const api = useMemo(() => ({ say }), [say])

  return (
    <Ctx.Provider value={api}>
      {children}
      <div className="toast-dock" aria-live="polite">
        {items.map((x) => (
          <div key={x.id} className={`toast${x.kind === 'fault' ? ' is-fault' : ''}`}>
            {x.msg}
          </div>
        ))}
      </div>
    </Ctx.Provider>
  )
}

export function useToast(): ToastApi {
  const v = useContext(Ctx)
  if (!v) throw new Error('useToast 必须在 ToastProvider 内使用')
  return v
}
