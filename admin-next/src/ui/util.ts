// 展示层小工具:时间、时长、状态映射。
export function fmtMs(ms?: number | null): string {
  if (!ms) return '—'
  const d = new Date(ms)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

export function ago(ms?: number | null): string {
  if (!ms) return '—'
  const s = Math.max(0, Math.floor((Date.now() - ms) / 1000))
  if (s < 60) return `${s}s 前`
  if (s < 3600) return `${Math.floor(s / 60)}m 前`
  if (s < 86400) return `${Math.floor(s / 3600)}h 前`
  return `${Math.floor(s / 86400)}d 前`
}

export function pct(x: number, digits = 1): string {
  return `${(x * 100).toFixed(digits)}%`
}

/** 指令状态 → 徽记色系(发生=实墨;排队/未知=描边) */
export function stateGlyph(state?: string): { cls: string; label: string } {
  const s = (state ?? '').toLowerCase()
  if (['succeeded', 'ok', 'delivered', 'active', 'online', 'approved'].includes(s))
    return { cls: 'is-ok t-ok', label: state ?? '—' }
  if (['failed', 'rejected', 'dead', 'error', 'timeout', 'revoked'].includes(s))
    return { cls: 'is-fault t-fault', label: state ?? '—' }
  if (['pending', 'paused', 'retrying', 'waiting'].includes(s))
    return { cls: 'is-warn t-warn', label: state ?? '—' }
  if (['dispatching', 'running', 'executing', 'sent'].includes(s))
    return { cls: 'is-run t-run', label: state ?? '—' }
  if (['queued', 'created', 'not_run', 'unknown', ''].includes(s))
    return { cls: 'is-idle t-idle', label: state || '—' }
  return { cls: 'is-idle t-idle', label: state ?? '—' }
}

export const RISK_LABEL: Record<string, string> = {
  L0: 'L0 只读',
  L1: 'L1 白名单',
  L2: 'L2 审批',
  L3: 'L3 高危',
}

export function riskLabel(r?: string): string {
  if (!r) return '—'
  return RISK_LABEL[r.toUpperCase()] ?? r
}

export function shortId(id?: string, head = 8): string {
  if (!id) return '—'
  return id.length <= head + 4 ? id : `${id.slice(0, head)}…`
}

export function errMessage(e: unknown): string {
  if (e instanceof Error) return e.message
  return String(e)
}
