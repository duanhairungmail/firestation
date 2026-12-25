<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { message, request, type Station } from './api'
import { inventory, type Inventory } from './network'

interface Service {
  stationId:string, revision:string, enabled:boolean, address:string, port:number, username:string,
  passwordSet:boolean, listening:boolean, issue:string, addresses:string[], subscribers:Record<string,string>
}
const props=defineProps<{station:Station}>()
const service=ref<Service>()
const network=ref<Inventory>()
const draft=ref<{revision:string,address:string,username:string,password:string}>()
const busy=ref(false)
const visible=ref(false)
const readError=ref('')
const error=ref('')
const notice=ref('')
const controller=new AbortController()
const path='station/mqtt'
const signal=controller.signal
const invalid=computed(()=>{
  const d=draft.value
  if(!d) return ''
  if(!d.address || !service.value?.addresses.includes(d.address)) return '请选择站端网卡地址'
  if(!d.username.trim() || d.username.trim()!==d.username) return '请输入用户名，首尾不能有空白'
  if(!d.password && !service.value?.passwordSet || Array.from(d.password).length>128) return '密码长度为 1～128 个字符'
  if(d.revision!==service.value?.revision) return '其他管理员已更新设置，请取消后重新编辑'
  return ''
})
function canLeave() {
  return !busy.value && (!draft.value || window.confirm('MQTT 设置尚未保存，确定放弃修改吗？'))
}
defineExpose({canLeave})
let loading=false
let generation=0
async function refresh() {
  if(loading || busy.value) return
  loading=true
  const token=generation
  try {
    const data=await request<Service>(path,signal)
    if(data.stationId!==props.station.stationId) throw new Error('站点编号不一致，请重新登录')
    if(token!==generation) return
    if(service.value?.revision!==data.revision) notice.value=''
    service.value=data
    if(!network.value || network.value.revision!==props.station.networkRevision) {
      const next=await inventory(data.stationId,signal)
      if(token!==generation) return
      network.value=next
    }
    readError.value=''
  } catch(e) { if(token===generation) readError.value=message(e) }
  finally {loading=false}
}
watch(()=>props.station.networkRevision, refresh)
const timer=window.setInterval(refresh,5000)
onUnmounted(()=>{controller.abort();clearInterval(timer)})
refresh()
function edit() {
  const s=service.value!
  draft.value={revision:s.revision,address:s.address,username:s.username,password:''}
  visible.value=false
  error.value=notice.value=''
}
function cancel() {
  draft.value=undefined
  visible.value=false
  error.value=notice.value=''
}
async function save(enabled:boolean) {
  const s=service.value, d=draft.value
  if(!s || busy.value || (enabled && (!d || invalid.value))) return
  if(s.enabled && !window.confirm(enabled?'保存后站端和网关将重新连接，请同步修改 ZLAN 配置。':'关闭将清除共用账号，恢复安装时的外部 MQTT 连接。确认关闭吗？')) return
  busy.value=true
  generation++
  error.value=notice.value=''
  try {
    service.value=await request<Service>(path,signal,'PUT',{
      stationId:s.stationId, revision:d?.revision??s.revision,enabled,
      ...(enabled && d? {address:d.address,username:d.username,password:d.password||undefined}:{})
    })
    cancel()
    notice.value=enabled?'已保存，网关请使用相同的用户名和密码。':'已关闭内置 MQTT 服务。'
  } catch(e) {error.value=message(e)}
  finally {busy.value=false}
}
</script>

