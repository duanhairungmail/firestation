<script setup lang="ts">
import { computed, ref, onUnmounted, watch } from 'vue'
import { devicePath, labels, message, request, RequestError, time, type Device, type Latest, type Module, type Page, type Point, type Station, type StationProfile } from './api'
import Brand from '../Brand.vue'
import Substation from '../Substation.vue'
import LivePanel from './LivePanel.vue'
import SmokeCard from './SmokeCard.vue'
import ReferenceBar from './ReferenceBar.vue'
import FloorPreview from './FloorPreview.vue'
import { primary, useTrends } from './trends'
import { describe } from './smoke'
import Records from './Records.vue'
import Management, { type Section } from './Management.vue'
import AlarmCenter, { type View } from './AlarmCenter.vue'
import DeviceControls from './DeviceControls.vue'
import { alarmName, scope, smokeLevels, states, useOperations, useSound, type Alarm } from './operations'

const props = defineProps<{initial: Station}>()
const emit = defineEmits<{ logout: [], changed: [] }>()
const station = ref(props.initial)
function applyProfile(profile: StationProfile) {
  if (profile.stationId !== station.value.stationId || profile.revision < station.value.profileRevision) return
  station.value = {...station.value, name: profile.fields.name, profileRevision: profile.revision}
}
const ops = useOperations(station)
const {enabled, snapshot, ready, state, events, limit} = ops
const {enabled:soundOn, ringing, error:soundError, activate} = useSound(ops)
const center = ref<{view:View, device:string, alarmId?:string}>()
const controls = ref<Device>()
const warning = computed(()=>{
  if (!ready.value) return (ops.error.value || '告警状态待核') + (snapshot.value?'，保留上次告警':'')
  return snapshot.value?.status.filter(s=>s.state!=='VALID').map(s=>s.deviceId+' '+(states[s.state]||s.state)).join('、') || ''
})
function alarms(view:View='active', device='', alarmId?:string) {
  if (!enabled) {
    section.value = view==='stats'?'alarmStats':'alarms'
    return
  }
  section.value = undefined
  center.value = {view,device,alarmId}
}
function locate(a:Alarm) {
  center.value = undefined
  records.value = undefined
  selected.value = ''
  switchModule(a.module)
  openDevice(a.deviceId,a.loopNo||1)
}
function deviceSummary(id:string) {
  const active = events(id)
  if (!active.length) return state(id)==='VALID'?'无活动告警':'告警待核'
  // 同一批次的顺序由事件编号决定，卡片必须优先露出火警，故障单独计数。
  const faults = active.filter(a=>a.type.startsWith('FAULT_'))
  return [
    active.filter(a=>!a.type.startsWith('FAULT_')).map(a=>a.loopNo ? scope(a)+'越限' : alarmName(a)).join('、'),
    faults.length ? alarmName(faults[0]) + (faults.length>1?' 等 '+faults.length+' 项故障':'') : ''
  ].filter(Boolean).join(' · ')
}
let syncedAt = performance.now()
const module = ref<Module>(station.value.modules.includes('current') && location.hash === '#current'
  ? 'current' : station.value.modules[0])
const levels = ref<number[]>([])
const floor = ref<InstanceType<typeof FloorPreview>>()
const filter = ref('')
const keyword = ref('')
const cursors = ref([''])
const next = ref<string | null>(null)
const selected = ref('')
const categories = computed(()=>[
  {name:'报警信息', color:'hot', items:events(selected.value).filter(a=>!a.type.startsWith('FAULT_'))},
  {name:'设备故障', color:'warning', items:events(selected.value).filter(a=>a.type.startsWith('FAULT_'))}
])
const loop = ref(1)
const devices = ref<Latest[]>([])
const detail = computed(() => selected.value ? devices.value[0] : undefined)
const list = ref(false)
const section = ref<Section>()
const focusId = ref('')
const pageSize = ref(8)
const status = ref('')
const current = computed(() => module.value === 'current')
const records = ref<{block: string, point: Point} | 'frames'>()
const interval = ref(2)
const busy = ref(false)
const error = ref('')
let poll: number
let controller: AbortController | undefined
const timers: number[] = []

