import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import App from './App'
// 系统字体栈(DESIGN-SYSTEM 2.2:零 webfont、零外部请求)
import './ui/tokens.css'
// 主题初始化须先于首帧渲染,避免暗色用户看到浅色闪帧
import { applyInitialTheme } from './state/theme'

applyInitialTheme()

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
)
