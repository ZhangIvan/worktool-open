// 双令牌会话:管理令牌(常规面)+ 可选审批令牌(决议面,FR-53 分持)。
// 持久化 localStorage;支持 #token= / #approver= 深链吸收(取后即抹)。
import { createContext, useCallback, useContext, useEffect, useMemo, useState } from 'react'
import type { ReactNode } from 'react'
import { configureAuth } from '../api/client'

const ADMIN_KEY = 'wt-next.adminToken'
const APPROVER_KEY = 'wt-next.approverToken'

/** 单个字段解码:畸形百分号编码(abc% / %E0%A4%A)时 decodeURIComponent 抛 URIError。
 *  按「该字段缺席」处理而不是让异常冒泡 —— 此前 Provider 的挂载 effect 没有 try/catch,
 *  一个畸形的 approver 就会让 React 卸载整棵树(白屏),而 token 已从地址栏抹掉却没落盘。 */
function decodeField(raw: string): string | undefined {
  try {
    return decodeURIComponent(raw)
  } catch {
    return undefined
  }
}

/** 抹除字段后收尾:去掉因此残留在 # 旁 / 结尾的 & 分隔符(如 "#&"、"#/queue&"),只剩 # 时清空。 */
function tidyHash(h: string): string {
  let s = h
  let prev = ''
  while (s !== prev) {
    prev = s
    s = s.replace(/^#&+/, '#').replace(/&+$/, '')
  }
  return s === '#' ? '' : s
}

/** 深链吸收:AuthProvider 挂载期一次性调用。导出只为可单测。 */
export function absorbDeepLink(): { admin?: string; approver?: string } {
  const out: { admin?: string; approver?: string } = {}
  const hash = window.location.hash ?? ''
  let changed = false
  const m = hash.match(/[#&]token=([^&]+)/)
  if (m) {
    const v = decodeField(m[1])
    if (v !== undefined) out.admin = v
    window.location.hash = hash.replace(/([#&])token=[^&]+/, '$1')
    changed = true
  }
  const m2 = hash.match(/[#&]approver=([^&]+)/)
  if (m2) {
    const v = decodeField(m2[1])
    if (v !== undefined) out.approver = v
    window.location.hash = (window.location.hash ?? '').replace(/([#&])approver=[^&]+/, '$1')
    changed = true
  }
  if (changed) window.location.hash = tidyHash(window.location.hash ?? '')
  return out
}

export interface AuthState {
  adminToken: string | null
  approverToken: string | null
  signedIn: boolean
  signIn: (admin: string, approver?: string) => void
  signOut: () => void
  unauthorized: boolean
  clearUnauthorized: () => void
}

const Ctx = createContext<AuthState | null>(null)

export function AuthProvider({ children }: { children: ReactNode }) {
  const [adminToken, setAdmin] = useState<string | null>(() => localStorage.getItem(ADMIN_KEY))
  const [approverToken, setApprover] = useState<string | null>(() => localStorage.getItem(APPROVER_KEY))
  const [unauthorized, setUnauthorized] = useState(false)

  // 深链吸收:挂载时一次性执行
  useEffect(() => {
    const absorbed = absorbDeepLink()
    if (absorbed.admin) {
      localStorage.setItem(ADMIN_KEY, absorbed.admin)
      setAdmin(absorbed.admin)
    }
    if (absorbed.approver) {
      localStorage.setItem(APPROVER_KEY, absorbed.approver)
      setApprover(absorbed.approver)
    }
  }, [])

  const signIn = useCallback((admin: string, approver?: string) => {
    localStorage.setItem(ADMIN_KEY, admin)
    setAdmin(admin)
    if (approver) {
      localStorage.setItem(APPROVER_KEY, approver)
    } else {
      localStorage.removeItem(APPROVER_KEY)
    }
    setApprover(approver ?? null)
    setUnauthorized(false)
  }, [])

  const signOut = useCallback(() => {
    localStorage.removeItem(ADMIN_KEY)
    localStorage.removeItem(APPROVER_KEY)
    setAdmin(null)
    setApprover(null)
  }, [])

  // 关键:渲染期同步接线(不在 useEffect 里)——React 子组件的 effect 先于父组件执行,
  // 刷新页面带存档令牌时,首轮 fetch 会抢在父 effect 之前发出;若接线滞后,请求将
  // 不带 Authorization 而被 401。渲染体接线保证子组件挂载前 tokenSource 已就位。
  configureAuth(
    () => adminToken,
    () => setUnauthorized(true),
  )

  const value = useMemo<AuthState>(
    () => ({
      adminToken,
      approverToken,
      signedIn: !!adminToken,
      signIn,
      signOut,
      unauthorized,
      clearUnauthorized: () => setUnauthorized(false),
    }),
    [adminToken, approverToken, signIn, signOut, unauthorized],
  )

  return <Ctx.Provider value={value}>{children}</Ctx.Provider>
}

export function useAuth(): AuthState {
  const v = useContext(Ctx)
  if (!v) throw new Error('useAuth 必须在 AuthProvider 内使用')
  return v
}