function invalidate() {
  timers.splice(0).forEach(clearTimeout)
  for (const device of devices.value) {
    for (const block of device.blocks) {
      if (block.freshness === 'FRESH') block.freshness = 'UNCERTAIN'
    }
  }
}
function stop() {
  clearTimeout(poll)
  controller?.abort()
  invalidate()
  busy.value = false
}
function schedule() {
  clearTimeout(poll)
  if (!records.value && !busy.value && !error.value && !document.hidden)
    poll = window.setTimeout(refresh, interval.value * 1000)
}
watch(interval, schedule)

// 清单只给区块摘要。每页按设备取一次完整快照，六路共享 C72，C00 始终单列。
async function refresh() {
  if (busy.value || records.value || document.hidden) return
  clearTimeout(poll)
  controller = new AbortController()
  const signal = controller.signal
  busy.value = true
  const start = performance.now()
  try {
    const info = await request<Station>('station', signal)
    if (info.runId !== props.initial.runId || info.stationId !== props.initial.stationId) {
      emit('changed')
      return
    }
    // 保存前发出的轮询可能晚到。保留刚保存的站名，其余采集状态仍按本轮刷新。
    if (info.profileRevision < station.value.profileRevision) {
      info.name = station.value.name
      info.profileRevision = station.value.profileRevision
    }
    if (info.networkRevision !== station.value.networkRevision) {
      cursors.value = ['']
      next.value = null
      controls.value = undefined
      if (selected.value && !info.plans.some(p => p.deviceId === selected.value)) selected.value = ''
      devices.value = []
    }
    station.value = info
    syncedAt = performance.now()
    const query = new URLSearchParams({module: module.value, limit: current.value ? '6' : String(pageSize.value)})
    if (keyword.value) query.set('keyword', keyword.value)
    const cursor = cursors.value.at(-1)
    if (cursor) query.set('cursor', cursor)
    const read = <T,>(path:string) => request<T>(path, signal, 'GET', undefined, info.networkRevision)
    const page = selected.value ? undefined : await read<Page<Device>>('devices?' + query)
    const ids = page ? page.items.map(d => d.deviceId) : [selected.value]
    const snapshots = await Promise.all(ids.map(async id => {
      const data = await read<Latest>(devicePath(id) + 'latest')
      if (data.module !== module.value || data.deviceId !== id) throw new Error('设备与请求不一致')
      return data
    }))
    if (signal.aborted || document.hidden) return
    invalidate()
    error.value = ''
    if (page) next.value = page.nextCursor
    devices.value = snapshots
    // 扣除本轮全部网络耗时。过期只撤销证明，保留原样本和采集时间。
    for (const device of devices.value) for (const b of device.blocks) {
      if (b.freshness !== 'FRESH') continue
      const left = start + b.remainingMs - performance.now()
      if (left > 0) timers.push(window.setTimeout(() => b.freshness = 'UNCERTAIN', left))
      else b.freshness = 'UNCERTAIN'
    }
  } catch (e) {
    if (!signal.aborted) {
      invalidate()
      // 跨窗口保存恰好发生在本轮多个 GET 之间。废弃整轮，下轮从最新站点计划开始。
      if (e instanceof RequestError && e.status === 409) {
        error.value = ''
        devices.value = []
        cursors.value = ['']
        next.value = null
        controller.abort()
        // 重读期间保持加载提示，避免暂时向值班人员显示“本站暂无设备”。
        poll = window.setTimeout(() => { busy.value = false; refresh() }, 500)
        return
      }
      error.value = message(e)
    }
  } finally {
    if (!signal.aborted) {
      busy.value = false
      schedule()
    }
  }
}
function reload() {
  stop()
  devices.value = []
  next.value = null
  error.value = ''
  refresh()
}
function homeAfterChange() {
  records.value = undefined
  cursors.value = ['']
  reload()
}
function search() {
  keyword.value = filter.value.trim()
  cursors.value = ['']
  reload()
}
function switchModule(value: Module) {
  status.value=''
  focusId.value=''
  loop.value=1
  module.value = value
  filter.value = ''
  history.replaceState(null, '', '#' + value)
  search()
}
function managedDetail(id:string,no=1) {
  section.value=undefined
  records.value=undefined
  openDevice(id,no)
}
const circuit=computed(()=>detail.value?.loops.find(l=>l.loopNo===loop.value))
function openDevice(id: string, no = 1) {
  if(id) focusId.value=id
  selected.value = id
  loop.value = no
  reload()
}
function visibility() {
  if (document.hidden) stop()
  else if (!error.value) refresh()
}
function loops(d: Latest) {
  return station.value.plans.find(p => p.deviceId === d.deviceId && p.block === 'C72')?.loops ?? []
}
function leakage(d: Latest, no: number) {
  return d.blocks.find(b => b.block === 'C72')?.reading.points.find(p => p.scopeNo === no && p.metric === 'totalLeakage')
}
watch(records, value => value ? stop() : refresh())
document.addEventListener('visibilitychange', visibility)
onUnmounted(() => {
  stop()
  document.removeEventListener('visibilitychange', visibility)
})
// 设备计数按本页整机去重，告警数来自全站快照。两个模块的采集区块仍单独标明时效。
const descriptions = computed(()=>new Map(devices.value.map(d=>[d.deviceId,
  describe(d, station.value.brokerState==='SUBSCRIBED', events(d.deviceId),state(d.deviceId))])))
