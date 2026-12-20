import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'

// 开发、预览和 JAR 都走同源会话，避免在页面里保存凭据或开放跨域。
const proxy = { '/api/v1': 'http://127.0.0.1:18080' }
export default defineConfig(({ mode }) => ({
  plugins: [vue()],
  server: { proxy },
  preview: { proxy },
  publicDir: mode === 'demo' ? 'public' : false,
  base: './',
  build: {
    // 模拟账号和本地采样代码只进入独立演示产物，避免随站端发布。
    outDir: mode === 'demo' ? 'dist-demo' : 'dist',
    rollupOptions: {
      input: mode === 'demo' ? ['demo.html'] : ['index.html', 'vue.html'],
      output: {
        manualChunks(id) {
          if (id.includes('/echarts/')) return 'charts'
          if (id.includes('/zrender/')) return 'drawing'
        },
      },
    },
  },
}))
