// 展示层小工具单测:时间格式化受时区影响,这里用本地时间构造 Date 再断言(与 fmtMs 同一口径),
// 并用假时间钉死 ago() 的分档边界。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ago, errMessage, fmtMs, pct, riskLabel, shortId, stateGlyph } from './util'

describe('fmtMs:毫秒时间戳 → 本地时间字符串', () => {
  it('正常值按 YYYY-MM-DD HH:mm:ss 输出(用本地时间构造,不受运行机时区影响)', () => {
    const d = new Date(2026, 10, 28, 9, 5, 3) // 2026-11-28 09:05:03 本地
    expect(fmtMs(d.getTime())).toBe('2026-11-28 09:05:03')
  })

  it('空值族(undefined / null / 0 / NaN)一律返回「—」', () => {
    expect(fmtMs(undefined)).toBe('—')
    expect(fmtMs(null)).toBe('—')
    expect(fmtMs(0)).toBe('—') // 0 被 !ms 吞掉:时间戳 0(1970) 也显示「—」,与现实现一致
    expect(fmtMs(Number.NaN)).toBe('—')
  })

  it('个位数月/日/时/分/秒补零', () => {
    const d = new Date(2026, 0, 5, 3, 4, 5) // 2026-01-05 03:04:05
    expect(fmtMs(d.getTime())).toBe('2026-01-05 03:04:05')
  })

  it('负数时间戳(1970 前)不返回「—」,照常格式化', () => {
    const d = new Date(1969, 11, 31, 23, 59, 59)
    const out = fmtMs(d.getTime())
    expect(out).not.toBe('—')
    expect(out).toMatch(/^1969-12-31 23:59:59$/)
  })
})

describe('ago:相对时间分档(假时间钉死 Date.now)', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date(2026, 10, 28, 12, 0, 0))
  })
  afterEach(() => {
    vi.useRealTimers()
  })

  it('空值返回「—」', () => {
    expect(ago(undefined)).toBe('—')
    expect(ago(null)).toBe('—')
    expect(ago(0)).toBe('—')
  })

  it('秒/分/时/天四档的边界值', () => {
    const now = Date.now()
    expect(ago(now)).toBe('0s 前')
    expect(ago(now - 59_000)).toBe('59s 前')
    expect(ago(now - 60_000)).toBe('1m 前')
    expect(ago(now - 3_599_000)).toBe('59m 前')
    expect(ago(now - 3_600_000)).toBe('1h 前')
    expect(ago(now - 86_399_000)).toBe('23h 前')
    expect(ago(now - 86_400_000)).toBe('1d 前')
    expect(ago(now - 7 * 86_400_000)).toBe('7d 前')
  })

  it('未来时间(时钟漂移)不出现负数,钳到 0s', () => {
    expect(ago(Date.now() + 100_000)).toBe('0s 前')
  })

  it('向下取整而非四舍五入:119s 是 1m 而不是 2m', () => {
    expect(ago(Date.now() - 119_000)).toBe('1m 前')
  })
})

describe('pct:比例 → 百分比字符串', () => {
  it('默认 1 位小数', () => {
    expect(pct(0.1234)).toBe('12.3%')
    expect(pct(0)).toBe('0.0%')
    expect(pct(1)).toBe('100.0%')
  })

  it('digits 可覆盖;负数与 >1 保留(toFixed 的银行家舍入由 JS 定义,这里只钉口径)', () => {
    expect(pct(0.1234, 2)).toBe('12.34%')
    expect(pct(0.1234, 0)).toBe('12%')
    expect(pct(-0.05)).toBe('-5.0%')
    expect(pct(1.5)).toBe('150.0%')
  })
})

describe('stateGlyph:指令状态 → 徽记色系', () => {
  it('成功族:实墨 is-ok', () => {
    for (const s of ['succeeded', 'ok', 'delivered', 'active', 'online', 'approved']) {
      expect(stateGlyph(s).cls).toBe('is-ok t-ok')
    }
  })

  it('故障族:is-fault', () => {
    for (const s of ['failed', 'rejected', 'dead', 'error', 'timeout', 'revoked']) {
      expect(stateGlyph(s).cls).toBe('is-fault t-fault')
    }
  })

  it('等待族:is-warn;执行族:is-run', () => {
    for (const s of ['pending', 'paused', 'retrying', 'waiting']) expect(stateGlyph(s).cls).toBe('is-warn t-warn')
    for (const s of ['dispatching', 'running', 'executing', 'sent']) expect(stateGlyph(s).cls).toBe('is-run t-run')
  })

  it('排队/未知/空串/undefined:描边 is-idle,label 对空值给「—」、对未知词原样回显', () => {
    for (const s of ['queued', 'created', 'not_run', 'unknown', '']) expect(stateGlyph(s).cls).toBe('is-idle t-idle')
    expect(stateGlyph(undefined)).toEqual({ cls: 'is-idle t-idle', label: '—' })
    expect(stateGlyph('')).toEqual({ cls: 'is-idle t-idle', label: '—' })
    expect(stateGlyph('something-new')).toEqual({ cls: 'is-idle t-idle', label: 'something-new' })
  })

  it('大小写不敏感', () => {
    expect(stateGlyph('Succeeded').cls).toBe('is-ok t-ok')
    expect(stateGlyph(' FAILED ').cls).toBe('is-idle t-idle') // 两端空格不 trim:未知词 → 描边(与现实现一致)
    expect(stateGlyph('Succeeded').label).toBe('Succeeded') // label 原样,不改写大小写
  })
})

describe('riskLabel / shortId / errMessage', () => {
  it('riskLabel:L0-L3 中文;未知码原样;空值「—」;小写输入归一', () => {
    expect(riskLabel('L0')).toBe('L0 只读')
    expect(riskLabel('L1')).toBe('L1 白名单')
    expect(riskLabel('L2')).toBe('L2 审批')
    expect(riskLabel('L3')).toBe('L3 高危')
    expect(riskLabel('l2')).toBe('L2 审批')
    expect(riskLabel('L9')).toBe('L9')
    expect(riskLabel('')).toBe('—')
    expect(riskLabel(undefined)).toBe('—')
  })

  it('shortId:短于阈值原样;长于阈值截 head 位加省略号;空值「—」', () => {
    expect(shortId(undefined)).toBe('—')
    expect(shortId('')).toBe('—')
    expect(shortId('abcdef')).toBe('abcdef') // 6 ≤ 8+4
    expect(shortId('abcdefghijkl')).toBe('abcdefghijkl') // 12 ≤ 12:恰好等于阈值不截
    expect(shortId('abcdefghijklm')).toBe('abcdefgh…') // 13 > 12
    expect(shortId('abcdefghijklm', 4)).toBe('abcd…')
    expect(shortId('abcdefgh', 4)).toBe('abcdefgh') // 8 ≤ 4+4
  })

  it('errMessage:Error 取 message;其它 String()', () => {
    expect(errMessage(new Error('boom'))).toBe('boom')
    expect(errMessage('plain')).toBe('plain')
    expect(errMessage(42)).toBe('42')
    expect(errMessage(null)).toBe('null')
    expect(errMessage(undefined)).toBe('undefined')
  })
})
