<script setup lang="ts">
import { computed, defineAsyncComponent, onUnmounted, ref, watch } from 'vue'
import { devicePath, labels, message, request, time, type Frame, type Page, type Point, type Reading } from './api'

const Trend = defineAsyncComponent(() => import('../Trend.vue'))
const props = defineProps<{device: string, target: 'frames' | {block: string, point: Point}, serverOffset: number}>()
const target = props.target === 'frames' ? null : props.target
const title = target ? labels[target.point.metric] || target.point.metric : '最近 50 批原帧'
const raw = target?.block.startsWith('C')
const from = ref('')
const to = ref('')
const frames = ref<Frame[]>([])
const page = ref<Page<Reading>>()
const cursors = ref([''])
const error = ref('')
const busy = ref(false)
let controller: AbortController | undefined
const rows = computed(() => (page.value?.items || []).map(r => {
  const p = r.points[0]
  return [time(r.receivedAt), p.raw, p.value, p.unit, p.hex, p.legacyValue, p.legacyUnit,
    p.protocolValue, r.sampleId, r.ruleVersion, r.diagnostics.map(d => d.address + '=' + d.rawUint16).join(' ')]
}))
const points = computed(() => rows.value.slice().reverse().map(row => [String(row[0]), Number(row[raw ? 1 : 2])]))
const columns = ['采集时间 (UTC+8)', '原始字', '读数', '单位', '十六进制', '旧版值', '旧版单位', '协议对照', '批次', '规则', '地址与原始字']
const visible = raw ? (target?.block === 'C72' ? [0,1,5,6,7,8,9] : [0,1,4,8,9]) : [0,1,2,3,8,9,10]

function clear() {
  controller?.abort()
  busy.value = false
  error.value = ''
  page.value = undefined
  cursors.value = ['']
}
watch([from,to], clear, {flush:'sync'})
onUnmounted(clear)

async function load(stack = ['']) {
  clear()
  controller = new AbortController()
  const signal = controller.signal
  busy.value = true
  try {
    const path = devicePath(props.device)
    if (!target) {
      frames.value = await request<Frame[]>(path + 'frames', signal)
      return
    }
    const begin = Date.parse(from.value + '+08:00')
    const end = Date.parse(to.value + '+08:00')
    if (!(begin >= 0 && end > begin)) throw new Error('请检查起止时间，结束时间须晚于开始时间')
    const {block,point} = target
    const query = new URLSearchParams({block, metric:point.metric, from:String(begin), to:String(end), limit:'20'})
    if (block === 'C72') query.set('loopNo', String(point.scopeNo))
    const cursor = stack.at(-1)
    if (cursor) query.set('cursor', cursor)
    const result = await request<Page<Reading>>(path + 'history?' + query, signal)
    // 只有同一指标、同一回路的完整样本才能画点，避免 null 被数值转换成零。
    if (result.items.some(r => r.block !== block || r.points.length !== 1 ||
        r.points[0].scopeNo !== point.scopeNo || r.points[0].metric !== point.metric ||
        (raw ? r.points[0].raw : r.points[0].value) == null)) throw new Error('历史样本与查询条件不一致')
    if (!signal.aborted) {
      page.value = result
      cursors.value = stack
    }
  } catch (e) {
    if (!signal.aborted) error.value = message(e)
  } finally {
    if (!signal.aborted) busy.value = false
  }
}
function recent(hours: number) {
  const end = Math.floor(props.serverOffset + performance.now()) + 1
  from.value = time(end - hours * 3600000).replace(' ','T')
  to.value = time(end).replace(' ','T')
  load()
}
function exportPage() {
  if (!target || !page.value) return
  const escape = (value: unknown) => {
    const text = String(value ?? '')
    const safe = typeof value === 'string' && /^[\s=+@-]/.test(text) ? "'" + text : text
    return '"' + safe.replaceAll('"','""') + '"'
  }
  const info = [props.device, target.block, target.point.scopeNo || '', title, from.value, to.value, page.value.requestTraceId]
  const csv = [['设备','区块','回路','指标','起点 UTC+8','终点不含 UTC+8','查询号',...columns],
    ...rows.value.map(row => [...info,...row])].map(row => row.map(escape).join(',')).join('\r\n')
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob(['\uFEFF',csv], {type:'text/csv;charset=utf-8'}))
  link.download = props.device + '-' + title + '-第' + cursors.value.length + '页.csv'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}
if (target) recent(24)
else load()
</script>

<template>
<section class="panel" id="records">
  <div class="bar"><h3>{{title}}</h3>
    <template v-if="target">
      {{target.block}} {{target.point.scopeNo ? target.point.scopeNo+' 路' : ''}} · {{raw ? '原始字' : target.point.unit}}
      <span class="spacer"></span>
      <button @click="recent(1)">近 1 小时</button><button @click="recent(24)">近 24 小时</button>
      <button :disabled="!rows.length" @click="exportPage">导出本页 CSV</button>
    </template>
  </div>
  <form v-if="target" class="bar" @submit.prevent="load()">
    <label>起点 <input type="datetime-local" step="0.001" v-model="from" required></label>
    <label>终点（不含） <input type="datetime-local" step="0.001" v-model="to" required></label>
    <button>查询</button>
    <template v-if="page">
      <span class="spacer"></span>
      <button type="button" :disabled="cursors.length===1" @click="load(cursors.slice(0,-1))">上一页</button>
      第 {{cursors.length}} 页
      <button type="button" :disabled="!page.nextCursor" @click="page.nextCursor && load([...cursors,page.nextCursor])">下一页</button>
    </template>
  </form>
  <p v-if="busy">正在查询…</p>
  <p v-else-if="error" role="alert">{{error}} <button @click="load()">重新查询</button></p>
  <template v-else-if="!target">
    <table v-if="frames.length"><thead><tr><th>采集时间</th><th>区块</th><th>批次</th><th>原帧 Base64</th></tr></thead>
      <tbody><tr v-for="f in frames" :key="f.sampleId"><td>{{time(f.receivedAt)}}</td><td>{{f.block}}</td><td>{{f.sampleId}}</td><td class="frame">{{f.rawFrame}}</td></tr></tbody>
    </table>
    <p v-else>暂无原帧</p>
  </template>
  <template v-else-if="rows.length">
    <Trend :labels="[title]" :rows="points" :unit="raw ? '原始字' : target.point.unit || ''" samples/>
    <table><thead><tr><th v-for="index in visible" :key="index">{{columns[index]}}</th></tr></thead>
      <tbody><tr v-for="row in rows" :key="String(row[8])"><td v-for="i in visible" :key="i">{{row[i] ?? '—'}}</td></tr></tbody>
    </table>
  </template>
  <p v-else>{{page ? '该时段无匹配样本' : '条件已修改，请重新查询'}}</p>
</section>
</template>