const info = (d:Latest)=>descriptions.value.get(d.deviceId)!
const filters = computed(()=>[
  ['valid','全部有效'],['other','存在待核或缺测'],['missing','存在缺测'],['offline','离线'],
  ...(!current.value && enabled ? [['normal','正常'],...smokeLevels.map(name=>[name,name]),['fault','故障']] : [])
])
function matches(d:Latest, key:string) {
  const s = info(d)
  switch(key){
    case '': return true
    case 'valid': return s.fresh
    case 'other': return !s.fresh
    case 'missing': return d.blocks.some(b=>b.freshness==='UNKNOWN')
    case 'offline': return s.offline
    case 'normal': return s.badge==='正常'
    case 'fault': return s.fault
    default: return s.levels.some(a=>alarmName(a)===key)
  }
}
const shown = computed(()=>devices.value.filter(d=>matches(d,status.value)))
const focus = computed(()=>detail.value ?? shown.value.find(d=>d.deviceId===focusId.value)
  ?? shown.value.find(d=>!current.value && info(d).levels.length) ?? shown.value[0])
const entries = computed(()=>shown.value.flatMap(d=>d.blocks.map(b=>({d,b})))
  .sort((a,b)=>(b.b.reading.receivedAt??0)-(a.b.reading.receivedAt??0)))
const latestEvents = computed(()=>[...(snapshot.value?.active??[])].sort((a,b)=>b.firstAt-a.firstAt).slice(0,3))
const eventLabel = (a:Alarm)=>devices.value.find(d=>d.deviceId===a.deviceId)?.name || a.deviceId
const stats = computed(()=>{
  function metric(key:string,title:string,icon:string,color:string) {
    const n = devices.value.filter(d=>matches(d,key)).length
    return {title,icon,color,n:!devices.value.length && (busy.value||error.value)?'—':n,unit:'台',
      pressed:status.value===key, action:()=>status.value=status.value===key?'':key}
  }
  return [
    metric('','本页设备','server','blue'),metric('valid','本页有效','online','green'),
    ...(enabled?[
      {title:'全站活动事件',icon:'warning',color:'red',n:snapshot.value?.active.length??'—',unit:'条',pressed:undefined,action:()=>alarms()},
      {title:'全站待确认',icon:'bell',color:'gold',n:snapshot.value?.unconfirmed??'—',unit:'条',pressed:undefined,action:()=>alarms('unconfirmed')}
    ]:[metric('other','本页待核或缺测','warning','gold'),metric('missing','本页存在缺测','offline','gray')])
  ]
})
const trendDevices = computed(()=>records.value ? [] : current.value || selected.value ? (focus.value?[focus.value]:[]) : shown.value)
const minutes = ref(30)
const seriesFor = useTrends(()=>trendDevices.value,()=>loop.value,()=>focus.value,()=>minutes.value)
const tone = (d:Latest)=>current.value?'blue':info(d).tone
const active = computed(()=>focus.value && primary(focus.value,loop.value))
function historyForFocus(){
  if (!focus.value || !active.value) return
  const device=focus.value
  focusId.value=device.deviceId
  selected.value=device.deviceId
  devices.value=[device]
  records.value=active.value
}
function home(table=false) {
  section.value=undefined
  list.value=table
  if (selected.value) {
    records.value=undefined
    openDevice('',loop.value)
  }
}
function selectCard(d:Latest,n=1) {
  focusId.value=d.deviceId
  loop.value=n
}
async function fullscreen(){
  if(document.fullscreenElement) await document.exitFullscreen()
  else await document.documentElement.requestFullscreen()
}
refresh()
</script>
<template>
<div class="lt online" :class="{interactive:enabled}">
<header>
  <Brand/>
  <nav>
    <button :class="{on:!selected&&!list}" @click="home()"><ico n="grid"/>实时监测</button>
    <button id="alarm-nav" aria-label="告警中心" @click="alarms()"><ico n="bell"/>告警中心<small v-if="!enabled" class="pending">暂未开放</small>
      <b v-else class="alarm-count" :class="{lit:snapshot?.active.length}">{{snapshot?.active.length??'—'}}</b>
    </button>
    <button :class="{on:!!selected&&!records}" :disabled="!focus" @click="focus&&openDevice(focus.deviceId,loop);records=undefined"><ico n="server"/>设备详情</button>
    <button :class="{on:records&&records!=='frames'}" :disabled="!active||!!records" @click="historyForFocus"><ico n="chart"/>历史报表</button>
    <button :class="{on:!selected&&list}" @click="home(true)"><ico n="server"/>设备台账</button>
    <button id="admin-nav" @click="section='site'"><ico n="settings"/>系统管理</button>
  </nav>
  <div class="headright"><span class="demo">{{station.simulation?'模拟站':'站端'}} · {{enabled?'联调':'采集只读'}}</span>
    <time>{{time(station.serverTime).slice(11,19)}}</time>
    <button id="logout" @click="emit('logout')">退出登录</button>
    <button class="icon" title="切换全屏" aria-label="切换全屏" @click="fullscreen"><ico n="full"/></button>
  </div>
