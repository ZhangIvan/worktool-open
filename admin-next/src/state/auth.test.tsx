// 深链吸收(#token=…&approver=…)单测:auth.tsx 的 absorbDeepLink 以 window.location.hash 为唯一输入输出,
// 此前是 Provider 内部闭包、无法直接触达;5da1aff 之后只为可测加了 export。
// 分两层:纯函数面(取值 + 地址栏抹除)与 Provider 面(落盘 + signedIn)。
// 畸形百分号编码:按「该字段缺席」处理,其余字段照常吸收并落盘,地址栏照常清理(此前是未捕获 URIError → 白屏)。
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
  // console.error 一律静音:用例只关心行为;若畸形深链再让 React 卸树,这里会吞掉噪音但断言仍会失败。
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

  it('#token=abc → admin=abc,片段被抹掉(hash 读回空串,href 不含令牌)', () => {
    window.location.hash = '#token=abc'
    expect(absorbDeepLink()).toEqual({ admin: 'abc' })
    expect(window.location.hash).toBe('')
    expect(window.location.href).not.toContain('abc')
  })

  it('值经 decodeURIComponent:a%20b%2Fc → "a b/c"', () => {
    window.location.hash = '#token=a%20b%2Fc&approver=%E5%AE%A1'
    expect(absorbDeepLink()).toEqual({ admin: 'a b/c', approver: '审' })
  })

  it('token 与 approver 同在:两者都取到;令牌值与残留分隔符一并清掉(不再留 "#&")', () => {
    window.location.hash = '#token=abc&approver=apv'
    expect(absorbDeepLink()).toEqual({ admin: 'abc', approver: 'apv' })
    expect(window.location.hash).toBe('')
    expect(window.location.href).not.toContain('abc')
    expect(window.location.href).not.toContain('apv')
    expect(window.location.href).not.toContain('&')
  })

  it('approver 在前、token 在后:两者都取到;只带 approver 时 admin 键不存在', () => {
    window.location.hash = '#approver=apv&token=abc'
    expect(absorbDeepLink()).toEqual({ admin: 'abc', approver: 'apv' })
    expect(window.location.hash).toBe('')

    window.location.hash = '#approver=apv'
    expect(absorbDeepLink()).toEqual({ approver: 'apv' })
    expect(window.location.hash).toBe('')
  })

  it('值只取到第一个 &(其余参数保留在片段里);挂在路由片段后的 &token= 同样吸收;残留分隔符清掉', () => {
    window.location.hash = '#token=abc&tab=2'
    expect(absorbDeepLink()).toEqual({ admin: 'abc' })
    expect(window.location.hash).toBe('#tab=2')

    window.location.hash = '#/queue&token=abc'
    expect(absorbDeepLink()).toEqual({ admin: 'abc' })
    expect(window.location.hash).toBe('#/queue')

    // 挂在路由片段后的 &approver=:结尾的 & 同样不留
    window.location.hash = '#/queue&approver=apv'
    expect(absorbDeepLink()).toEqual({ approver: 'apv' })
    expect(window.location.hash).toBe('#/queue')
  })

  it('键名须紧跟 # 或 &(#xtoken= 不匹配);token= 后为空也不匹配(空 token= 原样留着,只清掉被吸收字段留下的 &)', () => {
    window.location.hash = '#xtoken=abc'
    expect(absorbDeepLink()).toEqual({})
    expect(window.location.hash).toBe('#xtoken=abc')

    window.location.hash = '#token=&approver=apv'
    expect(absorbDeepLink()).toEqual({ approver: 'apv' })
    expect(window.location.hash).toBe('#token=')
  })

  it('同键多次出现:取第一个并只抹第一个', () => {
    window.location.hash = '#token=first&token=second'
    expect(absorbDeepLink()).toEqual({ admin: 'first' })
    expect(window.location.hash).toBe('#token=second')
  })
})

describe('absorbDeepLink:畸形百分号编码 → 该字段缺席、其余照常、地址栏照常清理', () => {
  it('#token=abc% → admin 键不存在(不抛),地址栏照常清干净', () => {
    window.location.hash = '#token=abc%'
    expect(absorbDeepLink()).toEqual({})
    expect(window.location.hash).toBe('')
  })

  it('token 合法、approver 畸形:token 照常交出,approver 键不存在,地址栏清干净', () => {
    window.location.hash = '#token=ok&approver=%E0%A4%A'
    expect(absorbDeepLink()).toEqual({ admin: 'ok' })
    expect(window.location.hash).toBe('')
  })

  it('token 畸形、approver 合法:approver 照常交出,admin 键不存在', () => {
    window.location.hash = '#token=%E0%A4%A&approver=apv'
    expect(absorbDeepLink()).toEqual({ approver: 'apv' })
    expect(window.location.hash).toBe('')
  })

  it('两个都畸形:返回空对象,地址栏照样清干净(没有可吸收的字段,也不留下残骸)', () => {
    window.location.hash = '#token=a%&approver=b%'
    expect(absorbDeepLink()).toEqual({})
    expect(window.location.hash).toBe('')
  })

  it('只有畸形字段时也不抛:挂在路由片段后的形态', () => {
    window.location.hash = '#/queue&token=100%'
    expect(absorbDeepLink()).toEqual({})
    expect(window.location.hash).toBe('#/queue')
  })
})

describe('AuthProvider:挂载期吸收深链并落盘', () => {
  it('#token=abc&approver=apv → localStorage 两键落库、signedIn=true、地址栏抹除', () => {
    window.location.hash = '#token=abc&approver=apv'
    renderAuth()
    expect(localStorage.getItem('wt-next.adminToken')).toBe('abc')
    expect(localStorage.getItem('wt-next.approverToken')).toBe('apv')
    expect(screen.getByTestId('signed').textContent).toBe('in')
    expect(window.location.hash).toBe('')
    expect(window.location.href).not.toContain('abc')
    expect(window.location.href).not.toContain('&')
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

  it('畸形深链(#token=abc%):不抛、树完好(Probe 仍在)、令牌不落盘、地址栏清干净', () => {
    window.location.hash = '#token=abc%'
    expect(() => renderAuth()).not.toThrow()
    expect(screen.getByTestId('signed').textContent).toBe('out')
    expect(localStorage.getItem('wt-next.adminToken')).toBeNull()
    expect(window.location.hash).toBe('')
    expect(errSpy).not.toHaveBeenCalled()
  })

  it('token 合法、approver 畸形:admin 落盘并登录,approver 不落盘,地址栏清干净(深链不再半途而废)', () => {
    window.location.hash = '#token=good&approver=%E0%A4%A'
    renderAuth()
    expect(localStorage.getItem('wt-next.adminToken')).toBe('good')
    expect(localStorage.getItem('wt-next.approverToken')).toBeNull()
    expect(screen.getByTestId('signed').textContent).toBe('in')
    expect(window.location.hash).toBe('')
    expect(errSpy).not.toHaveBeenCalled()
  })
})

describe('useAuth:Provider 外使用', () => {
  it('抛错而不是静默返回空对象', () => {
    expect(() => renderHook(() => useAuth())).toThrow(/AuthProvider/)
    expect(errSpy).toHaveBeenCalled()
  })
})