<template>
  <section class="mqtt">
    <div class="bar">
      <h3>站端 MQTT 服务</h3>
      <small v-if="service" :class="{FRESH:service.listening}">{{service.listening?'监听中':service.enabled?'监听失败':'未启用'}}</small>
      <span class="spacer"></span>
      <template v-if="service && !station.pollingEnabled && !draft">
        <button v-if="service.enabled" :disabled="busy" @click="save(false)">关闭服务</button>
        <button class="active" :disabled="busy" @click="edit">配置 MQTT</button>
      </template>
      <small v-if="station.pollingEnabled">建档停采时可修改</small>
    </div>
    <div v-if="readError" role="alert" class="warning">{{readError}} <button :disabled="busy" @click="refresh">重新读取</button></div>
    <div v-if="error" role="alert" class="warning">{{error}}</div>
    <div v-if="service?.issue" role="alert" class="warning">{{service.issue}}</div>
    <div v-if="notice" class="FRESH" role="status">{{notice}}</div>
    <template v-if="service">
      <form v-if="draft" @submit.prevent="save(true)" autocomplete="off">
        <div class="inputs">
          <label>站端网卡地址 · 端口 {{service.port}}
            <select id="mqtt-address" v-model="draft.address" :disabled="busy" required>
              <option value="" disabled>选择 ZLAN 可访问的地址</option>
              <option v-for="host in service.addresses" :key="host" :value="host">{{host}}{{host==='127.0.0.1'?'（仅本机测试）':''}}</option>
            </select>
          </label>
          <label>MQTT 用户名
            <input id="mqtt-user" v-model="draft.username" required maxlength="64" :disabled="busy" placeholder="站端与网关共用">
          </label>
          <label>MQTT 密码
            <span class="password">
              <input id="mqtt-password" v-model="draft.password" :type="visible?'text':'password'" autocomplete="new-password"
                :required="!service.passwordSet" :disabled="busy" :placeholder="service.passwordSet?'留空保留原密码':'1～128 个字符'">
              <button type="button" @click="visible=!visible">{{visible?'隐藏':'显示'}}</button>
            </span>
          </label>
        </div>
        <small>两端使用相同的用户名和密码。密码只限长度，空格会保留。保存后不再显示，请先记下密码。</small>
        <p v-if="draft.address==='127.0.0.1'" class="warning">此地址仅供本机测试，外部 ZLAN 无法连接。</p>
        <div class="bar actions">
          <small v-if="invalid" class="warning">{{invalid}}</small>
          <span class="spacer"></span>
          <button type="button" :disabled="busy" @click="cancel">取消配置</button>
          <button class="active" :disabled="busy || !!invalid">{{busy?'保存中…':service.enabled?'保存并重连':'保存并启用'}}</button>
        </div>
      </form>
      <div v-else-if="service.enabled" class="details">
        <span>服务器地址 <b>{{service.address}}</b></span><span>端口 <b>{{service.port}}</b></span>
        <span>用户名 <b>{{service.username}}</b></span><span>密码 <b>已设置</b></span>
      </div>
      <p v-else>启用后，ZLAN 可直连本站选定的网卡，无需另装 MQTT 服务。</p>
      <small v-if="service.address==='127.0.0.1' && !draft" class="warning">仅本机测试，外部 ZLAN 无法连接。</small>
      <small>使用 MQTT 3.1.1、QoS 0、清洁会话和独立客户端 ID。TCP 明文传输，请仅在隔离的现场网络使用。</small>
      <div class="topics" v-if="network?.gateways.length">
        <strong>ZLAN 网关</strong><strong>订阅主题（下行）</strong><strong>发布主题（上行）</strong>
        <template v-for="g in network.gateways" :key="g.id">
          <div>{{g.name}} <small :class="{FRESH:service.subscribers[g.down]}">{{!network.buses.some(b=>b.gatewayId===g.id)?'未绑定线路':service.subscribers[g.down]?'已订阅 · '+service.subscribers[g.down]:service.enabled?'待订阅':'已绑定'}}</small></div>
          <code>{{g.down}}</code><code>{{g.up}}</code>
        </template>
      </div>
      <p v-else-if="network">请在「网关管理」新增网关，再到「通信线路」绑定串口。此处会显示对应主题。</p>
    </template>
  </section>
</template>

<style scoped>
.mqtt{margin-bottom:12px;padding:12px 16px;border:1px solid #335677;border-radius:8px;background:#112d4959;overflow-wrap:anywhere}
.mqtt h3,.mqtt p{margin:6px 0}
.mqtt small{line-height:1.6}
.inputs,.topics{display:grid;grid-template-columns:1.12fr 1fr 1.2fr;gap:10px;margin:12px 0 6px}
.inputs label,.details span,.topics strong{min-width:0;color:#acc6e2;font-size:.93em}
.inputs input,.inputs select{min-width:0;width:100%;background:#0b1d32;border:1px solid #345879;border-radius:5px;padding:8px;color:#fff}
.inputs select,.inputs label>input,.password{display:flex;margin-top:6px;gap:4px}
.actions{margin-top:10px}
.details{display:flex;flex-wrap:wrap;gap:8px 20px;margin:8px 0}
.details b{color:#e9f4ff;user-select:text}
.topics{grid-template-columns:1fr 1.55fr 1.55fr;gap:0}
.topics>*{border-top:1px solid var(--line);padding:7px 6px}
.topics small{display:block}
.topics code{user-select:text;color:#9bd4ff}
@media(max-width:760px){.inputs{grid-template-columns:1fr}}
</style>
