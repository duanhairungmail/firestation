<script setup lang="ts">
import { nextTick, ref, onUnmounted } from 'vue'
import { channel, clearSession, request, message, roles, type Identity, type Station, type Workspace } from './api'
import type {Entry} from './access'
import Brand from '../Brand.vue'
import Substation from '../Substation.vue'
import Dashboard from './Dashboard.vue'
import RolePanel from './RolePanel.vue'

const station = ref<Station>()
const workspace = ref<Workspace>()
const identity = ref<Identity>()
const entry = ref<Entry>()
const dialog = ref<HTMLDialogElement>()
const account = ref('admin')
const password = ref('')
const reveal = ref(false)
const error = ref('')
const busy = ref(false)
const loading = ref(true)
const disabled = ref(false)
const loginOpen = ref(false)
let retryTimer: number
const hints = {admin:'配置与控制',oper:'报表与电源',audit:'日志查询'}
let operation = 0

function clearForm() {
  password.value = ''
  reveal.value = false
  account.value = 'admin'
}
function reset(reason = '') {
  operation++
  clearTimeout(retryTimer)
  loginOpen.value = false
  clearSession()
  dialog.value?.close()
  station.value = workspace.value = identity.value = entry.value = undefined
  busy.value = false
  clearForm()
  error.value = reason
}
async function start(reason='') {
  reset(reason)
  loading.value = true
  disabled.value = false
  const id = operation
  try {
    const result = await request<Station | {enabled:false}>('live/station')
    if (id !== operation) return
    if ('stationId' in result) station.value = result
    else disabled.value = result.enabled === false
  } catch {
    // 站端可能晚于值班大屏启动。连接异常只重试监测，不弹出登录框。
  } finally {
    if (id === operation) {
      loading.value = false
      if (!station.value && !disabled.value) retryTimer = window.setTimeout(() => start(reason), 5000)
    }
  }
}
function expired() { void start() }
// 其他窗口切换账号时只清理正在认证或使用身份的窗口，保持公共屏的轮询和趋势。
function sessionChanged() {
  if (identity.value || busy.value) expired()
}
channel.addEventListener('message', sessionChanged)
window.addEventListener('station-expired', expired)
onUnmounted(() => {
  operation++
  clearTimeout(retryTimer)
  channel.removeEventListener('message', sessionChanged)
  window.removeEventListener('station-expired', expired)
})

function exitFullscreen(event: KeyboardEvent) {
  if (event.key === 'Escape' && document.fullscreenElement && !document.querySelector('dialog:modal')) {
    event.preventDefault()
    void document.exitFullscreen()
  }
}
window.addEventListener('keydown', exitFullscreen)
onUnmounted(() => window.removeEventListener('keydown', exitFullscreen))
async function promptLogin(target?:Entry) {
  entry.value=target
  clearForm()
  error.value=''
  loginOpen.value = true
  await nextTick()
  dialog.value?.showModal()
  document.getElementById('pass')?.focus()
}
function dismiss() {
  if (busy.value) return
  dialog.value?.close()
  loginOpen.value = false
  entry.value=undefined
  error.value=''
  clearForm()
}
async function login() {
  if (busy.value) return
  const id=++operation
  busy.value=true
  error.value=''
  let connected=false
  try {
    const user=await request<Identity>('session',undefined,'POST',{account:account.value.trim(),password:password.value})
    if (id!==operation) return
    connected=true
    password.value=''
    const data=await request<Station|Workspace>(user.role==='admin'?'station':'workspace')
    if (id!==operation) return
    if (station.value && (data.stationId!==station.value.stationId || ('runId' in data && data.runId!==station.value.runId))) {
      entry.value=undefined
    }
    dialog.value?.close()
    loginOpen.value = false
    clearForm()
    identity.value=user
    if (user.role==='admin') station.value=data as Station
    else {
      station.value=undefined
      workspace.value=data as Workspace
    }
  } catch (e) {
    if (id===operation && connected) {
      await request('session',undefined,'DELETE').catch(()=>{})
      if (id===operation) clearSession()
    }
    if (id===operation) error.value=message(e)
  } finally {
    if (id===operation) {
      password.value=''
      busy.value=false
      if (error.value) await nextTick(()=>document.getElementById('pass')?.focus())
    }
  }
}
async function logout() {
  reset()
  loading.value=true
  const id=operation
  channel.postMessage('logout')
  let reason=''
  try { await request('session',undefined,'DELETE') }
  catch { reason='本页已清屏，服务端注销未确认，请检查连接并关闭浏览器' }
  if (id===operation) await start(reason)
}
void start()
</script>

