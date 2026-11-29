import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// 固定教学端口并保留 /api 前缀转发到 Go 服务。
export default defineConfig({
  plugins: [react()],
  server: {
    host: '127.0.0.1',
    port: 15173,
    strictPort: true,
    proxy: { '/api': { target: 'http://127.0.0.1:19090', changeOrigin: true } },
  },
})
