// 主题初始化/切换单测:localStorage 记忆优先,无记忆跟随 prefers-color-scheme;存储不可用时不崩。
import { describe, expect, it, vi } from 'vitest'
import { applyInitialTheme, isDark, toggleTheme } from './theme'
import { mockPrefersDark } from '../test/setup'

describe('applyInitialTheme', () => {
  it('无记忆 + 系统浅色:html 加 light、去 dark', () => {
    mockPrefersDark(false)
    applyInitialTheme()
    expect(isDark()).toBe(false)
    expect(document.documentElement.classList.contains('light')).toBe(true)
    expect(document.documentElement.classList.contains('dark')).toBe(false)
  })

  it('无记忆 + 系统深色:加 dark、去 light', () => {
    mockPrefersDark(true)
    applyInitialTheme()
    expect(isDark()).toBe(true)
    expect(document.documentElement.classList.contains('light')).toBe(false)
  })

  it('有记忆:记忆优先于系统(记忆 dark + 系统浅 → dark;记忆 light + 系统深 → light)', () => {
    localStorage.setItem('wt-theme', 'dark')
    mockPrefersDark(false)
    applyInitialTheme()
    expect(isDark()).toBe(true)

    localStorage.setItem('wt-theme', 'light')
    mockPrefersDark(true)
    applyInitialTheme()
    expect(isDark()).toBe(false)
  })

  it('记忆值非法(非 dark/light)时按「非 dark」处理,即浅色', () => {
    localStorage.setItem('wt-theme', 'blue')
    mockPrefersDark(true)
    applyInitialTheme()
    expect(isDark()).toBe(false)
  })

  it('localStorage 抛异常(隐私模式配额等):不崩,退回跟随系统', () => {
    mockPrefersDark(true)
    const spy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('SecurityError')
    })
    try {
      expect(() => applyInitialTheme()).not.toThrow()
    } finally {
      spy.mockRestore()
    }
    expect(isDark()).toBe(true)
  })
})

describe('toggleTheme', () => {
  it('翻转并记忆:light → dark → light,localStorage 同步', () => {
    localStorage.setItem('wt-theme', 'light')
    applyInitialTheme()
    expect(toggleTheme()).toBe(true)
    expect(isDark()).toBe(true)
    expect(localStorage.getItem('wt-theme')).toBe('dark')
    expect(document.documentElement.classList.contains('dark')).toBe(true)
    expect(document.documentElement.classList.contains('light')).toBe(false)

    expect(toggleTheme()).toBe(false)
    expect(isDark()).toBe(false)
    expect(localStorage.getItem('wt-theme')).toBe('light')
    expect(document.documentElement.classList.contains('light')).toBe(true)
  })

  it('写入抛异常时切换仍生效(只是不记忆),返回值正确', () => {
    localStorage.setItem('wt-theme', 'light')
    applyInitialTheme()
    const spy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('QuotaExceededError')
    })
    try {
      expect(toggleTheme()).toBe(true)
    } finally {
      spy.mockRestore()
    }
    expect(isDark()).toBe(true)
    expect(localStorage.getItem('wt-theme')).toBe('light')
  })

  it('两个类互斥:任何时刻 html 上恰好只有一个', () => {
    applyInitialTheme()
    for (let i = 0; i < 3; i += 1) {
      toggleTheme()
      const cls = document.documentElement.classList
      expect(cls.contains('dark') !== cls.contains('light')).toBe(true)
    }
  })
})
