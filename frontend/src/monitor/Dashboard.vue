<script setup lang="ts">
import { computed, ref, onUnmounted, watch } from 'vue'
import { devicePath, labels, message, request, time, type Device, type Latest, type Module, type Page, type Point, type Station } from './api'
import Records from './Records.vue'

const props = defineProps<{initial: Station}>()
const emit = defineEmits<{ logout: [], changed: [] }>()
const station = ref(props.initial)
let syncedAt = performance.now()
const module = ref<Module>(station.value.modules.includes('current') && location.hash === '#current'
  ? 'current' : station.value.modules[0])
const filter = ref('')
const keyword = ref('')
const cursors = ref([''])
const next = ref<string | null>(null)
const selected = ref('')
const loop = ref(1)
const devices = ref<Latest[]>([])
const detail = computed(() => selected.value ? devices.value[0] : undefined)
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
    station.value = info
    syncedAt = performance.now()
    const query = new URLSearchParams({module: module.value, limit: current.value ? '6' : '16'})
    if (keyword.value) query.set('keyword', keyword.value)
    const cursor = cursors.value.at(-1)
    if (cursor) query.set('cursor', cursor)
    const page = selected.value ? undefined : await request<Page<Device>>('devices?' + query, signal)
    const ids = page ? page.items.map(d => d.deviceId) : [selected.value]
    const snapshots = await Promise.all(ids.map(async id => {
      const data = await request<Latest>(devicePath(id) + 'latest', signal)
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
function search() {
  keyword.value = filter.value.trim()
  cursors.value = ['']
  reload()
}
function switchModule(value: Module) {
  module.value = value
  filter.value = ''
  history.replaceState(null, '', '#' + value)
  search()
}
function openDevice(id: string, no = 1) {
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
refresh()
</script>

<template>
<main class="station online">
  <header>
    <h1>{{labels[module]}}监测系统</h1>
    <nav><button id="logout" @click="emit('logout')">退出登录</button></nav>
  </header>
  <div class="monitor-body">
    <div class="bar">
      <strong>{{station.name}}</strong>
      <span class="tag">{{station.simulation ? '模拟站' : '站端'}} · 只读</span>
      <span :class="{warning: station.brokerState !== 'SUBSCRIBED'}">MQTT {{station.brokerState === 'SUBSCRIBED' ? '已订阅' : '离线'}}</span>
      <span v-if="station.storageState === 'PAUSED'" class="warning">存储暂停 {{station.pausedBuses.join('、')}}</span>
      <span class="spacer"></span>
      <template v-if="!records">
        <select aria-label="刷新间隔" v-model.number="interval"><option v-for="n in [1,2,5,10,30]" :key="n" :value="n">{{n}} 秒</option></select>
        <button id="refresh" :disabled="busy" @click="refresh">{{error ? '重试' : '刷新'}}</button>
      </template>
      <span>站点快照 {{time(station.serverTime).slice(0,19)}} (UTC+8)</span>
    </div>
    <div v-if="error && !records" role="alert">{{error}}　自动刷新已暂停，已有读数仅供核对。</div>
    <div v-if="!selected" class="bar toolbar">
      <button v-for="m in station.modules" :key="m" :data-module="m" :class="{active: module === m}" @click="switchModule(m)">{{labels[m]}}</button>
      <form @submit.prevent="search">
        <input v-model="filter" aria-label="设备筛选" maxlength="64" placeholder="设备名称或编号">
        <button>查询</button><button type="button" @click="filter='';search()">重置</button>
      </form>
      <span class="spacer"></span>
      <button :disabled="cursors.length === 1" @click="cursors.pop();reload()">上一页</button>
      <span>第 {{cursors.length}} 页</span>
      <button :disabled="!next" @click="next && cursors.push(next);reload()">下一页</button>
    </div>
    <div v-else class="bar toolbar">
      <button v-if="records" @click="records=undefined">返回详情</button>
      <button v-else @click="openDevice('')">返回首页</button>
      <strong>{{detail?.name}} · {{selected}}</strong>
      <span v-if="detail">{{detail.busId}} / 从站 {{detail.slaveAddr}}</span>
      <template v-if="detail && !records">
        <button v-for="no in loops(detail)" :key="no" :class="{active: loop===no}" @click="loop=no">{{no}} 路</button>
        <span v-if="current">{{detail.loopLocations[loop] || '位置未配置'}}</span>
        <span class="spacer"></span><button @click="records='frames'">原帧核对</button>
      </template>
    </div>
    <Records v-if="records" :device="selected" :target="records" :server-offset="station.serverTime - syncedAt"/>
    <p v-else-if="!devices.length && !error" class="empty">{{busy ? '正在读取站端数据…' : keyword ? '无匹配设备' : '本站暂无设备'}}</p>
    <template v-else-if="detail">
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
            <td>{{labels[p.metric] || p.metric}}</td><td>{{p.raw ?? '—'}}</td>
            <template v-if="b.block==='C72'"><td>{{p.legacyValue ?? '—'}} {{p.legacyUnit}}</td><td>{{p.protocolValue ?? '—'}}</td><td>{{p.enabled ? '启用' : '停用'}}</td></template>
            <td v-else>{{p.hex ?? p.value ?? '—'}} {{p.unit}}</td>
            <td>{{p.source}}</td>
            <td><button :data-history="p.metric" @click="records={block:b.block,point:p}">历史</button></td>
          </tr></tbody>
        </table>
      </section>
    </template>
    <div v-else :class="current ? 'currents' : 'smokes'">
      <section v-for="d in devices" :key="d.deviceId" class="panel" :data-id="d.deviceId">
        <button class="device-heading" @click="openDevice(d.deviceId)">
          <img v-if="!current" src="../../assets/765.png" alt="">
          <strong>{{d.name}} · {{d.deviceId}}</strong><span class="spacer"></span>详情 ›
        </button>
        <template v-for="b in d.blocks" :key="b.block">
          <div class="bar block-summary">
            {{b.block}} <b :class="b.freshness">{{labels[b.freshness]}}</b>
            <span>{{b.reason}}</span><time>{{time(b.reading.receivedAt)}}</time>
          </div>
          <div v-if="!current" class="values">
            <span v-for="p in b.reading.points" :key="p.metric">{{labels[p.metric]}} <b>{{p.value ?? '—'}}</b> {{p.unit}}</span>
          </div>
          <div v-else-if="b.block==='C72'" class="loop-row">
            <button v-for="no in loops(d)" :key="no" class="loop-tile" @click="openDevice(d.deviceId,no)">
              {{no}} 路 {{leakage(d,no)?.enabled === false ? '· 停用' : ''}}
              <strong>{{leakage(d,no)?.raw ?? '—'}}</strong>
              <small>{{d.loopLocations[no] || '位置未配置'}}</small>
            </button>
          </div>
          <div v-else class="values"><span v-for="p in b.reading.points" :key="p.metric">{{labels[p.metric]}} {{p.hex ?? '—'}}</span></div>
        </template>
      </section>
    </div>
    <p v-if="!records" class="note">{{current ? '回路卡片显示总泄漏电流原始字。倍率、单位及设备状态位含义待核。' : '告警、故障和电源状态尚未采集。'}} 时效按区块独立判定。</p>
  </div>
</main>
</template>
