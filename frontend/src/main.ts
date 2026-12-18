import { createApp } from 'vue'
import { createPinia } from 'pinia'
import { createRouter, createWebHashHistory, RouterView } from 'vue-router'
import Station from './views/Station.vue'

const router = createRouter({
  history: createWebHashHistory(),
  routes: [{ path: '/:module?', component: Station }],
})

createApp(RouterView).use(createPinia()).use(router).mount('#app')
