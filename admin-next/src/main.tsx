import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import App from './App'
// 字体自托管(构建期打包,运行时零外部请求,G3/G4 纪律)
import '@fontsource-variable/instrument-sans'
import '@fontsource-variable/spline-sans-mono'
import './ui/tokens.css'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
)