<template>
  <RolePanel v-if="workspace && identity" :user="identity" :station="workspace" :entry="entry" @logout="logout"/>
  <template v-else>
    <Dashboard v-if="station" :key="identity ? 'user:'+identity.account : 'guest'" :initial="station" :account="identity?.account"
      :entry="identity ? entry : undefined" @login="promptLogin" @logout="logout" @changed="expired"/>
    <div v-else class="lt online connection-screen">
      <header><Brand/><span class="demo">站端监测</span></header><Substation/>
      <div class="connection" role="status">
        <p v-if="loading">正在连接站端…</p>
        <template v-else-if="disabled">
          <p>本站已关闭公开监测</p>
          <button id="sign-in" @click="promptLogin()">登录</button>
        </template>
        <template v-else>
          <p>暂时无法连接站端，5 秒后自动重试</p>
          <button @click="start()">立即重试</button>
        </template>
      </div>
    </div>
    <div v-if="!identity && !loading" class="online access-layer">
      <p v-if="error && !loginOpen" class="session-note" role="alert">{{error}} <button @click="error=''">关闭</button></p>
      <dialog v-if="loginOpen" ref="dialog" aria-labelledby="login-title" @cancel.prevent="dismiss">
        <form id="login" @submit.prevent="login">
          <h2 id="login-title">站端登录</h2>
          <div class="choices" role="radiogroup" aria-label="快捷填入账号">
            <label v-for="(name,key) in roles" :key="key" :class="{chosen:account===key}">
              <input type="radio" name="quick" :value="key" :checked="account===key"
                @change="account=key;error='';password=''">
              <b>{{name}}</b><span>{{key==='oper' && entry?.module==='current'?'报表查询':hints[key]}}</span>
            </label>
          </div>
          <label>账号<input id="user" v-model="account" autocomplete="username" required maxlength="16"></label>
          <label>口令<input id="pass" v-model="password" autocomplete="current-password" :type="reveal?'text':'password'" required autofocus></label>
          <label class="reveal"><input type="checkbox" v-model="reveal"> 显示口令</label>
          <p role="alert">{{error}}</p>
          <button class="enter" :disabled="busy">{{busy ? '连接中…' : '登录'}}</button>
          <button class="cancel" type="button" :disabled="busy" @click="dismiss">取消</button>
          <small>可直接输入个人账号，权限由站端核定</small>
        </form>
      </dialog>
    </div>
  </template>
</template>
<style scoped>
.access-layer dialog{position:fixed;inset:0;margin:auto;background:transparent;padding:0;border:0;color:#eff7ff;max-height:96dvh;max-width:96vw}
.access-layer dialog::backdrop{background:#020c1bc4;backdrop-filter:blur(3px)}
#login{width:min(460px,92vw);padding:28px 32px}
#login h2{font-size:21px;margin:0 0 18px}
#login .choices{display:grid;grid-template-columns:repeat(3,1fr);gap:9px}
#login .choices label{position:relative;text-align:center;background:#132e4a;border:1px solid #345371;border-radius:7px;padding:12px 0;cursor:pointer;margin:0}
#login .choices .chosen{color:white;background:#114782;border-color:#3aaaff}
#login .choices span{display:block;font-size:12px;color:#a5c6e7;margin-top:5px}
#login .choices input{position:absolute;opacity:0;inset:0;cursor:pointer;margin:0}
#login .choices label:focus-within{outline:2px solid #85d1ff}
#login .reveal{display:flex;align-items:center;gap:6px;margin:12px 0 0}
#login .reveal input{width:auto;margin:0}
#login p{margin:8px 0}
#login .cancel{margin-top:8px;background:#1c3853;height:36px}
.session-note{position:fixed;top:64px;left:50%;transform:translateX(-50%);background:#142941;padding:12px;z-index:20}
.connection{margin:auto;text-align:center;position:relative}
.connection button{padding:8px 22px;border-radius:6px;background:#1062c6;color:white}
</style>
