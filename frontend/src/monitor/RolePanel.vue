<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import Brand from '../Brand.vue'
import {labels, roles, message, time, type Identity, type Workspace, type Module} from './api'
import {operation, type Totals} from './operations'
import {downloadCsv} from './csv'
import type {Entry} from './access'
import Records from './Records.vue'
import LogPanel from './LogPanel.vue'
import OperatorPower from './OperatorPower.vue'

const props=defineProps<{user:Identity,station:Workspace,entry?:Entry}>()
const emit=defineEmits<{logout:[]}>()
import {provideCodes} from './displayCodes'
const {deviceCode}=provideCodes(id=>props.station.devices.find(d=>d.deviceId===id)?.code??id)
const audit=props.user.role==='audit'
const offset=props.station.serverTime-performance.now()
const module=ref<Module>(props.entry?.module ?? (location.hash==='#current' && props.station.modules?.includes('current')?'current':props.station.modules?.[0]))
const devices=computed(()=>props.station.devices.filter(d=>d.module===module.value))
const selected=ref(props.entry?.device||'')
const device=computed(()=>devices.value.find(d=>d.deviceId===selected.value)??devices.value[0])
const titles={history:'历史数据查询',alarms:'设备告警统计',stats:'设备统计',power:'电源管理',audit:'日志查询'}
type Tab=keyof typeof titles
const tabs=computed<Tab[]>(()=>audit?['audit']:module.value==='smoke' && props.station.peripheralsEnabled?
  ['history','alarms','stats','power']:['history','alarms','stats'])
const tab=ref<Tab>(audit?'audit':props.entry?.alarms?.view==='stats'?'alarms':'history')
// 主动登录只有监测上下文。仅在请求了受限功能时提示权限不足。
const requested = props.entry
const forbidden=ref(!!(requested?.section || requested?.controls || requested?.history || requested?.alarms) &&
    (audit || ((!requested.history || requested.history==='frames') && requested.alarms?.view!=='stats')))
const target=computed(()=>{
  const entry=props.entry
  if (entry?.history && entry.history!=='frames' && entry.device===device.value?.deviceId) return entry.history
  return module.value==='current'?{block:'C72',point:{metric:'totalLeakage',scopeNo:1}}:
    {block:'S01',point:{metric:'smokeline',scopeNo:0}}
})
function changeModule(m:Module) {
  if (module.value===m) return
  module.value=m
  selected.value=''
  history.replaceState(null,'','#'+m)
  if (!tabs.value.includes(tab.value)) tab.value='history'
}

