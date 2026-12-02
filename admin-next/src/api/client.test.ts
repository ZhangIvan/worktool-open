// fetch 封装单测:全局 fetch 打桩(零真实网络),钉死 Bearer 注入、query 清洗、超时/网络错误/401 的归约,
// 以及非 2xx 响应里 error/message/detail/纯文本四路取值的优先级——这些是审计导出 401、空表 400 那类缺陷的源头。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, api, apiText, configureAuth } from './client'

function mockFetch(body: string, init: { status?: number; ok?: boolean; headers?: Record<string, string> } = {}) {
  const status = init.status ?? 200
  const headers = init.headers ?? { 'Content-Type': 'application/json' }
  // 每次调用都新建 Response:同一个 Response 的正文只能读一次,mockResolvedValue 会在第二次请求时报
  // 「Body has already been read」,那是桩的失真,不是被测代码的问题。
  const fn = vi.fn().mockImplementation(() => Promise.resolve(new Response(body, { status, headers })))
  vi.stubGlobal('fetch', fn)
  return fn
}

async function expectApiError(p: Promise<unknown>, status: number, code: string, message: string) {
  const err = await p.then(
    () => {
      throw new Error('expected rejection')
    },
    (e) => e,
  )
  expect(err).toBeInstanceOf(ApiError)
  expect(err).toMatchObject({ status, code, message })
  return err as ApiError
}

