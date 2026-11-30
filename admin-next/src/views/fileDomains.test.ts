// SR-11 外链域名白名单的纯函数单测:多行文本解析(trim/小写/空行/去重/上限)、与服务端同规则的校验
// (scheme/端口/路径/空格/首尾 ./连续点/长度/标签)、列表回填与错误文案。
import { describe, expect, it } from 'vitest'
import { MAX_FILE_DOMAINS, describeDomainErrors, domainLines, domainProblem, parseDomainLines } from './fileDomains'

describe('domainProblem:与服务端 validateFileDomain 同规则', () => {
  it('合法:多级域、localhost、IPv4 形态、punycode、253 字符(多标签拼)、63 字符标签', () => {
    expect(domainProblem('cdn.example.com')).toBeNull()
    expect(domainProblem('localhost')).toBeNull()
    expect(domainProblem('127.0.0.1')).toBeNull()
    expect(domainProblem('xn--fsq.com')).toBeNull()
    const l253 = ['b'.repeat(63), 'b'.repeat(63), 'b'.repeat(62), 'b'.repeat(62)].join('.')
    expect(l253).toHaveLength(253)
    expect(domainProblem(l253)).toBeNull()
    expect(domainProblem('c'.repeat(63) + '.com')).toBeNull()
  })

  it('含 scheme / 端口 / 路径 / 空格 / 下划线 / 大写 都拒绝', () => {
    expect(domainProblem('https://example.com/x.pdf')).toMatch(/小写域名/)
    expect(domainProblem('example.com:8443')).toMatch(/端口/)
    expect(domainProblem('example.com/path')).toMatch(/端口/)
    expect(domainProblem('exa mple.com')).toMatch(/空格/)
    expect(domainProblem('ex_ample.com')).toMatch(/小写域名/)
    expect(domainProblem('EXAMPLE.com')).toMatch(/大写/)
  })

  it('首尾 . 或 -、连续点、空串、超 253、标签超 63 拒绝,原因可读', () => {
    expect(domainProblem('')).toBe('域名为空')
    expect(domainProblem('-bad.com')).toMatch(/开头\/结尾/)
    expect(domainProblem('bad.com.')).toMatch(/开头\/结尾/)
    expect(domainProblem('.bad.com')).toMatch(/开头\/结尾/)
    expect(domainProblem('bad..com')).toMatch(/连续的点/)
    const l254 = ['a'.repeat(63), 'a'.repeat(63), 'a'.repeat(63), 'a'.repeat(62)].join('.')
    expect(domainProblem(l254)).toBe('长度 254 超过 253')
    expect(domainProblem('d'.repeat(64) + '.com')).toMatch(/超过 63 字符/)
  })

  it('单标签(com / internal)会放行整个顶级域 → 拒绝;localhost 例外(2026-11-30 独立审计)', () => {
    expect(domainProblem('com')).toMatch(/单标签/)
    expect(domainProblem('internal')).toMatch(/单标签/)
    expect(domainProblem('localhost')).toBeNull()
  })
})

describe('parseDomainLines:文本框 → 域名集合', () => {
  it('逐行 trim + 小写;空行跳过;CRLF 与首尾空白无关', () => {
    const p = parseDomainLines('\r\n  CDN.Example.COM  \r\n\r\n static.example.net\n\n')
    expect(p.domains).toEqual(['cdn.example.com', 'static.example.net'])
    expect(p.errors).toEqual([])
  })

  it('重复行静默合并(保持首次出现顺序)', () => {
    const p = parseDomainLines('b.com\na.com\nb.com\nA.COM')
    expect(p.domains).toEqual(['b.com', 'a.com'])
    expect(p.errors).toEqual([])
  })

  it('非法行进 errors 并带原始行号(行号按原文计,空行也占行);合法行照常进集合', () => {
    const p = parseDomainLines('ok.example.com\n\nhttps://bad.example.com/x.pdf\nexa mple.com\n')
    expect(p.domains).toEqual(['ok.example.com'])
    expect(p.errors.map((e) => [e.line, e.raw])).toEqual([
      [3, 'https://bad.example.com/x.pdf'],
      [4, 'exa mple.com'],
    ])
    expect(p.errors[0].reason).toMatch(/小写域名/)
  })

  it('超过 64 个:第 65 个起进 errors,前 64 个进集合', () => {
    const lines = Array.from({ length: MAX_FILE_DOMAINS + 2 }, (_, i) => `d${i}.com`)
    const p = parseDomainLines(lines.join('\n'))
    expect(p.domains).toHaveLength(MAX_FILE_DOMAINS)
    expect(p.errors).toHaveLength(2)
    expect(p.errors[0].line).toBe(MAX_FILE_DOMAINS + 1)
    expect(p.errors[0].reason).toMatch(/64/)
  })

  it('重复行不占上限名额:[x,x,再 63 个] 恰 64 全合法;再 64 个则第 65 个超限', () => {
    const many = (n: number) => Array.from({ length: n }, (_, i) => `n${i}.com`)
    const ok = parseDomainLines(['dup.com', 'dup.com', ...many(63)].join('\n'))
    expect(ok.errors).toEqual([])
    expect(ok.domains).toHaveLength(MAX_FILE_DOMAINS)
    const over = parseDomainLines(['dup.com', 'dup.com', ...many(64)].join('\n'))
    expect(over.domains).toHaveLength(MAX_FILE_DOMAINS)
    expect(over.errors).toHaveLength(1)
    expect(over.errors[0].raw).toBe('n63.com')
  })

  it('空文本 → 空集合无错误(整体替换语义下 = 清空)', () => {
    expect(parseDomainLines('')).toEqual({ domains: [], errors: [] })
    expect(parseDomainLines('  \n \n')).toEqual({ domains: [], errors: [] })
  })
})

describe('domainLines / describeDomainErrors', () => {
  it('列表 → 一行一个;空列表 → 空串', () => {
    expect(domainLines([{ domain: 'a.com' }, { domain: 'b.com' }])).toBe('a.com\nb.com')
    expect(domainLines([])).toBe('')
  })

  it('错误文案含行号与原因,超长原文截断', () => {
    const s = describeDomainErrors([
      { line: 2, raw: 'https://x', reason: '含 scheme' },
      { line: 7, raw: 'z'.repeat(60), reason: '太长' },
    ])
    expect(s).toContain('第 2 行「https://x」:含 scheme')
    expect(s).toContain('第 7 行「' + 'z'.repeat(40) + '…」:太长')
    expect(s).not.toContain('z'.repeat(41))
    expect(describeDomainErrors([])).toBe('')
  })
})
