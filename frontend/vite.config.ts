import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'

export default defineConfig({
  plugins: [vue()],
  // 兼容浏览器根路径和桌面端离线加载的 vue.html，两个入口共用一套 Vue 应用。
  base: './',
  build: {
    rollupOptions: {
      input: ['index.html', 'vue.html'],
      output: {
        manualChunks(id) {
          if (id.includes('/echarts/')) return 'charts'
          if (id.includes('/zrender/')) return 'drawing'
        },
      },
    },
  },
})
