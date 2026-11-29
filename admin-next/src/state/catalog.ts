// 指令目录上下文:编号 → 中文名/分组/风险/必填参数。
// 唯一契约源 = GET /api/v1/admin/catalog(服务端权威,53 条 + 状态/风险官方中文图例)。
// 原则:界面上任何指令编号都伴随中文名;状态与风险用图例中文,不裸英文码。
import { useEffect, useState } from 'react'
import { api } from '../api/client'

export interface CatalogItem {
  type: number
  name: string
  group?: string
  risk?: string
  required?: string[]
  example?: Record<string, unknown>
  status?: string
  rawMsg?: string
  runtimeAvailable?: boolean
  runtimeReason?: string
  [k: string]: unknown
}

export interface CatalogData {
  commands: CatalogItem[]
  byType: Map<number, CatalogItem>
  /** 服务端官方中文图例:queued → 已入队(待会话投递) 等 */
  statusLegend: Record<string, string>
  riskLegend: Record<string, string>
}

let cache: CatalogData | null = null
let inflight: Promise<CatalogData> | null = null

export async function loadCatalog(): Promise<CatalogData> {
  if (cache) return cache
  if (inflight) return inflight
  const p = api<{ commands: CatalogItem[]; statusLegend?: Record<string, string>; riskLegend?: Record<string, string> }>(
    '/api/v1/admin/catalog',
  ).then((raw) => {
    const commands = raw.commands ?? []
    const byType = new Map<number, CatalogItem>()
    for (const c of commands) byType.set(Number(c.type), c)
    cache = {
      commands,
      byType,
      statusLegend: raw.statusLegend ?? {},
      riskLegend: raw.riskLegend ?? {},
    }
    return cache
  })
  inflight = p
  // 失败(网络/非 2xx/正文解析抛错)就清掉 in-flight,否则页面生命周期内永远沿用它拒绝、永不重试。
  // 成功时 cache 已落位,后续调用走首行返回;错误仍原样交给调用方处理,这里只负责清引用。
  void p.catch(() => {
    if (inflight === p) inflight = null
  })
  return p
}

/** 组件钩子:目录就绪前返回 null(视图各自给降级显示) */
export function useCatalog(): CatalogData | null {
  const [cat, setCat] = useState<CatalogData | null>(cache)
  useEffect(() => {
    if (!cache) loadCatalog().then(setCat).catch(() => setCat(null))
  }, [])
  return cat
}

/** "发送文本消息"(未知编号返回 null,由调用方降级为编号本身) */
export function cmdName(cat: CatalogData | null, type: number | undefined | null): string | null {
  if (type === undefined || type === null) return null
  return cat?.byType.get(Number(type))?.name ?? null
}

/** 编号成对标签:"发送文本消息 203" */
export function cmdLabel(cat: CatalogData | null, type: number | undefined | null): string {
  if (type === undefined || type === null) return '—'
  const name = cmdName(cat, type)
  return name ? `${name} ${type}` : String(type)
}

/** 风险中文:L2 → "高风险" 简短版 */
export function riskText(cat: CatalogData | null, risk: string | undefined): string {
  if (!risk) return '—'
  const legend = cat?.riskLegend?.[risk]
  if (!legend) return risk
  // 图例是完整句("高风险（群解散/删联系人/清缓存等，需独立审批）"),取括号前主干。
  // 服务端图例用全角括号,此前只切半角 "(" → 生产上根本不截断,风险列整句输出;两种都认。
  return legend.split(/[（(]/)[0]
}

/** 状态中文:queued → 已入队（待会话投递） */
export function stateText(cat: CatalogData | null, state: string | undefined | null): string {
  if (!state) return '—'
  const hit = cat?.statusLegend?.[state]
  if (hit) return hit
  // 目录未就绪时的兜底。服务端 statusLegend(console.go handleCatalog)的 8 个状态词逐词照抄其措辞,
  // 保证目录就绪前后文案一致、不裸露英文;其余为目录外状态词的兼容翻译。
  const fallback: Record<string, string> = {
    queued: '已入队（待会话投递）', dispatched: '已下发（待回执）',
    succeeded: '成功', failed: '失败', expired: '超期',
    rejected: '拒收', execution_unknown: '结果未知（对账中）',
    awaiting_approval: '待审批（L2）',
    created: '已创建', dispatching: '下发中', running: '执行中',
    approved: '已批准', pending: '待审批',
    dead: '死信', delivered: '已投递', retrying: '重试中', timeout: '超时',
  }
  return fallback[state] ?? state
}

/** 必填参数提示:titleList, receivedContent */
export function requiredText(cat: CatalogData | null, type: number | undefined | null): string {
  if (type === undefined || type === null) return ''
  const req = cat?.byType.get(Number(type))?.required
  return Array.isArray(req) && req.length > 0 ? req.join(', ') : ''
}
