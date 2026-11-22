// fetch 封装:Bearer 鉴权、超时、结构化错误、401 回调。
// 纪律与单文件版一致:全部同源相对路径,零外联。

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

export async function api<T = unknown>(path: string, opts: RequestOptions = {}): Promise<T> {
  const token = opts.bearer ?? tokenSource()
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (token) headers['Authorization'] = `Bearer ${token}`
  if (opts.body !== undefined) headers['Content-Type'] = 'application/json'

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
  let parsed: unknown = undefined
  if (text) {
    try {
      parsed = JSON.parse(text)
    } catch {
      parsed = text
    }
  }

  if (!res.ok) {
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
  return parsed as T
}