beforeEach(() => {
  configureAuth(() => null, () => {})
  vi.useFakeTimers()
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

describe('configureAuth:令牌来源与 Authorization 头', () => {
  it('默认无令牌不带 Authorization;配了来源后带 Bearer', async () => {
    const f = mockFetch('{"ok":true}')
    await api('/x')
    const h = (f.mock.calls[0] as unknown as [string, RequestInit])[1].headers as Record<string, string>
    expect(h['Authorization']).toBeUndefined()
    expect(h['Accept']).toBe('application/json')

    configureAuth(() => 'tok-1', () => {})
    await api('/x')
    const h2 = (f.mock.calls[1] as unknown as [string, RequestInit])[1].headers as Record<string, string>
    expect(h2['Authorization']).toBe('Bearer tok-1')
  })

  it('opts.bearer 覆盖来源令牌(审批决议用 approver 令牌)', async () => {
    configureAuth(() => 'admin', () => {})
    const f = mockFetch('{}')
    await api('/x', { bearer: 'approver' })
    const h = (f.mock.calls[0] as unknown as [string, RequestInit])[1].headers as Record<string, string>
    expect(h['Authorization']).toBe('Bearer approver')
  })
})

describe('query 清洗:undefined / null / 空串不进 URL,0 与 false 要进', () => {
  it('空值被剔除,其余按 String() 拼接', async () => {
    const f = mockFetch('{}')
    await api('/x', {
      query: { a: undefined, b: null, c: '', d: 0, e: false, f: 'v', g: 7 },
    })
    const url = (f.mock.calls[0] as unknown as [string])[0]
    expect(url).toBe('/x?d=0&e=false&f=v&g=7')
  })

  it('全部为空值时不带问号', async () => {
    const f = mockFetch('{}')
    await api('/x', { query: { a: undefined, b: null, c: '' } })
    expect((f.mock.calls[0] as unknown as [string])[0]).toBe('/x')
  })

  it('query 值做 URL 编码', async () => {
    const f = mockFetch('{}')
    await api('/x', { query: { q: 'a b&c' } })
    expect((f.mock.calls[0] as unknown as [string])[0]).toBe('/x?q=a+b%26c')
  })
})

describe('method / body / Content-Type', () => {
  it('默认 GET 无 body;有 body 时 JSON 序列化并带 Content-Type', async () => {
    const f = mockFetch('{}')
    await api('/x')
    let init = (f.mock.calls[0] as unknown as [string, RequestInit])[1]
    expect(init.method).toBe('GET')
    expect(init.body).toBeUndefined()
    expect((init.headers as Record<string, string>)['Content-Type']).toBeUndefined()

    await api('/x', { method: 'POST', body: { a: 1 } })
    init = (f.mock.calls[1] as unknown as [string, RequestInit])[1]
    expect(init.method).toBe('POST')
    expect(init.body).toBe('{"a":1}')
    expect((init.headers as Record<string, string>)['Content-Type']).toBe('application/json')
  })
})

describe('api():JSON 与非 JSON 正文', () => {
  it('JSON 正文解析为对象', async () => {
    mockFetch('{"a":1,"b":[2,3]}')
    await expect(api('/x')).resolves.toEqual({ a: 1, b: [2, 3] })
  })

  it('空正文返回 undefined(204 类)', async () => {
    mockFetch('')
    await expect(api('/x')).resolves.toBeUndefined()
  })

  it('非 JSON 正文原样返回字符串(不抛)', async () => {
    mockFetch('plain text', { headers: { 'Content-Type': 'text/plain' } })
    await expect(api('/x')).resolves.toBe('plain text')
  })

  it('apiText 永远返回原始文本(审计导出 jsonl/csv)', async () => {
    mockFetch('{"a":1}\n{"a":2}\n', { headers: { 'Content-Type': 'application/x-ndjson' } })
    await expect(apiText('/x')).resolves.toBe('{"a":1}\n{"a":2}\n')
  })
})

describe('401:触发 onUnauthorized 并抛 UNAUTHORIZED', () => {
  it('回调被调一次,错误形状固定', async () => {
    const onUnauth = vi.fn()
    configureAuth(() => 'expired', onUnauth)
    mockFetch('{"error":"UNAUTHORIZED"}', { status: 401 })
    await expectApiError(api('/x'), 401, 'UNAUTHORIZED', '令牌无效或已过期')
    expect(onUnauth).toHaveBeenCalledTimes(1)
  })

  it('未配置回调时不抛 TypeError', async () => {
    configureAuth(() => null, () => {})
    mockFetch('', { status: 401 })
    await expectApiError(api('/x'), 401, 'UNAUTHORIZED', '令牌无效或已过期')
  })
})

describe('非 2xx:错误归约(error / message / detail / 纯文本 四路取值)', () => {
  it('JSON 体:code 取 error,message 优先取 message', async () => {
    mockFetch('{"error":"INVALID_QUERY","message":"缺少 target","detail":"d"}', { status: 400 })
    const err = await expectApiError(api('/x'), 400, 'INVALID_QUERY', '缺少 target')
    expect(err.body).toEqual({ error: 'INVALID_QUERY', message: '缺少 target', detail: 'd' })
  })

  it('JSON 体无 message 时退到 detail', async () => {
    mockFetch('{"error":"E","detail":"det"}', { status: 422 })
    await expectApiError(api('/x'), 422, 'E', 'det')
  })

  it('JSON 体无 error 时 code 退到 HTTP_<status>;message 为空串也退到 HTTP <status>', async () => {
    mockFetch('{"message":""}', { status: 503 })
    await expectApiError(api('/x'), 503, 'HTTP_503', 'HTTP 503')
  })

  it('非 JSON 体:code=HTTP_<status>,message=正文文本,body=该文本', async () => {
    mockFetch('Bad Gateway', { status: 502, headers: { 'Content-Type': 'text/plain' } })
    const err = await expectApiError(api('/x'), 502, 'HTTP_502', 'Bad Gateway')
    expect(err.body).toBe('Bad Gateway')
  })

  it('空正文:code=HTTP_<status>,message=HTTP <status>', async () => {
    mockFetch('', { status: 500 })
    await expectApiError(api('/x'), 500, 'HTTP_500', 'HTTP 500')
  })

  it('JSON 体是数组/非对象:不崩;无 error/message/detail 可取 → code=HTTP_<status>,message=HTTP <status>', async () => {
    // 注意:数组能被 JSON.parse 解析,所以不会走「纯文本」分支;parsed 不是字符串,正文不会被当作 message。
    // 这与「非 JSON 文本」路径(正文即 message)不同——如实钉死这个差别。
    mockFetch('[1,2]', { status: 400 })
    const err = await expectApiError(api('/x'), 400, 'HTTP_400', 'HTTP 400')
    expect(err.body).toEqual([1, 2])
  })

  it('JSON 体是标量(数字/true):同样不崩,message 回退 HTTP <status>', async () => {
    mockFetch('42', { status: 400 })
    await expectApiError(api('/x'), 400, 'HTTP_400', 'HTTP 400')
  })
})

describe('超时与网络错误', () => {
  it('超时:fetch 收到 abort 后抛 ApiError(0, TIMEOUT),并清掉定时器', async () => {
    // 浏览器里 abort 时 fetch 以 DOMException(name=AbortError) 拒绝;client.ts 正是按 instanceof DOMException 判的,
    // 桩必须给同一种对象,否则会落到 NETWORK 分支(桩失真而非被测代码缺陷)。
    vi.stubGlobal(
      'fetch',
      vi.fn((_url: string, init: RequestInit) => {
        return new Promise((_res, rej) => {
          init.signal?.addEventListener('abort', () => {
            rej(new DOMException('The operation was aborted', 'AbortError'))
          })
        })
      }),
    )
    const p = api('/x', { timeoutMs: 1000 })
    // 把拒绝提前挂上处理器,避免「拒绝已发生、处理器稍后才挂」触发 Node 的 PromiseRejectionHandledWarning
    const settled = p.then(
      () => {
        throw new Error('expected rejection')
      },
      (e) => e,
    )
    await vi.advanceTimersByTimeAsync(1000)
    const err = (await settled) as ApiError
    expect(err).toBeInstanceOf(ApiError)
    expect(err).toMatchObject({ status: 0, code: 'TIMEOUT', message: '请求超时(15s)' })
    expect(vi.getTimerCount()).toBe(0)
  })

  it('abort 之外以 AbortError 名字拒绝的普通 Error(非 DOMException)→ 按网络错误处理(如实断言现有判定)', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn((_url: string, init: RequestInit) => {
        return new Promise((_res, rej) => {
          init.signal?.addEventListener('abort', () => {
            const e = new Error('aborted')
            e.name = 'AbortError'
            rej(e)
          })
        })
      }),
    )
    const settled = api('/x', { timeoutMs: 500 }).then(
      () => {
        throw new Error('expected rejection')
      },
      (e) => e,
    )
    await vi.advanceTimersByTimeAsync(500)
    await expect(settled).resolves.toMatchObject({ status: 0, code: 'NETWORK' })
  })

  it('网络错误(非 abort):ApiError(0, NETWORK),消息含原因', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')))
    const err = await expectApiError(api('/x'), 0, 'NETWORK', '网络错误:TypeError: Failed to fetch')
    expect(err.message).toContain('Failed to fetch')
  })

  it('成功请求完成后清掉超时定时器(不泄漏)', async () => {
    mockFetch('{"ok":true}')
    await api('/x', { timeoutMs: 1000 })
    expect(vi.getTimerCount()).toBe(0)
  })
})

