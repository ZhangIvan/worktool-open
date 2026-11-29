// SR-11 外链域名白名单端点:不打桩 ./client,而是打桩全局 fetch——验证真实请求形状
// (URL、方法、Bearer 头、JSON 体)与服务端错误归约(400 INVALID_FILE_DOMAIN → ApiError
// code/message 原样到界面)。endpoints.test.ts 打桩了 api() 看不到这些。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, configureAuth } from './client'
import { getFileDomains, putFileDomains } from './endpoints'

function stubFetch(body: string, status = 200) {
  const fn = vi.fn().mockImplementation(() => Promise.resolve(new Response(body, { status, headers: { 'Content-Type': 'application/json' } })))
  vi.stubGlobal('fetch', fn)
  return fn
}

beforeEach(() => {
  configureAuth(() => 'tok-admin', () => {})
  vi.useFakeTimers()
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

describe('getFileDomains:GET 请求形状与响应', () => {
  it('同源相对路径 GET、Bearer 头、无 body;响应 domains 原样返回', async () => {
    const f = stubFetch('{"domains":[{"domain":"a.com","addedBy":"admin","addedAtMs":5}],"count":1}')
    const r = await getFileDomains()
    expect(f).toHaveBeenCalledTimes(1)
    const [url, init] = f.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe('/api/v1/admin/settings/file-domains')
    expect(init.method).toBe('GET')
    expect(init.body).toBeUndefined()
    expect((init.headers as Record<string, string>)['Authorization']).toBe('Bearer tok-admin')
    expect(r.domains[0]).toEqual({ domain: 'a.com', addedBy: 'admin', addedAtMs: 5 })
  })

  it('空列表 [] 原样透传(不是 undefined,表格据此显示空态)', async () => {
    stubFetch('{"domains":[],"count":0}')
    await expect(getFileDomains()).resolves.toEqual({ domains: [], count: 0 })
  })
})

describe('putFileDomains:PUT 请求形状与错误归约', () => {
  it('PUT、Content-Type json、体为 {domains:[…]};changed/added/removed 透传', async () => {
    const f = stubFetch('{"domains":[{"domain":"b.net","addedBy":"admin","addedAtMs":9}],"count":1,"changed":true,"added":["b.net"],"removed":["a.com"]}')
    const r = await putFileDomains(['b.net'])
    const [url, init] = f.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe('/api/v1/admin/settings/file-domains')
    expect(init.method).toBe('PUT')
    expect((init.headers as Record<string, string>)['Content-Type']).toBe('application/json')
    expect(JSON.parse(String(init.body))).toEqual({ domains: ['b.net'] })
    expect(r).toMatchObject({ changed: true, added: ['b.net'], removed: ['a.com'] })
  })

  it('空数组体 = 清空白名单({"domains":[]} 不会被 query 清洗逻辑丢掉)', async () => {
    const f = stubFetch('{"domains":[],"count":0,"changed":false,"added":[],"removed":[]}')
    const r = await putFileDomains([])
    const [, init] = f.mock.calls[0] as unknown as [string, RequestInit]
    expect(String(init.body)).toBe('{"domains":[]}')
    expect(r.changed).toBe(false)
  })

  it('服务端 400 INVALID_FILE_DOMAIN → ApiError(400, code, message),界面拿到服务端原因', async () => {
    stubFetch('{"error":"INVALID_FILE_DOMAIN","message":"第 1 项 \\"https://x\\" 非法:须为小写域名"}', 400)
    const err = await putFileDomains(['https://x']).then(
      () => {
        throw new Error('expected rejection')
      },
      (e) => e,
    )
    expect(err).toBeInstanceOf(ApiError)
    expect(err).toMatchObject({ status: 400, code: 'INVALID_FILE_DOMAIN' })
    expect(err.message).toContain('非法')
  })
})
