import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 固定教学端口并保留 /api 前缀转发到 Go 服务。
export default defineConfig({
  plugins: [vue()],
  server: {
    host: '127.0.0.1',
    port: 15173,
    strictPort: true,
    proxy: { '/api': { target: 'http://127.0.0.1:19090', changeOrigin: true } },
  },
})