describe('opts.headers:额外请求头并入默认头(乐观锁 If-Match 用)', () => {
  it('If-Match 与 Accept/Authorization/Content-Type 同在,且能覆盖同名默认头', async () => {
    const f = mockFetch('{"ok":true}', { status: 200 })
    configureAuth(() => 'tok', () => {})
    await api('/batches/b/rows/r', { method: 'PUT', body: { a: 1 }, headers: { 'If-Match': 'rev-1', Accept: 'text/plain' } })
    const h = (f.mock.calls[0] as unknown as [string, RequestInit])[1].headers as Record<string, string>
    expect(h['If-Match']).toBe('rev-1')
    expect(h['Authorization']).toBe('Bearer tok')
    expect(h['Content-Type']).toBe('application/json')
    expect(h['Accept']).toBe('text/plain')
  })
  it('DELETE 无 body 时不带 Content-Type,仅 If-Match', async () => {
    const f = mockFetch('', { status: 200 })
    configureAuth(() => 'tok', () => {})
    await api('/batches/b/rows/r', { method: 'DELETE', headers: { 'If-Match': 'rev-2' } })
    const h = (f.mock.calls[0] as unknown as [string, RequestInit])[1].headers as Record<string, string>
    expect(h['If-Match']).toBe('rev-2')
    expect(h['Content-Type']).toBeUndefined()
  })
})
