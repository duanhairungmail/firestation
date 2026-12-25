<script setup lang="ts">
import {useCodes} from './displayCodes'
const {deviceCode}=useCodes()
import { computed, onMounted, ref } from 'vue'
import { labels, time, type Latest, type Module, type Station, type StationProfile } from './api'
import PowerPanel from './PowerPanel.vue'
import ContactPanel from './ContactPanel.vue'
import type {Link, Meter, Peripheral} from './peripherals'
import ProfilePanel from './ProfilePanel.vue'
import UserPanel from './UserPanel.vue'
import MaintenancePanel from './MaintenancePanel.vue'
import LogPanel from './LogPanel.vue'
import type {Display} from './api'
import FloorPanel from './FloorPanel.vue'
import type { FloorView } from './floor'
import type { Alarm } from './operations'
import InstallationPanel from './InstallationPanel.vue'
import NetworkPanel from './NetworkPanel.vue'
import ParameterPanel from './ParameterPanel.vue'
import AlarmConfigPanel from './AlarmConfigPanel.vue'
import type {ReferenceState} from './alarmConfig'

const titles = {
  site:'站点信息', gateways:'网关管理', buses:'通信线路', devices:'设备管理', loops:'六回路管理', locations:'位置管理', map:'平面图',
  parameters:'设备参数设置', config:'告警配置', io:'干接点管理', settings:'系统设置', users:'用户管理', audit:'日志查询', maintenance:'数据维护',
  alarms:'告警记录', alarmStats:'设备告警统计', stats:'设备统计', power:'电源管理',
}
export type Section = keyof typeof titles
const props = defineProps<{
  account:string, floorView?:FloorView, events:(id:string)=>Alarm[],
  serverOffset:number, powerType:Meter, peripherals:Peripheral[], links:Link[],
  initial: Section, station: Station, references:ReferenceState, module: Module, device?: Latest, loop: number, error: string, state:(id:string)=>string
}>()
const emit = defineEmits<{mapDetail:[string,number,FloorView], refreshPeripherals:[], close: [], ledger: [], alarms:['history'|'stats'], profile:[StationProfile], network:[], detail:[string,number?], display:[Display]}>()
const users=ref<InstanceType<typeof UserPanel>>()
const maintenancePanel=ref<InstanceType<typeof MaintenancePanel>>()
const profilePanel = ref<InstanceType<typeof ProfilePanel>>()
const alarmPanel=ref<InstanceType<typeof AlarmConfigPanel>>()
const parameterPanel = ref<InstanceType<typeof ParameterPanel>>()
const networkPanel = ref<InstanceType<typeof NetworkPanel>>()
const installationPanel=ref<InstanceType<typeof InstallationPanel>>()
const floorPanel=ref<InstanceType<typeof FloorPanel>>()
const targetId=ref(props.initial==='map'||props.initial==='loops'||props.initial==='locations'?props.device?.deviceId:undefined)
function maintain(key:'loops'|'locations'|'devices'|'map',id:string) {
  if(!canLeave()) return
  targetId.value=id
  tab.value=key
}
function openParameters(deviceId?:string) {
  if(!canLeave()) return
  targetId.value=deviceId
  tab.value='parameters'
}
function canLeave() {
  if (users.value?.canLeave()===false) return false
  if (floorPanel.value?.canLeave()===false) return false
  if (maintenancePanel.value?.canLeave()===false) return false
  if (alarmPanel.value?.canLeave()===false) return false
  if (parameterPanel.value?.canLeave()===false) return false
  return installationPanel.value?.canLeave() !== false && profilePanel.value?.canLeave() !== false && networkPanel.value?.canLeave() !== false
}
function close() {
  if (canLeave()) dialog.value?.close()
}
const enabled = props.station.simulation && props.station.operationsEnabled
function select(key:Section) {
  if (tab.value !== key && !canLeave()) return
  if(tab.value!==key) targetId.value=undefined
  if (enabled && (key==='alarms' || key==='alarmStats')) emit('alarms',key==='alarms'?'history':'stats')
  else tab.value=key
}
const dialog = ref<HTMLDialogElement>()
const tab = ref<Section>(props.initial)
const current = computed(() => props.module === 'current')
const networkTab = computed(() => tab.value === 'gateways' || tab.value === 'buses' ||
  tab.value === 'devices' ? tab.value : undefined)
