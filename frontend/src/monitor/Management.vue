<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { labels, time, type Latest, type Module, type Station } from './api'

const titles = {
  site:'站点信息', devices:'设备管理', gateways:'网关管理', locations:'位置管理', map:'平面图',
  parameters:'设备参数设置', io:'报警信号 IO 管理', settings:'系统设置',
  alarms:'告警记录', alarmStats:'设备告警统计', stats:'设备统计', power:'电源管理', audit:'日志查询',
}
export type Section = keyof typeof titles
const props = defineProps<{
  initial: Section, station: Station, module: Module, device?: Latest, loop: number, error: string
}>()
const emit = defineEmits<{close: [], ledger: [], alarms:['history'|'stats']}>()
const enabled = props.station.simulation && props.station.operationsEnabled
function select(key:Section) {
  if (enabled && (key==='alarms' || key==='alarmStats')) emit('alarms',key==='alarms'?'history':'stats')
  else tab.value=key
}
const dialog = ref<HTMLDialogElement>()
const tab = ref<Section>(props.initial)
const current = computed(() => props.module === 'current')
const menus = computed(() => (Object.keys(titles) as Section[]).filter(k => k !== 'power' || !current.value))
onMounted(() => dialog.value?.showModal())

// 站点计划覆盖整站。按设备编号去重，不能用区块数或首页当前页推算设备总数。
const totals = computed(() => props.station.modules.map(module => {
  const plans = props.station.plans.filter(p => p.module === module)
  return { module, devices: new Set(plans.map(p => p.deviceId)).size, blocks: plans.length }
}))
const plans = computed(() => props.station.plans.filter(p => p.module === props.module))

// 尚未提供接口的表格只有列名和禁用控件，避免把未开放误读为零告警或设备正常。
type Preview = ({ fields: string[] } | { columns: string[] }) & { actions: string[] }
const pending = computed<Partial<Record<Section, Preview>>>(() => ({
  map: { fields:['平面图名称','所属位置'], actions:['上传平面图','设备定位','删除'] },
  locations: { fields:['位置名称','所属区域'], actions:['新增','修改','删除'] },
  parameters: {
    fields: current.value ? ['I0 设置','IR 设置','开路设置','过压设置','欠压设置','温湿度设置','设备时间']
      : ['基础信息','设置参数','告警参数','工厂参数'],
    actions: enabled ? ['读取','设置'] : current.value ? ['读取','设置','回路设置','告警清除'] : ['读取','设置','消音','复位','自检']
  },
  io: { fields:['输出端口','关联设备','输出状态'], actions:['设备选型','切换输出','保存'] },
  settings: { fields:['用户管理','采集任务周期','告警阈值','报警设置'], actions:['新增用户','保存','暂停采集','数据备份','数据还原','软件升级'] },
  alarms: { columns:['发生时间','设备名称','位置','告警类型','告警内容','状态','确认人'], actions:['查询','确认','全部确认','导出 CSV'] },
  alarmStats: { columns:['设备名称','告警类型','发生次数','已确认','未确认'], actions:['查询','导出 CSV'] },
  power: { columns:['采集时间','交流电压','直流电压','电源状态'], actions:['数据查询','告警查询','告警复位'] },
  audit: { columns:['操作时间','账号','模块','操作','目标','结果'], actions:['查询','重置','导出 CSV'] },
}))
const preview = computed(() => pending.value[tab.value])
</script>

<template>
<dialog ref="dialog" class="management" aria-labelledby="section-title" @close="emit('close')">
  <div class="bar">
    <h2 id="section-title">{{titles[tab]}}</h2>
    <span v-if="preview" class="pending">暂未开放</span>
    <span v-else class="blue">只读</span>
    <span class="spacer"></span>
    <small>{{station.name}} · {{labels[module]}}</small>
    <button autofocus @click="dialog?.close()">关闭</button>
  </div>
  <div class="management-body">
    <div class="sections" aria-label="管理菜单">
      <button v-for="key in menus" :key="key" :aria-current="tab===key?'page':undefined" @click="select(key)">
        {{titles[key]}}<small v-if="key in pending && !(enabled && (key==='alarms'||key==='alarmStats'))">暂未开放</small>
      </button>
    </div>
    <section class="management-content" :key="tab">
      <p v-if="error" role="alert">{{error}}　数据更新已暂停</p>
      <template v-if="tab==='site'">
        <dl>
          <dt>站点编号</dt><dd>{{station.stationId}}</dd>
          <dt>站点名称</dt><dd>{{station.name}}</dd>
          <dt>已启用模块</dt><dd>{{station.modules.map(m=>labels[m]).join('、')}}</dd>
          <dt>站端时区</dt><dd>{{station.timeZone}}</dd>
          <dt>MQTT</dt><dd>{{station.brokerState}}</dd>
          <dt>采集存储</dt><dd>{{station.storageState}} {{station.pausedBuses.join('、')}}</dd>
        </dl>
        <div class="bar"><button disabled>编辑站点</button><button disabled>保存</button><span class="pending">站点配置暂未开放</span></div>
      </template>
      <template v-else-if="tab==='devices'">
        <div class="bar"><h3>采集计划</h3><span class="spacer"></span><button @click="emit('ledger')">查看设备台账</button></div>
        <table><thead><tr><th>设备编号</th><th>总线 / 从站</th><th>区块</th><th>协议配置</th></tr></thead>
          <tbody><tr v-for="p in plans" :key="p.deviceId+p.block"><td>{{p.deviceId}}</td><td>{{p.busId}} / {{p.slave}}</td><td>{{p.block}}</td><td>{{p.profile}}</td></tr></tbody>
        </table>
        <div class="bar"><button v-for="name in ['新增','修改','删除','安装图片','位置',...(current?['终端']:[])]" :key="name" disabled>{{name}}</button><span class="pending">设备配置暂未开放</span></div>
      </template>
      <template v-else-if="tab==='gateways'">
        <h3>总线状态</h3>
        <table><thead><tr><th>总线</th><th>采集任务</th><th>存储</th><th>最近进度 (UTC+8)</th></tr></thead>
          <tbody><tr v-for="(line,id) in station.lines" :key="id"><td>{{id}}</td><td>{{line.task}}</td><td>{{line.storage}}</td><td>{{time(line.progressAt)}}</td></tr></tbody>
        </table>
        <div class="bar"><button disabled>新增网关</button><button disabled>修改主题</button><button disabled>删除</button><span class="pending">网关配置暂未开放</span></div>
      </template>
      <template v-else-if="tab==='stats'">
        <h3>本站采集计划</h3>
        <table><thead><tr><th>模块</th><th>配置设备数</th><th>采集区块数</th></tr></thead>
          <tbody><tr v-for="row in totals" :key="row.module"><td>{{labels[row.module]}}</td><td>{{row.devices}}</td><td>{{row.blocks}}</td></tr></tbody>
        </table>
        <button v-if="enabled" class="link" @click="select('alarmStats')">查看设备告警统计</button>
        <p v-else class="pending">按预警、火警和故障状态统计暂未开放</p>
      </template>
      <template v-else-if="preview">
        <p v-if="tab==='parameters' && device">{{device.name}} · {{device.deviceId}} {{current?' · '+loop+' 路':''}}</p>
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
