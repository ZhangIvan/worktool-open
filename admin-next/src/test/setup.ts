// 单测基座:每个测试文件运行前执行(vitest setupFiles)。
// 显式打桩而不是依赖 jsdom 的隐式默认值——usePolling 以 document.visibilityState 为节流条件,
// theme.ts 以 matchMedia 判系统偏好;两者在 jsdom 里要么缺省、要么不可写,这里给出可控实现。
import { afterEach, vi } from 'vitest'
import { cleanup } from '@testing-library/react'

// ——— visibilityState:默认「可见」,个别用例可用 mockVisibility('hidden') 切换 ———
const visibility = { state: 'visible' as DocumentVisibilityState }
Object.defineProperty(document, 'visibilityState', {
  configurable: true,
  get: () => visibility.state,
})
export function mockVisibility(state: DocumentVisibilityState): void {
  visibility.state = state
  document.dispatchEvent(new Event('visibilitychange'))
}

// ——— matchMedia:jsdom 未实现;theme.ts 以其判断 prefers-color-scheme ———
const mql = { matches: false }
Object.defineProperty(window, 'matchMedia', {
  configurable: true,
  writable: true,
  value: vi.fn().mockImplementation((query: string) => ({
    matches: query.includes('dark') ? mql.matches : false,
    media: query,
    onchange: null,
    addListener: vi.fn(),
    removeListener: vi.fn(),
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
    dispatchEvent: vi.fn(),
  })),
})
export function mockPrefersDark(dark: boolean): void {
  mql.matches = dark
}

// ——— 每个用例后:卸载残留的 React 树、清空 localStorage、恢复默认可见性 ———
afterEach(() => {
  cleanup()
  localStorage.clear()
  visibility.state = 'visible'
  mql.matches = false
})
