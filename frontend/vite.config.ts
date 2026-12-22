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

export default defineConfig({
  plugins: [vue(), {
    name: 'station-bookmark',
    configureServer: redirectBookmark,
    configurePreviewServer: redirectBookmark,
  }],
  server: { proxy },
  preview: { proxy },
  publicDir: false,
  base: './',
  build: {
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (id.includes('/echarts/')) return 'charts'
          if (id.includes('/zrender/')) return 'drawing'
        },
      },
    },
  },
})
