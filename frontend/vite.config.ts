import vue from '@vitejs/plugin-vue'
import { defineConfig, type PreviewServer, type ViteDevServer } from 'vite'

// 开发、预览和 JAR 都走同源会话，避免在页面里保存凭据或开放跨域。
const proxy = { '/api/v1': 'http://127.0.0.1:18080' }

// 开发和预览沿用站端的旧书签跳转，不再构建第二个 Vue 页面。
function redirectBookmark(server: ViteDevServer | PreviewServer) {
  server.middlewares.use((req, res, next) => {
    if (req.url?.split('?')[0] !== '/vue.html') return next()
    res.writeHead(302, { Location: '/' })
    res.end()
  })
}

export default defineConfig(({ mode }) => ({
  plugins: [vue(), mode !== 'demo' && {
    name: 'station-bookmark',
    configureServer: redirectBookmark,
    configurePreviewServer: redirectBookmark,
  }],
  server: { proxy },
  preview: { proxy },
  publicDir: mode === 'demo' ? 'public' : false,
  base: './',
  build: {
    // 模拟账号和本地采样代码只进入独立演示产物，避免随站端发布。
    outDir: mode === 'demo' ? 'dist-demo' : 'dist',
    rollupOptions: {
      input: mode === 'demo' ? 'demo.html' : 'index.html',
      output: {
        manualChunks(id) {
          if (id.includes('/echarts/')) return 'charts'
          if (id.includes('/zrender/')) return 'drawing'
        },
      },
    },
  },
}))
