// 主题:html.dark 整组令牌翻转(tokens.css)。
// 初始跟随 prefers-color-scheme;手动切换后记忆 localStorage('wt-theme')。
const KEY = 'wt-theme'

function systemPrefersDark(): boolean {
  return typeof window.matchMedia === 'function'
    && window.matchMedia('(prefers-color-scheme: dark)').matches
}

/** 渲染前调用:按记忆或系统偏好给 html 加 dark/light 类 */
export function applyInitialTheme(): void {
  let saved: string | null = null
  try {
    saved = localStorage.getItem(KEY)
  } catch {
    // 存储不可用(如隐私模式)时仅跟随系统
  }
  const dark = saved ? saved === 'dark' : systemPrefersDark()
  document.documentElement.classList.toggle('dark', dark)
  document.documentElement.classList.toggle('light', !dark)
}

export function isDark(): boolean {
  return document.documentElement.classList.contains('dark')
}

/** 切换主题并记忆;返回切换后的是否暗色 */
export function toggleTheme(): boolean {
  const dark = !isDark()
  document.documentElement.classList.toggle('dark', dark)
  document.documentElement.classList.toggle('light', !dark)
  try {
    localStorage.setItem(KEY, dark ? 'dark' : 'light')
  } catch {
    // 同上,切换仍生效,只是不记忆
  }
  return dark
}
