// 单测配置(vitest,单次运行:npm run test:unit)。
// 只服务测试,不参与生产构建:vite build 只读 vite.config.ts,本文件不会被打进产物。
// 环境用 jsdom:usePolling 依赖 document.visibilityState / addEventListener,
// theme.ts 依赖 localStorage / matchMedia,均在 setup 文件里显式打桩(不依赖 jsdom 的隐式默认值)。
import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'

export default defineConfig({
  // 沿用生产插件:测试文件是 TSX 时同样走 React 转换(与生产 esbuild 口径一致)。
  plugins: [react()],
  test: {
    environment: 'jsdom',
    include: ['src/**/*.test.{ts,tsx}'],
    // 测试文件就近放在源码旁;生产 tsconfig(tsconfig.json)用 exclude 把它们挡在 tsc -b 之外。
    setupFiles: ['./src/test/setup.ts'],
    // 单次运行、非 watch;CI 不需要交互式输出。
    watch: false,
  },
})