const installationTab=computed(()=>tab.value==='loops'||tab.value==='locations'?tab.value:undefined)
const menus = computed(() => (Object.keys(titles) as Section[]).filter(k => (props.station.simulation || k!=='config') && (props.station.peripheralsEnabled || (k!=='power' && k!=='io')) && (k !== 'loops' || current.value)))
onMounted(() => dialog.value?.showModal())

// 站点计划覆盖整站。按设备编号去重，不能用区块数或首页当前页推算设备总数。
const totals = computed(() => props.station.modules.map(module => {
  const plans = props.station.plans.filter(p => p.module === module)
  return { module, devices: new Set(plans.map(p => p.deviceId)).size, blocks: plans.length }
}))


// 尚未提供接口的表格只有列名和禁用控件，避免把未开放误读为零告警或设备正常。
type Preview = ({ fields: string[] } | { columns: string[] }) & { actions: string[] }
const pending = computed<Partial<Record<Section, Preview>>>(() => ({
  parameters: enabled ? undefined : {
    fields: current.value ? ['I0 设置','IR 设置','开路设置','过压设置','欠压设置','温湿度设置','设备时间']
      : ['基础信息','设置参数','告警参数','工厂参数'],
    actions: current.value ? ['读取','设置','回路设置','告警清除'] : ['读取','设置','消音','复位','自检']
  },
  alarms: { columns:['发生时间','设备名称','位置','告警类型','告警内容','状态','确认人'], actions:['查询','确认','全部确认','导出 CSV'] },
  alarmStats: { columns:['设备名称','告警类型','发生次数','已确认','未确认'], actions:['查询','导出 CSV'] },
}))
const preview = computed(() => pending.value[tab.value])
</script>

