// 应用骨架:书脊导航 + 顶栏(面包屑/跳转器/环境) + 视图出口。
// 跳转器 = 轻量指令面板(⌘K / Ctrl K 唤起)。
import { useEffect, useMemo, useRef, useState } from 'react'
import { HashRouter, Link, NavLink, Route, Routes, useLocation } from 'react-router-dom'
import { AuthProvider, useAuth } from './state/auth'
import { isDark, toggleTheme } from './state/theme'
import { ToastProvider } from './ui/Toast'
import { getServerVersion, getOverview } from './api/endpoints'
import type { ServerVersion } from './api/types'
import { usePolling } from './state/live'
import { errMessage } from './ui/util'
import Overview from './views/Overview'
import Devices from './views/Devices'
import Commands from './views/Commands'
import Queue from './views/Queue'
import Approvals from './views/Approvals'
import Cron from './views/Cron'
import Batches from './views/Batches'
import Callbacks from './views/Callbacks'
import Logs from './views/Logs'
import Capture from './views/Capture'
import Settings from './views/Settings'
import LoginGate from './views/LoginGate'

interface NavDef {
  to: string
  label: string
}

const NAV: { group: string; items: NavDef[] }[] = [
  { group: '总览', items: [{ to: '/', label: '调度总览' }] },
  {
    group: '舰队',
    items: [
      { to: '/devices', label: '设备' },
      { to: '/cron', label: '定时任务' },
      { to: '/batches', label: '批次' },
    ],
  },
  {
    group: '调度',
    items: [
      { to: '/commands', label: '指令台账' },
      { to: '/queue', label: '队列' },
      { to: '/approvals', label: '审批闸' },
    ],
  },
  {
    group: '观测',
    items: [
      { to: '/callbacks', label: '回调' },
      { to: '/logs', label: '日志与审计' },
      { to: '/capture', label: '采集观测' },
    ],
  },
  { group: '治理', items: [{ to: '/settings', label: '设置' }] },
]

const TITLES: Record<string, string> = Object.fromEntries(
  NAV.flatMap((g) => g.items.map((i) => [i.to, i.label])),
)

function ThemeToggle() {
  const [dark, setDark] = useState(isDark)
  return (
    <button
      className="btn btn-sm"
      onClick={() => setDark(toggleTheme())}
      aria-label={dark ? '切换为浅色主题' : '切换为深色主题'}
      title={dark ? '切换为浅色主题' : '切换为深色主题'}
    >
      {dark ? '浅色' : '深色'}
    </button>
  )
}

function Jump({ items }: { items: NavDef[] }) {
  const [open, setOpen] = useState(false)
  const [q, setQ] = useState('')
  const boxRef = useRef<HTMLDivElement>(null)

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault()
        setOpen((o) => !o)
      }
      if (e.key === 'Escape') setOpen(false)
    }
    const onClick = (e: MouseEvent) => {
      if (boxRef.current && !boxRef.current.contains(e.target as Node)) setOpen(false)
    }
    window.addEventListener('keydown', onKey)
    window.addEventListener('mousedown', onClick)
    return () => {
      window.removeEventListener('keydown', onKey)
      window.removeEventListener('mousedown', onClick)
    }
  }, [])

  const hits = useMemo(
    () => (q ? items.filter((i) => i.label.toLowerCase().includes(q.toLowerCase()) || i.to.includes(q)) : items),
    [q, items],
  )

  return (
    <div className="jump" ref={boxRef}>
      <span className="jump-glyph" aria-hidden>
        <svg className="i i-sm" viewBox="0 0 24 24">
          <circle cx="10.5" cy="10.5" r="6.5" />
          <path d="m15.5 15.5 4 4" />
        </svg>
      </span>
      <input
        placeholder="跳转…"
        value={q}
        onFocus={() => setOpen(true)}
        onChange={(e) => {
          setQ(e.target.value)
          setOpen(true)
        }}
        aria-label="页面跳转"
      />
      {open && hits.length > 0 && (
        <div className="jump-list">
          {hits.slice(0, 8).map((h, i) => (
            <Link key={h.to} to={h.to} className={i === 0 ? 'sel' : ''} onClick={() => setOpen(false)}>
              {h.label}
              <span className="soft mono" style={{ float: 'right', fontSize: 10.5 }}>
                {h.to}
              </span>
            </Link>
          ))}
        </div>
      )}
    </div>
  )
}

