<script setup lang="ts">
import { ref, onUnmounted } from 'vue'
import { channel, clearSession, request, message, type Station } from './api'
import Brand from '../Brand.vue'
import Substation from '../Substation.vue'
import Dashboard from './Dashboard.vue'

const station = ref<Station>()
const account = ref('admin')
const password = ref('')
const error = ref('')
const busy = ref(false)
let operation = 0

function reset(reason = '') {
  operation++
  clearSession()
  station.value = undefined
  busy.value = false
  password.value = ''
  error.value = reason
}
function expired() { reset('会话已失效，请重新登录') }
window.addEventListener('station-expired', expired)
onUnmounted(() => window.removeEventListener('station-expired', expired))

// 桌面端没有浏览器菜单，全屏登录时也要能用键盘退出。弹窗先处理自己的取消操作。
function exitFullscreen(event: KeyboardEvent) {
  if (event.key === 'Escape' && document.fullscreenElement && !document.querySelector('dialog[open]')) {
    event.preventDefault()
    void document.exitFullscreen()
  }
}
window.addEventListener('keydown', exitFullscreen)
onUnmounted(() => window.removeEventListener('keydown', exitFullscreen))

async function login() {
  if (busy.value) return
  clearSession()
  const id = ++operation
  error.value = ''
  busy.value = true
  try {
    await request('session', undefined, 'POST', { account: account.value.trim(), password: password.value })
    password.value = ''
    const result = await request<Station>('station')
    if (id === operation) station.value = result
  } catch (e) {
    if (id === operation) error.value = message(e)
  } finally {
    if (id === operation) {
      password.value = ''
      busy.value = false
    }
  }
}
async function logout() {
  reset()
  const id = operation
  busy.value = true
  channel.postMessage('logout')
  try { await request('session', undefined, 'DELETE') }
  catch { if (id === operation) error.value = '本页已清屏，服务端注销未确认，请检查连接并关闭浏览器' }
  finally { if (id === operation) busy.value = false }
}
</script>
<template>
  <Dashboard v-if="station" :initial="station" @logout="logout" @changed="expired" />
  <div v-else class="lt online login-screen">
    <header><Brand/><span class="demo">站端监测</span></header><Substation/>
    <form id="login" @submit.prevent="login">
      <h2>站端登录</h2>
      <label>账号<input id="user" v-model="account" autocomplete="username" required></label>
      <label>口令<input id="pass" v-model="password" autocomplete="current-password" type="password" required autofocus></label>
      <p role="alert">{{error}}</p>
      <button class="enter" :disabled="busy">{{busy ? '连接中…' : '登录'}}</button>
      <small>请使用本站管理员账号和口令</small>
    </form>
  </div>
</template>
