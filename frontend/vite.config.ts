import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'

// 开发、预览和 JAR 都走同源会话，避免在页面里保存凭据或开放跨域。
const proxy = { '/api/v1': 'http://127.0.0.1:18080' }
export default defineConfig(({ mode }) => ({
  plugins: [vue()],
  server: { proxy },
  preview: { proxy },
  publicDir: mode === 'station' ? false : 'public',
  base: './',
  build: {
    rollupOptions: {
      input: mode === 'station' ? ['index.html'] : ['index.html', 'vue.html'],
      output: {
        manualChunks(id) {
          if (id.includes('/echarts/')) return 'charts'
          if (id.includes('/zrender/')) return 'drawing'
        },
      },
    },
  },
}))
