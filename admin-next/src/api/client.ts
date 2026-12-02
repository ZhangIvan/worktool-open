// fetch 封装:Bearer 鉴权、超时、结构化错误、401 回调。
// 全部同源相对路径,无外部请求。
// 2026-11-27:请求与错误处理收敛到 sendText(返回响应正文文本),api() 在其上解 JSON,
// apiText() 原样返回文本——审计导出等非 JSON 响应必须经它取(鉴权只认 Authorization 头,
// 浏览器原生 <a href> 下载带不上令牌,此前恒 401)。

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly body?: unknown,
  ) {
    super(message)
    this.name = 'ApiError'
  }
}

export type TokenSource = () => string | null

let tokenSource: TokenSource = () => null
let onUnauthorized: (() => void) | null = null

export function configureAuth(source: TokenSource, unauthorized: () => void) {
  tokenSource = source
  onUnauthorized = unauthorized
}

export interface RequestOptions {
  method?: string
  body?: unknown
  /** 覆盖 Bearer(审批决议需 approver 令牌) */
  bearer?: string
  timeoutMs?: number
  query?: Record<string, unknown>
  /** 额外请求头(如乐观锁 If-Match);覆盖同名默认头。 */
  headers?: Record<string, string>
}

function buildUrl(path: string, query?: RequestOptions['query']): string {
  if (!query) return path
  const qs = new URLSearchParams()
  for (const [k, v] of Object.entries(query)) {
    if (v !== undefined && v !== null && v !== '') qs.set(k, String(v))
  }
  const s = qs.toString()
  return s ? `${path}?${s}` : path
}

async function sendText(path: string, opts: RequestOptions = {}): Promise<string> {
  const token = opts.bearer ?? tokenSource()
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (token) headers['Authorization'] = `Bearer ${token}`
  if (opts.body !== undefined) headers['Content-Type'] = 'application/json'
  if (opts.headers) Object.assign(headers, opts.headers)

  const ctrl = new AbortController()
  const timer = setTimeout(() => ctrl.abort(), opts.timeoutMs ?? 15000)
  let res: Response
  try {
    res = await fetch(buildUrl(path, opts.query), {
      method: opts.method ?? 'GET',
      headers,
      body: opts.body === undefined ? undefined : JSON.stringify(opts.body),
      signal: ctrl.signal,
    })
  } catch (err) {
    if (err instanceof DOMException && err.name === 'AbortError') {
      throw new ApiError(0, 'TIMEOUT', '请求超时(15s)')
    }
    throw new ApiError(0, 'NETWORK', `网络错误:${String(err)}`)
  } finally {
    clearTimeout(timer)
  }

  if (res.status === 401) {
    onUnauthorized?.()
    throw new ApiError(401, 'UNAUTHORIZED', '令牌无效或已过期')
  }

  const text = await res.text()

  if (!res.ok) {
    let parsed: unknown = undefined
    if (text) {
      try {
        parsed = JSON.parse(text)
      } catch {
        parsed = text
      }
    }
    const obj = (parsed ?? {}) as Record<string, unknown>
    const code = typeof obj.error === 'string' ? obj.error : `HTTP_${res.status}`
    const msg =
      typeof obj.message === 'string' && obj.message
        ? obj.message
        : typeof obj.detail === 'string' && obj.detail
          ? obj.detail
          : typeof parsed === 'string' && parsed
            ? parsed
            : `HTTP ${res.status}`
    throw new ApiError(res.status, code, msg, parsed)
  }
  return text
}

export async function api<T = unknown>(path: string, opts: RequestOptions = {}): Promise<T> {
  const text = await sendText(path, opts)
  if (!text) return undefined as T
  try {
    return JSON.parse(text) as T
  } catch {
    return text as unknown as T
  }
}

/** 同鉴权、同错误口径,返回原始正文(非 JSON 响应:审计导出 jsonl/csv)。 */
export async function apiText(path: string, opts: RequestOptions = {}): Promise<string> {
  return sendText(path, opts)
}