// 告警统计采用站端汇总，当前模块之外的设备不进入表格或导出。
const from=ref(''),to=ref(''),revision=ref(0)
const rows=ref<Totals[]>(),error=ref(''),busy=ref(false)
watch([tab,module,revision,from,to],(_,__,cleanup)=>{
  rows.value=undefined
  error.value=''
  busy.value=false
  if (tab.value!=='alarms'||!props.station.operationsEnabled) return
  if (from.value && to.value && from.value>to.value) {error.value='起始日期不能晚于结束日期';return}
  const q=new URLSearchParams()
  if (from.value) q.set('from',String(Date.parse(from.value+'T00:00:00+08:00')))
  if (to.value) q.set('to',String(Date.parse(to.value+'T00:00:00+08:00')+86400000))
  const controller=new AbortController()
  cleanup(()=>controller.abort())
  busy.value=true
  operation<Totals[]>('alarms/stats?'+q,controller.signal).then(result=>{
    if (!controller.signal.aborted) rows.value=result.filter(r=>devices.value.some(d=>d.deviceId===r.deviceId))
  }).catch(e=>{if (!controller.signal.aborted) error.value=message(e)})
    .finally(()=>{if (!controller.signal.aborted) busy.value=false})
},{immediate:true})
const columns=['设备编号','累计事件','活动','已恢复','未确认']
function exportStats() {
  if (rows.value) downloadCsv(labels[module.value]+'-设备告警统计.csv',[columns,...rows.value.map(r=>[deviceCode(r.deviceId),r.total,r.active,r.total-r.active,r.unconfirmed])])
}
</script>
<template>
<div class="lt online role-screen">
  <header>
    <Brand/>
    <div class="headright">
      <span>{{roles[user.role]}} · {{user.account}}</span>
      <button title="退出并返回首页" @click="emit('logout')">返回首页</button>
      <button id="logout" @click="emit('logout')">退出登录</button>
    </div>
  </header>
  <main>
    <div class="bar">
      <h2>{{station.name}}</h2><small>站端时间 UTC+8</small>
      <span class="spacer"></span>
      <template v-if="!audit">
        <button v-for="m in station.modules" :key="m" :class="{active:module===m}" @click="changeModule(m)">{{labels[m]}}</button>
      </template>
    </div>
    <div class="bar panel">
      <button v-for="key in tabs" :key="key" :class="{active:tab===key}" @click="tab=key;forbidden=false">{{titles[key]}}</button>
      <span class="spacer"></span><small>返回首页将退出当前账号</small>
    </div>
    <p v-if="forbidden" class="warning">当前角色无权打开原功能，已进入{{titles[tab]}}。</p>
    <section v-if="audit" class="panel"><LogPanel :station-id="station.stationId"/></section>
    <template v-else-if="tab==='history'">
      <div class="bar">
        <label v-if="device">选择设备
          <select aria-label="选择设备" :value="device.deviceId" @change="selected=($event.target as HTMLSelectElement).value">
            <option v-for="d in devices" :key="d.deviceId" :value="d.deviceId">{{d.name}} · {{deviceCode(d.deviceId)}}</option>
          </select>
        </label>
        <span v-else>本模块暂无可查询设备</span>
      </div>
      <Records v-if="device" :key="device.deviceId" :device="device.deviceId" :target="target" :server-offset="offset"/>
    </template>
    <section v-else-if="tab==='stats'" class="panel">
      <div class="bar"><h3>{{labels[module]}}采集计划</h3><span>共 {{devices.length}} 台 · 登录时快照 {{time(station.serverTime)}}</span></div>
      <table><thead><tr><th>设备编号</th><th>设备名称</th><th>采集区块</th></tr></thead>
        <tbody><tr v-for="d in devices" :key="d.deviceId"><td>{{deviceCode(d.deviceId)}}</td><td>{{d.name}}</td>
          <td>{{station.plans.filter(p=>p.deviceId===d.deviceId).map(p=>p.block).join('、')||'—'}}</td></tr></tbody>
      </table>
    </section>
    <section v-else-if="tab==='alarms'" class="panel">
      <p v-if="!station.operationsEnabled">本站未开启告警采集，暂无统计。</p>
      <template v-else>
        <div class="bar">
          <label>开始日期 <input type="date" v-model="from"></label><label>结束日期 <input type="date" v-model="to"></label>
          <button :disabled="busy" @click="revision++">查询</button>
          <button :disabled="!rows?.length" @click="exportStats">导出 CSV</button>
        </div>
        <p v-if="error" role="alert">{{error}}</p><p v-else-if="busy">正在查询…</p>
        <table v-else-if="rows?.length"><thead><tr><th v-for="c in columns" :key="c">{{c}}</th></tr></thead>
          <tbody><tr v-for="r in rows" :key="r.deviceId"><td>{{deviceCode(r.deviceId)}}</td><td>{{r.total}}</td><td>{{r.active}}</td><td>{{r.total-r.active}}</td><td>{{r.unconfirmed}}</td></tr></tbody>
        </table><p v-else>所选时间范围内没有告警记录</p>
      </template>
    </section>
    <OperatorPower v-else-if="tab==='power'" :server-offset="offset" @back="tab='history'"/>
  </main>
</div>
</template>
<style scoped>
.role-screen main{max-width:1620px;margin:auto;padding-bottom:24px}
.role-screen input,.role-screen select{color-scheme:dark;background:#102a46;border-radius:5px;border:1px solid #34567a;padding:7px;color:#eaf5ff}
.role-screen .bar.panel{padding:12px 16px}
</style>