</header>
<main>
  <div v-if="enabled" class="ops-strip">
    <button :class="snapshot?.active.length?'hot':'blue'" @click="alarms()"><ico n="bell"/>全站活动 {{snapshot?.active.length??'—'}}</button>
    <button class="warning" @click="alarms('unconfirmed')">未确认 {{snapshot?.unconfirmed??'—'}}</button>
    <button @click="alarms('stats')">告警统计</button>
    <span role="status" class="warning" v-if="warning">{{warning}}</span>
    <span class="spacer"></span>
    <span v-if="soundError" role="alert">{{soundError}}</span>
    <button id="sound" :class="{hot:ringing}" :aria-pressed="soundOn" title="仅在本页可见时提醒活动且未确认的告警" @click="activate()">{{soundOn?'本机静音':'启用本机声音'}}</button>
    <button @click="activate(true)">试听</button>
  </div>
  <section v-if="!selected" class="summary">
    <Substation/>
    <div class="site"><strong :title="station.name">{{station.name}}</strong>
      <div><i class="dot" :class="station.brokerState==='SUBSCRIBED'&&!error?'green':'gold'"></i>
        {{error?'连接待核实':station.brokerState==='SUBSCRIBED'?'MQTT 已订阅':'MQTT 离线'}} · {{time(station.serverTime).slice(0,10)}}
      </div>
    </div>
    <button v-for="m in stats" :key="m.title" class="stat" :aria-pressed="m.pressed" @click="m.action">
      <span class="badge" :class="m.color"><ico :n="m.icon"/></span>
      <div><small>{{m.title}}</small><b :class="m.color">{{m.n}}</b> <small>{{m.unit}}</small></div>
    </button>
  </section>
  <div v-if="station.storageState==='PAUSED'" class="warning">存储暂停 {{station.pausedBuses.join('、')}}</div>
  <div v-if="error && !records" role="alert">{{error}}　自动刷新已暂停，已有读数仅供核对。</div>
  <div :class="{work:!selected}">
    <section :class="{matrix:!selected}">
      <div v-if="!selected" class="tools wrap">
        <div class="seg">
          <button v-for="m in station.modules" :key="m" :data-module="m" :class="{active:module===m}" @click="switchModule(m)">
            <ico :n="m==='current'?'bolt':'wind'"/>{{labels[m]}}
          </button>
        </div>
        <button class="link" @click="floor?.open()"><ico n="pin"/>平面图</button>
        <span class="fill"></span>
        <select v-if="!current" aria-label="每页台数" v-model.number="pageSize" @change="search"><option v-for="n in [2,4,6,8,16]" :key="n" :value="n">{{n}}台/页</option></select>
        <select v-model="status" aria-label="本页时效"><option value="">本页全部状态</option><option v-for="[key,name] in filters" :key="key" :value="key">{{name}}</option></select>
        <form class="row" @submit.prevent="search">
          <label class="search"><ico n="search"/><input type="search" v-model="filter" aria-label="设备筛选" maxlength="64" placeholder="名称或编号"></label>
          <button class="primary">查询</button><button type="button" class="secondary" @click="filter='';status='';search()">重置</button>
        </form>
        <button class="secondary" @click="list=!list">{{list?'卡片':'列表'}}</button>
      </div>
      <div v-else class="bar toolbar">
        <button v-if="records" @click="records=undefined">返回详情</button>
        <button v-else @click="home(list)">返回首页</button>
        <strong>{{detail?.name}} · {{selected}}</strong>
        <span v-if="detail">{{detail.busId}} / 从站 {{detail.slaveAddr}}</span>
        <template v-if="records && records!=='frames'">
          <span class="spacer"></span>
          <button @click="section='stats'">设备统计</button>
          <button @click="alarms('stats',selected)">设备告警统计 <small v-if="!enabled" class="pending">暂未开放</small></button>
        </template>
        <template v-if="detail&&!records">
          <button v-for="no in loops(detail)" :key="no" :class="{active:loop===no}" @click="loop=no">{{no}} 路</button>
          <span class="install-text" v-if="current" :title="circuit?.location">{{circuit?.alias || '第 '+loop+' 路'}} · {{circuit?.location || '未定位'}}</span>
          <span class="install-text" v-else :title="detail.location">{{detail.location || '未定位'}}</span>
          <span class="spacer"></span><button @click="records='frames'">原帧核对</button>
        </template>
      </div>
      <Records v-if="records" :device="selected" :target="records" :server-offset="station.serverTime-syncedAt"/>
      <div v-else-if="!devices.length" class="box empty">{{busy?'正在读取站端数据…':error?'未取得设备快照':keyword?'无匹配设备':'本站暂无设备'}}</div>
      <template v-else-if="detail">
        <div class="detail-layout">
          <div class="detail-data">
            <div class="bar controls">
              <button @click="section='parameters'">设备参数</button>
              <button v-if="current" @click="section='loops'">六回路管理</button>
              <button @click="section='locations'">安装位置</button>
              <template v-if="enabled">
                <button @click="alarms('unconfirmed',selected)">告警确认</button>
                <button @click="alarms('history',selected)">告警记录</button>
                <button class="active" @click="controls=detail">设备控制</button>
                <small class="pending">设备参数暂未开放</small>
              </template>
              <template v-else>
                <template v-if="!current"><button disabled>消音</button><button disabled>复位</button><button disabled>自检</button></template>
                <button disabled>告警确认</button><small class="pending">设备参数与控制暂未开放</small>
              </template>
            </div>
            <section v-if="enabled" class="panel signal-panel">
              <div class="bar">
                <h3>活动告警 · {{snapshot?events(selected).length:'—'}}</h3>
                <b :class="state(selected)==='VALID'?'FRESH':'warning'">{{states[state(selected)] || state(selected)}}</b>
                <small>最近有效 {{time(snapshot?.status.find(s=>s.deviceId===selected)?.lastValidAt??null)}}</small>
                <span class="spacer"></span><button @click="alarms('active',selected)">查看全部</button>
              </div>
              <div v-if="current" class="bar"><button v-for="n in loops(detail)" :key="n" :class="{hot:limit(selected,n)}" @click="loop=n">
                {{n}} 路 · {{limit(selected,n)?'越限':state(selected)!=='VALID'?'待核':leakage(detail,n)?.enabled===false?'停用':'无越限'}}
              </button></div>
              <template v-for="category in categories" :key="category.name">
                <small v-if="category.items.length">{{category.name}}　显示 {{Math.min(5,category.items.length)}} / {{category.items.length}}</small>
                <div v-for="a in category.items.slice(0,5)" :key="a.alarmId" class="signal-line">
                  <b :class="category.color">{{scope(a)}} · {{alarmName(a)}}</b>
                  <span>{{time(a.firstAt)}}　{{a.confirmedAt?'已确认':'未确认'}}</span>
                </div>
              </template>
              <small v-if="!events(selected).length">{{deviceSummary(selected)}}</small>
            </section>
            <section class="panel" v-for="b in detail.blocks" :key="b.block" :data-block="b.block">
              <div class="bar">
                <h3>{{b.block}}</h3><b :class="b.freshness">{{labels[b.freshness]}}</b>
                <span>{{b.reason}}　{{time(b.reading.receivedAt)}}</span>
                <span>最近通信 {{b.lastResult || '—'}} · 线路 {{b.line.task}} / {{b.line.storage}}</span>
                <span class="spacer"></span>{{b.reading.ruleVersion}}
              </div>
              <p>批次 {{b.reading.sampleId || '—'}}　请求 {{b.reading.requestId || '—'}}</p>
              <table>
                <thead><tr><th>指标</th><th>原始字</th>
                  <template v-if="b.block==='C72'"><th>旧版值</th><th>协议对照</th><th>回路配置</th></template>
                  <th v-else>{{current ? '十六进制' : '读数'}}</th>
                  <th>依据</th><th>查询</th></tr></thead>
                <tbody><tr v-for="p in b.reading.points.filter(p=>!p.scopeNo || p.scopeNo===loop)" :key="p.metric" :data-metric="p.metric">
                  <td :class="{hot:enabled&&p.metric==='totalLeakage'&&limit(selected,loop)}">{{labels[p.metric] || p.metric}}</td><td>{{p.raw ?? '—'}}</td>
                  <template v-if="b.block==='C72'"><td>{{p.legacyValue ?? '—'}} {{p.legacyUnit}}</td><td>{{p.protocolValue ?? '—'}}</td><td>{{p.enabled ? '启用' : '停用'}}</td></template>
                  <td v-else>{{p.hex ?? p.value ?? '—'}} {{p.unit}}</td>
                  <td>{{p.source}}</td>
                  <td><button :data-history="p.metric" @click="records={block:b.block,point:p}">历史</button></td>
                </tr></tbody>
              </table>
            </section>
          </div>
          <aside><LivePanel v-if="active" v-model:minutes="minutes" :device="detail" :target="active" :series="seriesFor(detail)" :levels="levels" :tone="tone(detail)" @history="historyForFocus"/>
            <section class="box info"><h2>终端信息</h2>
              <p>站点　{{station.name}}</p><p>模块　{{labels[module]}}</p>
              <p>总线　{{detail.busId}}　/　从站 {{detail.slaveAddr}}</p>
              <p>整机位置　{{detail.location||'未定位'}}</p>
              <p>安装地址　{{detail.siteAddress||'未配置'}}</p>
              <template v-if="circuit">
                <p>{{loop}} 路　{{circuit.alias||'别名未配置'}} · {{circuit.enabled?'启用':'停用'}}</p>
                <p>回路位置　{{circuit.location||'未定位'}}</p>
                <p>起点　{{circuit.startPoint||'未配置'}}</p><p>终点　{{circuit.endPoint||'未配置'}}</p>
                <p>线缆型号　{{circuit.model||'未配置'}}</p><p>规格　{{circuit.specification||'未配置'}}</p>
              </template>
              <p>MQTT　{{station.brokerState==='SUBSCRIBED'?'已订阅':'离线'}}</p>
              <p>存储　{{station.storageState}}</p>
            </section>
          </aside>
        </div>
      </template>
      <div v-else-if="!shown.length" class="box empty">本页无匹配状态的设备　<button class="link" @click="status=''">清除筛选</button></div>
      <div v-else-if="list" class="box ledger">
        <div class="bar"><h2>设备台账</h2><button @click="section='devices'">管理设备</button></div>
        <table><thead><tr><th>设备名称</th><th>编号</th><th>整机位置</th><th>总线 / 从站</th><th v-if="!current">热释离子数</th><th>通信</th><th>采集时效</th><th>操作</th></tr></thead>
          <tbody><tr v-for="d in shown" :key="d.deviceId" :class="{picked:d===focus}" @click="selectCard(d)">
            <td>{{d.name}}<div v-if="enabled" :class="{hot:events(d.deviceId).length}">{{deviceSummary(d.deviceId)}}</div></td><td>{{d.deviceId}}</td><td class="install-text" :title="d.location">{{d.location||'未定位'}}</td><td>{{d.busId}} / {{d.slaveAddr}}</td>
            <td v-if="!current">{{info(d).point?.value??'—'}} {{info(d).point?.unit}}</td>
            <td>{{info(d).communication}}</td>
            <td><div v-for="b in d.blocks" :class="b.freshness">{{b.block}} · {{labels[b.freshness]}}</div></td>
            <td><button class="link" @click.stop="openDevice(d.deviceId)">详情 ›</button></td>
          </tr></tbody>
        </table>
      </div>
      <div v-else-if="!current" class="deck smoke-grid" :class="'count-'+pageSize">
        <SmokeCard v-for="d in shown" :key="d.deviceId" :device="d" :info="info(d)" :selected="d===focus"
          :series="seriesFor(d)" :state="enabled?state(d.deviceId):undefined" :summary="deviceSummary(d.deviceId)"
          @select="selectCard(d)" @detail="openDevice(d.deviceId)" @alarms="alarms('active',d.deviceId)"/>
      </div>
      <div v-else class="deck currents" :class="{solo:shown.length===1}">
        <article class="sensor" v-for="d in shown" :key="d.deviceId" :data-id="d.deviceId"
          :class="{selected:d===focus}" @click="selectCard(d)" @dblclick="openDevice(d.deviceId)">
          <div class="row"><strong :title="d.name">{{d.name}}</strong><span class="fill"></span>
            <button class="device-heading link" @click.stop="openDevice(d.deviceId)">详情 <ico n="right"/></button>
          </div>
          <div class="code">{{d.deviceId}}　·　{{d.busId}} / 从站 {{d.slaveAddr}}</div>
          <div v-if="enabled" class="signal-line">
            <button :class="events(d.deviceId).length?'hot':'blue'" @click.stop="alarms('active',d.deviceId)">{{deviceSummary(d.deviceId)}}</button>
            <small :class="state(d.deviceId)==='VALID'?'FRESH':'warning'">{{states[state(d.deviceId)] || state(d.deviceId)}}</small>
          </div>
          <section v-for="b in d.blocks" :key="b.block" class="block">
            <div class="row stamp"><span>{{b.block}}</span><span class="state" :class="b.freshness" :title="b.reason||''">
              <i class="dot"></i>{{labels[b.freshness]}}</span>
              <span class="fill"></span><small :title="time(b.reading.receivedAt)">{{time(b.reading.receivedAt).slice(11,19)||'—'}}</small>
            </div>
            <div v-if="b.block==='C72'" class="loops">
              <button v-for="no in loops(d)" :key="no" class="loop-tile circuit" :class="{selected:d===focus&&no===loop,red:limit(d.deviceId,no)}"
                @click.stop="openDevice(d.deviceId,no)" @focus="selectCard(d,no)" @mouseenter="selectCard(d,no)">
                <span>{{no}} 路 {{limit(d.deviceId,no)?'· 越限':leakage(d,no)?.enabled===false?'· 停用':''}}</span>
                <b>{{leakage(d,no)?.raw??'—'}}</b><small class="install-text" :title="d.loopLocations[no]">{{d.loops.find(l=>l.loopNo===no)?.alias || d.loopLocations[no] || '未定位'}}</small>
              </button>
            </div>
            <div v-else class="values">
              <div v-for="p in b.reading.points" :key="p.metric">
                <small><ico :n="({temperature:'temp',humidity:'water',voltage:'bolt'} as Record<string,string>)[p.metric]||'chart'"/>{{labels[p.metric]||p.metric}}</small>
                <div><b>{{p.hex??p.value??'—'}}</b> {{p.unit}}</div>
              </div>
            </div>
            <small class="reason" v-if="b.reason">{{b.reason==='OFFLINE'?'通信离线':b.reason}}</small>
          </section>
        </article>
      </div>
      <div v-if="!selected" class="row pager">
        <ReferenceBar v-if="!current" v-model="levels"/>
        <span class="fill"></span>
        <small>{{!devices.length && (busy || error) ? '本页 —' : '本页 '+shown.length+' / '+devices.length+' 台'}}</small>
        <button id="device-nav" @click="section='devices'">设备管理</button>
        <button :disabled="cursors.length===1" @click="cursors.pop();reload()">上一页</button>
        <span>第 {{cursors.length}} 页</span>
        <button :disabled="!next" @click="next&&cursors.push(next);reload()">下一页</button>
      </div>
    </section>
    <aside v-if="!selected">
      <LivePanel v-if="focus&&active" v-model:minutes="minutes" :device="focus" :target="active" :series="seriesFor(focus)" :levels="levels" :tone="tone(focus)"
        home :offline="!current && info(focus).offline" @detail="openDevice(focus.deviceId,loop)" @history="historyForFocus"/>
      <section v-else class="box"><h2>实时趋势</h2><p class="muted">暂无可显示的指标</p></section>
      <section v-if="enabled" class="box alarms">
        <div class="row"><h2>最新活动事件</h2><span class="fill"></span><button class="link" @click="alarms('history')">全部事件 <ico n="right"/></button></div>
        <button class="event" v-for="a in latestEvents" :key="a.alarmId" @click="alarms('active','',a.alarmId)">
          <span class="badge" :class="a.type.startsWith('FAULT_')?'gold':'red'"><ico n="warning"/></span>
          <div><b :title="a.deviceId">{{eventLabel(a)}}</b><small>{{scope(a)}} · {{alarmName(a)}}</small></div>
          <span class="fill"></span><div class="right"><time :title="time(a.firstAt)">{{time(a.firstAt).slice(11,19)}}</time>
            <small :class="a.confirmedAt?'green':'gold'">{{a.confirmedAt?'已确认':'待确认'}}</small></div>
        </button>
        <p v-if="!latestEvents.length" class="muted">{{ready?'暂无活动事件':'告警状态待核'}}</p>
      </section>
      <section v-else class="box alarms"><div class="row"><h2>采集动态</h2><span class="fill"></span><small>最近区块</small></div>
        <button class="event" v-for="{d,b} in entries.slice(0,3)" :key="d.deviceId+b.block" @click="openDevice(d.deviceId)">
          <span class="badge" :class="b.freshness==='FRESH'?'green':'gold'"><ico :n="b.freshness==='FRESH'?'online':'warning'"/></span>
          <div><b>{{d.name}}</b><small>{{b.block}} · {{b.lastResult==='COMMITTED'?'已入库':b.lastResult||'等待通信'}}</small></div>
          <span class="fill"></span><div class="right"><time>{{time(b.reading.receivedAt).slice(11,19)||'—'}}</time>
            <small>{{labels[b.freshness]}}</small></div>
        </button>
        <p v-if="!entries.length" class="muted">暂无区块信息</p>
      </section>
    </aside>
  </div>
  <footer class="wrap">
    <span>{{enabled?'模拟告警与控制仅供联调。':current?'总泄漏电流显示原始字，倍率、单位及状态位待核。':'告警与故障判定暂未开放。'}}时效按区块独立判定。</span>
    <button v-if="!current" class="link" @click="section='power'">电源管理 <small class="pending">暂未开放</small></button>
    <span>站点快照 {{time(station.serverTime).slice(0,19)}} (UTC+8)</span>
    <div class="row" v-if="!records">
      <select aria-label="刷新间隔" v-model.number="interval"><option v-for="n in [1,2,5,10,30]" :key="n" :value="n">{{n}} 秒</option></select>
      <button id="refresh" class="link" :disabled="busy" @click="refresh"><ico n="refresh"/>{{error?'重试':'刷新'}}</button>
    </div>
  </footer>
</main>
<FloorPreview ref="floor" :devices="shown" :module="module" :revision="station.networkRevision" :describe="info"
  @detail="openDevice" @locations="section='locations'"/>
<Management v-if="section" :initial="section" :station="station" :module="module" :device="focus" :loop="loop"
  :error="error" @profile="applyProfile" @close="section=undefined" @ledger="home(true)" @alarms="alarms($event)"
  @network="homeAfterChange" @detail="managedDetail"/>
<AlarmCenter v-if="center" :initial="center.view" :device="center.device" :alarm-id="center.alarmId" :station="station" :revision="snapshot?.active" :warning="warning"
  @close="center=undefined" @changed="ops.refresh" @device="locate"/>
<DeviceControls v-if="controls" :device="controls" :state="state(controls.deviceId)" @changed="ops.refresh" @close="controls=undefined"/>
</div>
</template>