<template>
<dialog ref="dialog" class="management" :class="{'map-dialog':tab==='map','network-dialog':networkTab||installationTab||['parameters','config','io','power','settings','users','audit','maintenance'].includes(tab)}" aria-labelledby="section-title" @cancel.prevent="close" @close="emit('close')">
  <div class="bar">
    <h2 id="section-title">{{titles[tab]}}</h2>
    <span v-if="preview" class="pending">暂未开放</span>
    <span v-else-if="tab==='map'" class="blue">区域管理 · 设备定位</span>
    <span v-else-if="tab==='settings'||tab==='users'||tab==='maintenance'||tab==='audit'" class="blue">全站共用 · UTC+8</span>
    <span v-else-if="tab==='io'||tab==='power'" class="blue">模拟专线 · 只读采集</span>
    <span v-else-if="tab==='config'" class="blue">站端配置 · {{enabled?'模拟联调':'仅配置与预览'}}</span>
    <span v-else-if="tab==='parameters' && enabled" class="blue">模拟站 · 设备读写</span>
    <span v-else-if="tab!=='site' && !networkTab && !installationTab" class="blue">只读</span>
    <span class="spacer"></span>
    <small class="station-heading" :title="station.name">{{station.name}} · {{labels[module]}}</small>
    <button autofocus @click="close">关闭</button>
  </div>
  <div class="management-body">
    <div class="sections" aria-label="管理菜单">
      <button v-for="key in menus" :key="key" :aria-current="tab===key?'page':undefined" @click="select(key)">
        {{titles[key]}}<small v-if="pending[key] && !(enabled && (key==='alarms'||key==='alarmStats'))">暂未开放</small>
      </button>
    </div>
    <section class="management-content" :key="tab">
      <p v-if="error" role="alert">{{error}}　数据更新已暂停</p>
      <ProfilePanel v-if="tab==='site'" ref="profilePanel" :station="station" @profile="emit('profile',$event)"/>
      <FloorPanel v-else-if="tab==='map'" ref="floorPanel" :station="station" :module="module" :state="state" :events="events" :error="error"
        :initial-id="targetId" :view="initial==='map'?floorView:undefined" @detail="(id,n,v)=>emit('mapDetail',id,n,v)"/>
      <MaintenancePanel v-else-if="tab==='settings'||tab==='maintenance'" ref="maintenancePanel" :station="station"
        :mode="tab" @display="emit('display',$event)" @navigate="select"/>
      <UserPanel v-else-if="tab==='users'" ref="users" :account="account"/>
      <LogPanel v-else-if="tab==='audit'" :station-id="station.stationId"/>
      <PowerPanel v-else-if="tab==='power'" :items="peripherals" :module="module" :initial="powerType"
        :server-offset="serverOffset" @refresh="emit('refreshPeripherals')" @back="close"/>
      <ContactPanel v-else-if="tab==='io'" :item="peripherals.find(p=>p.type==='io')" :module="module" :links="links"
        :station="station" @refresh="emit('refreshPeripherals')"/>
      <AlarmConfigPanel v-else-if="tab==='config'" ref="alarmPanel" :station="station" :module="module"
        :initial="device?.deviceId" :loop="loop" :references="references" @parameters="openParameters"/>
      <ParameterPanel v-else-if="enabled && tab==='parameters'" ref="parameterPanel" :station="station" :module="module"
        :initial="targetId||device?.deviceId" :loop="loop" :state="state"/>
      <NetworkPanel v-else-if="networkTab" ref="networkPanel" :kind="networkTab" :station="station" :module="module"
        :initial-id="targetId" @maintain="maintain" @changed="emit('network')" @detail="emit('detail',$event)" @ledger="emit('ledger')" @navigate="select"/>
      <InstallationPanel v-else-if="installationTab" ref="installationPanel" :station="station" :module="module" :mode="installationTab"
        :initial-id="targetId" :initial-loop="current && initial===installationTab && targetId===device?.deviceId?loop:undefined"
        @changed="emit('network')" @back="maintain('devices',$event)" @detail="(id,n)=>emit('detail',id,n)"/>
      <template v-else-if="tab==='stats'">
        <h3>本站采集计划</h3>
        <table><thead><tr><th>模块</th><th>配置设备数</th><th>采集区块数</th></tr></thead>
          <tbody><tr v-for="row in totals" :key="row.module"><td>{{labels[row.module]}}</td><td>{{row.devices}}</td><td>{{row.blocks}}</td></tr></tbody>
        </table>
        <button v-if="enabled" class="link" @click="select('alarmStats')">查看设备告警统计</button>
        <p v-else class="pending">按预警、火警和故障状态统计暂未开放</p>
      </template>
      <template v-else-if="preview">
        <p v-if="tab==='parameters' && device">{{device.name}} · {{deviceCode(device.deviceId)}} {{current?' · '+loop+' 路':''}}</p>
        <p v-if="tab==='parameters'">当前站端未开放设备参数读写。</p>
        <div v-if="'fields' in preview" class="pending-fields">
          <label v-for="name in preview.fields" :key="name">{{name}}<input disabled placeholder="暂未开放"></label>
        </div>
        <template v-else>
          <div class="bar"><label>开始时间 <input type="datetime-local" disabled></label><label>结束时间 <input type="datetime-local" disabled></label></div>
          <table><thead><tr><th v-for="name in preview.columns" :key="name">{{name}}</th></tr></thead>
            <tbody><tr><td :colspan="preview.columns.length" class="empty">{{titles[tab]}}暂未开放</td></tr></tbody>
          </table>
        </template>
        <div class="bar"><button v-for="name in preview.actions" :key="name" disabled>{{name}}</button></div>
      </template>
      <small v-if="!preview">站点快照 {{time(station.serverTime)}} (UTC+8)</small>
    </section>
  </div>
</dialog>
</template>
