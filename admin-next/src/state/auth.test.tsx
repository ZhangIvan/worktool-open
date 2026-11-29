// 深链吸收(#token=…&approver=…)单测:auth.tsx 的 absorbDeepLink 以 window.location.hash 为唯一输入输出,
// 此前是 Provider 内部闭包、无法直接触达;5da1aff 之后只为可测加了 export(行为未动)。
// 分两层:纯函数面(取值 + 地址栏抹除)与 Provider 面(落盘 + signedIn)。
// 畸形百分号编码的现状如实在此钉住:未捕获 URIError —— 疑似缺陷,本批不改实现。
import { render, renderHook, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AuthProvider, absorbDeepLink, useAuth } from './auth'

function Probe() {
  const a = useAuth()
  return <span data-testid="signed">{a.signedIn ? 'in' : 'out'}</span>
}

function renderAuth() {
  return render(
    <AuthProvider>
      <Probe />
    </AuthProvider>,
  )
}

let errSpy: ReturnType<typeof vi.spyOn>
beforeEach(() => {
  window.location.hash = ''
  // 畸形深链用例里 React 会把「未捕获错误」打到 console.error;用例只关心行为,静音之。
  errSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
})
afterEach(() => {
  errSpy.mockRestore()
  window.location.hash = ''
})

describe('absorbDeepLink:取值与地址栏抹除(纯函数面)', () => {
  it('无片段:返回空对象,地址栏不动', () => {
    window.location.hash = ''
    expect(absorbDeepLink()).toEqual({})
    expect(window.location.hash).toBe('')
  })

  it('片段里没有 token/approver(如 HashRouter 的路由片段):返回空对象,片段原样保留', () => {
    window.location.hash = '#/queue?x=1'
    expect(absorbDeepLink()).toEqual({})
    expect(window.location.hash).toBe('#/queue?x=1')
  })

  it('#token=abc → admin=abc,片段被抹掉(hash 读回空串,href 只剩一个空 #)', () => {
    window.location.hash = '#token=abc'
    expect(absorbDeepLink()).toEqual({ admin: 'abc' })
    expect(window.location.hash).toBe('')
    expect(window.location.href).toBe('http://localhost:3000/#')
  })

  it('值经 decodeURIComponent:a%20b%2Fc → "a b/c"', () => {
    window.location.hash = '#token=a%20b%2Fc&approver=%E5%AE%A1'
    expect(absorbDeepLink()).toEqual({ admin: 'a b/c', approver: '审' })
  })

  it('token 与 approver 同在:两者都取到;令牌值已抹除,但分隔符残留为 "#&"(如实钉现状)', () => {
    window.location.hash = '#token=abc&approver=apv'
    expect(absorbDeepLink()).toEqual({ admin: 'abc', approver: 'apv' })
    expect(window.location.hash).toBe('#&')
    expect(window.location.href).not.toContain('abc')
    expect(window.location.href).not.toContain('apv')
  })

  it('approver 在前、token 在后:两者都取到;只带 approver 时 admin 键不存在', () => {
    window.location.hash = '#approver=apv&token=abc'
    expect(absorbDeepLink()).toEqual({ admin: 'abc', approver: 'apv' })

    window.location.hash = '#approver=apv'
    expect(absorbDeepLink()).toEqual({ approver: 'apv' })
    expect(window.location.hash).toBe('')
  })

  it('值只取到第一个 &(其余参数保留在片段里);挂在路由片段后的 &token= 同样吸收', () => {
    window.location.hash = '#token=abc&tab=2'
    expect(absorbDeepLink()).toEqual({ admin: 'abc' })
    expect(window.location.hash).toBe('#&tab=2')

    window.location.hash = '#/queue&token=abc'
    expect(absorbDeepLink()).toEqual({ admin: 'abc' })
    expect(window.location.hash).toBe('#/queue&')
  })

  it('键名须紧跟 # 或 &(#xtoken= 不匹配);token= 后为空也不匹配', () => {
    window.location.hash = '#xtoken=abc'
    expect(absorbDeepLink()).toEqual({})
    expect(window.location.hash).toBe('#xtoken=abc')

    window.location.hash = '#token=&approver=apv'
    expect(absorbDeepLink()).toEqual({ approver: 'apv' })
    expect(window.location.hash).toBe('#token=&')
  })

  it('同键多次出现:取第一个并只抹第一个', () => {
    window.location.hash = '#token=first&token=second'
    expect(absorbDeepLink()).toEqual({ admin: 'first' })
    expect(window.location.hash).toBe('#&token=second')
  })
})

describe('absorbDeepLink:畸形百分号编码(如实钉现状,疑似缺陷未改)', () => {
  it('#token=abc% → decodeURIComponent 抛 URIError,且地址栏不被清理(异常先于抹除发生)', () => {
    window.location.hash = '#token=abc%'
    expect(() => absorbDeepLink()).toThrow(URIError)
    expect(window.location.hash).toBe('#token=abc%')
  })

  it('token 合法、approver 畸形:token 已从地址栏抹掉却没交给调用方 —— 这次深链半途而废,令牌丢失', () => {
    window.location.hash = '#token=ok&approver=%E0%A4%A'
    expect(() => absorbDeepLink()).toThrow(URIError)
    expect(window.location.hash).toBe('#&approver=%E0%A4%A')
  })
})

describe('AuthProvider:挂载期吸收深链并落盘', () => {
  it('#token=abc&approver=apv → localStorage 两键落库、signedIn=true、地址栏抹除', () => {
    window.location.hash = '#token=abc&approver=apv'
    renderAuth()
    expect(localStorage.getItem('wt-next.adminToken')).toBe('abc')
    expect(localStorage.getItem('wt-next.approverToken')).toBe('apv')
    expect(screen.getByTestId('signed').textContent).toBe('in')
    expect(window.location.hash).toBe('#&')
  })

  it('无片段:不写 localStorage,保持未登录,地址栏不动', () => {
    renderAuth()
    expect(localStorage.getItem('wt-next.adminToken')).toBeNull()
    expect(localStorage.getItem('wt-next.approverToken')).toBeNull()
    expect(screen.getByTestId('signed').textContent).toBe('out')
    expect(window.location.hash).toBe('')
  })

  it('只吸收一次:挂载后再改地址栏不会重新吸收', () => {
    renderAuth()
    window.location.hash = '#token=later'
    expect(localStorage.getItem('wt-next.adminToken')).toBeNull()
    expect(screen.getByTestId('signed').textContent).toBe('out')
  })

  it('畸形深链(#token=abc%):挂载期 effect 抛 URIError 且没有错误边界接住 → React 卸载整棵树(白屏),令牌未落盘', () => {
    window.location.hash = '#token=abc%'
    expect(() => renderAuth()).toThrow(URIError)
    expect(document.body.textContent).toBe('')
    expect(localStorage.getItem('wt-next.adminToken')).toBeNull()
    expect(window.location.hash).toBe('#token=abc%')
  })
})

describe('useAuth:Provider 外使用', () => {
  it('抛错而不是静默返回空对象', () => {
    expect(() => renderHook(() => useAuth())).toThrow(/AuthProvider/)
    expect(errSpy).toHaveBeenCalled()
  })
})
