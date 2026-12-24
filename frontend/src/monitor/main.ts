import { createApp } from 'vue'
import '../dashboard.css'
import '../full.css'
import {register} from '../visuals'
import './monitor.css'
import './devices.css'
import Monitor from './Monitor.vue'
import './field-screen.css'

const app=createApp(Monitor)
register(app)
app.mount('#app')