function FleetCapsule() {
  const { data } = usePolling(getOverview, 15000)
  const online = data?.devicesOnline ?? 0
  const total = data?.devicesTotal ?? 0
  return (
    <div className="fleet-capsule">
      <span className={`capsule-dot${online > 0 ? '' : ' is-down'}`} aria-hidden />
      <span className="capsule-text">
        舰队 <b className="num">{online}</b>/<span className="num">{total}</span> 在线
      </span>
    </div>
  )
}

function Shell() {
  const auth = useAuth()
  const loc = useLocation()
  const [ver, setVer] = useState<ServerVersion | null>(null)
  const flatItems = useMemo(() => NAV.flatMap((g) => g.items), [])

  useEffect(() => {
    if (auth.signedIn) {
      getServerVersion().then(setVer).catch(() => setVer(null))
    }
  }, [auth.signedIn])

  if (!auth.signedIn) return <LoginGate />

  const title = TITLES[loc.pathname] ?? 'WorkTool'

  return (
    <div className="shell">
      <nav className="spine" aria-label="主导航">
        <div className="spine-brand">
          <span className="mark">WT·调度台</span>
          <span className="sub spine-label">worktool-open</span>
        </div>
        <FleetCapsule />
        {NAV.map((g) => (
          <div key={g.group}>
            <div className="spine-group">{g.group}</div>
            {g.items.map((it) => (
              <NavLink key={it.to} to={it.to} end={it.to === '/'} className={({ isActive }) => `nav${isActive ? ' active' : ''}`}>
                {it.label}
              </NavLink>
            ))}
          </div>
        ))}
        <div className="spine-foot">
          <div>管理台</div>
          <div className="mono">{ver?.version ? `server ${ver.version}` : 'server 版本未知'}</div>
          <button className="btn btn-sm btn-ghost" style={{ marginTop: 8 }} onClick={auth.signOut}>
            退出
          </button>
        </div>
      </nav>
      <div className="main">
        <header className="topbar">
          <h1>{title}</h1>
          <span className="crumb">/ {loc.pathname === '/' ? 'overview' : loc.pathname.slice(1)}</span>
          <span className="topbar-spacer" />
          {auth.unauthorized && (
            <span className="notice is-fault" style={{ marginBottom: 0 }}>
              令牌已失效
            </span>
          )}
          <ThemeToggle />
          <Jump items={flatItems} />
          <span className="kbd">⌘K</span>
          <span className="env-chip" title="同源部署:API 与页面同源">
            same-origin
          </span>
        </header>
        <main className="content">
          <Routes>
            <Route path="/" element={<Overview />} />
            <Route path="/devices" element={<Devices />} />
            <Route path="/commands" element={<Commands />} />
            <Route path="/queue" element={<Queue />} />
            <Route path="/approvals" element={<Approvals />} />
            <Route path="/cron" element={<Cron />} />
            <Route path="/batches" element={<Batches />} />
            <Route path="/callbacks" element={<Callbacks />} />
            <Route path="/logs" element={<Logs />} />
            <Route path="/capture" element={<Capture />} />
            <Route path="/settings" element={<Settings />} />
            <Route path="*" element={<NotFound />} />
          </Routes>
        </main>
      </div>
    </div>
  )
}

function NotFound() {
  return (
    <div className="ledger-empty">
      没有这一页
      <div className="hint">台账里查无此路由;用 ⌘K 跳转。</div>
    </div>
  )
}

export default function App() {
  useEffect(() => {
    // 全局兜底:未捕获的 Promise 拒绝只记日志,不中断页面
    const onRej = (e: PromiseRejectionEvent) => console.warn('unhandled rejection:', errMessage(e.reason))
    window.addEventListener('unhandledrejection', onRej)
    return () => window.removeEventListener('unhandledrejection', onRej)
  }, [])
  return (
    <HashRouter>
      <AuthProvider>
        <ToastProvider>
          <Shell />
        </ToastProvider>
      </AuthProvider>
    </HashRouter>
  )
}
