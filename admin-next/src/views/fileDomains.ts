// SR-11 外链资源域名白名单:设置页文本框 ↔ 域名集合的纯函数(解析/校验/回填)。
// 校验规则镜像服务端 server/internal/admin/file_domains.go validateFileDomain:
//   小写、[a-z0-9.-]+、不含 scheme/端口/路径/空格、长度 ≤253、≤64 个;
//   外加首尾不能是 . 或 -、不能有空标签(连续点)、单标签 ≤63、至少两段(localhost 例外)。
// 服务端是单一事实源:界面这边先拦一道(即时提示、不发必 400 的请求),服务端仍独立再校验。
// 与服务端的差别只有一处是刻意的:界面把每行先 toLowerCase(DNS 不区分大小写),服务端保持严格。

export const MAX_FILE_DOMAINS = 64
export const MAX_FILE_DOMAIN_LEN = 253
export const MAX_FILE_LABEL_LEN = 63

const DOMAIN_RE = /^[a-z0-9.-]+$/

export interface DomainLineError {
  /** 行号(1 起,按原始文本计) */
  line: number
  raw: string
  reason: string
}

export interface ParsedDomains {
  /** 去重后的域名(保持首次出现顺序) */
  domains: string[]
  errors: DomainLineError[]
}

/** 单个域名校验(入参须已 trim + 小写):合法返回 null,否则返回中文原因(与服务端 400 文案同口径)。 */
export function domainProblem(d: string): string | null {
  if (d === '') return '域名为空'
  if (d.length > MAX_FILE_DOMAIN_LEN) return `长度 ${d.length} 超过 ${MAX_FILE_DOMAIN_LEN}`
  if (!DOMAIN_RE.test(d)) return '须为小写域名([a-z0-9.-]),不含 scheme/端口/路径/空格/大写字母'
  if (d[0] === '.' || d[0] === '-' || d[d.length - 1] === '.' || d[d.length - 1] === '-')
    return '不能以 . 或 - 开头/结尾'
  for (const label of d.split('.')) {
    if (label === '') return '不能含空标签(连续的点)'
    if (label.length > MAX_FILE_LABEL_LEN) return `标签 ${label.slice(0, 24)}… 超过 ${MAX_FILE_LABEL_LEN} 字符`
  }
  // 单标签(如 com)会放行整个顶级域——一个手误等于关掉白名单;唯独本机回环名 localhost 放行(与服务端同规则,2026-11-30)
  if (!d.includes('.') && d !== 'localhost') return '单标签域名会放行整个顶级域(至少两段,如 example.com)'
  return null
}

/**
 * 多行文本 → 域名集合。逐行 trim、小写,空行跳过;非法行进 errors(整段不能保存);
 * 重复行静默合并;超过 64 个时第 65 个起进 errors(上限按去重后的数量计)。
 */
export function parseDomainLines(text: string): ParsedDomains {
  const out: ParsedDomains = { domains: [], errors: [] }
  const seen = new Set<string>()
  const lines = text.split(/\r?\n/)
  for (let i = 0; i < lines.length; i++) {
    const raw = lines[i]
    const d = raw.trim().toLowerCase()
    if (d === '') continue
    const problem = domainProblem(d)
    if (problem) {
      out.errors.push({ line: i + 1, raw: raw.trim(), reason: problem })
      continue
    }
    if (seen.has(d)) continue
    if (out.domains.length >= MAX_FILE_DOMAINS) {
      out.errors.push({ line: i + 1, raw: d, reason: `超过 ${MAX_FILE_DOMAINS} 个域名上限` })
      continue
    }
    seen.add(d)
    out.domains.push(d)
  }
  return out
}

/** 服务端列表 → 文本框内容(一行一个;空列表 = 空串)。 */
export function domainLines(rows: ReadonlyArray<{ domain: string }>): string {
  return rows.map((r) => r.domain).join('\n')
}

/** 错误行 → 界面提示文案。 */
export function describeDomainErrors(errors: readonly DomainLineError[]): string {
  return errors.map((e) => `第 ${e.line} 行「${e.raw.length > 40 ? e.raw.slice(0, 40) + '…' : e.raw}」:${e.reason}`).join(';')
}
