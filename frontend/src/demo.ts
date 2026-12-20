// 仅供显式启动的离线演示，站端入口不加载模拟站点和本地账号。
import {createApp} from 'vue'
import {createPinia} from 'pinia'
import 'element-plus/dist/index.css'
import '../detail.css'
import '../records.css'
import '../admin.css'
import './theme.css'
import './dashboard.css'
import './full.css'
import App from './App.vue'
import {register} from './visuals'
const app=createApp(App).use(createPinia())
register(app)
app.mount('#app')
