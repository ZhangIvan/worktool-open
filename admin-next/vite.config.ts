import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// dev 代理:同源转发到本机 Go 服务端(loopback 明文豁免 SR-09)。
// 目标可用环境变量覆盖:WT_DEV_ORIGIN=http://127.0.0.1:8080 npm run dev
const target = process.env.WT_DEV_ORIGIN ?? 'http://127.0.0.1:8080'

export default defineConfig({
  plugins: [react()],
  // 相对 base + Hash 路由:产物可落在任意静态路径(含 Go /admin/ 伺服)。
  base: './',
  server: {
    port: 5173,
    proxy: {
      '/api': { target, changeOrigin: true },
    },
  },
  build: {
    outDir: 'dist',
    sourcemap: true,
    // 产物纪律:单文件面替换前,chunk 体积保持可审计。
    chunkSizeWarningLimit: 400,
  },
})
