<script setup lang="ts">
import {useCodes} from './displayCodes'
const {deviceCode}=useCodes()
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { message, time, type Station } from './api'
import { alarmName, operation, scope, type Alarm, type AlarmDetails, type ResultPage, type Totals } from './operations'
import { downloadCsv } from './csv'

const views = {active:'活动告警',unconfirmed:'未确认',history:'全部历史',stats:'告警统计'}
export type View = keyof typeof views
const props = defineProps<{station:Station, initial:View, device:string, alarmId?:string, revision?:Alarm[], warning:string}>()
const emit = defineEmits<{close:[], changed:[], device:[alarm:Alarm]}>()
const dialog = ref<HTMLDialogElement>()
const view = ref<View>(props.initial)
const ids = computed(() => [...new Set(props.station.plans.map(p=>p.deviceId))])
const device = ref(props.device)
const loops = computed(()=>[...new Set(props.station.plans.filter(p=>!device.value || p.deviceId===device.value).flatMap(p=>p.loops))])
const loop = ref('')
const start = ref('')
const end = ref('')
const offset = ref(0)
const size = 10
const page = ref<ResultPage<Alarm>>()
const stats = ref<Totals[]>()
const detail = ref<AlarmDetails>()
const busy = ref(false)
const saving = ref(false)
const error = ref('')
const notice = ref('')
const logLabels = {OPEN:'发生',CONFIRM:'人工确认',RECOVER:'恢复'}
let controller: AbortController | undefined

function clear() {
  controller?.abort()
  busy.value = false
  error.value = notice.value = ''
  page.value = stats.value = detail.value = undefined
  offset.value = 0
}
watch(device,()=>loop.value='',{flush:'sync'})
watch([device,loop,start,end],clear,{flush:'sync'})
onUnmounted(clear)
onMounted(()=>{
  dialog.value?.showModal()
  load(0,props.alarmId)
})

// 按首次发生时间查询。采用站端时区，空边界表示不限制。
function filters() {
  const query = new URLSearchParams()
  if (device.value) query.set('deviceId',device.value)
  if (loop.value) query.set('loopNo',loop.value)
  const from = start.value ? Date.parse(start.value+'+08:00') : 0
  const to = end.value ? Date.parse(end.value+'+08:00') : Infinity
  if (!(from>=0 && to>from)) throw new Error('请检查时间范围，结束时间须晚于开始时间')
  if (start.value) query.set('from',String(from))
  if (end.value) query.set('to',String(to))
  return query
}
async function load(position=0, id='', background=false) {
  controller?.abort()
  controller = new AbortController()
  const {signal} = controller
  busy.value = true
  error.value = ''
  if (!background) {
    notice.value = ''
    page.value = stats.value = detail.value = undefined
  }
  try {
    const query = filters()
    offset.value = position
    if (id) detail.value = await operation<AlarmDetails>('alarms/'+id,signal)
    else if (view.value==='stats') stats.value = await operation<Totals[]>('alarms/stats?'+query,signal)
    else {
      query.set('limit',String(size))
      query.set('offset',String(position))
      page.value = await operation<ResultPage<Alarm>>('alarms/'+view.value+'?'+query,signal)
    }
  } catch (e) {
    if (!signal.aborted) error.value = message(e)
  } finally {
    if (!signal.aborted) busy.value = false
  }
}
watch(()=>props.revision,()=>{
  if (!busy.value && !saving.value && !error.value && !document.hidden && (detail.value || page.value || stats.value))
    load(offset.value,detail.value?.alarm.alarmId,true)
})
async function confirmAlarm(a:Alarm) {
  if (saving.value || a.confirmedAt!=null) return
  controller?.abort()
  saving.value = true
  try {
    const updated = await operation<Alarm>('alarms/'+a.alarmId+'/confirm',undefined,{})
    if (!detail.value) return
    detail.value.alarm = updated
    notice.value = '已记录人工确认，设备状态由后续采样判定。'
    emit('changed')
    await load(offset.value,a.alarmId,true)
  } catch (e) {
    error.value = message(e)
  } finally {
    saving.value = busy.value = false
  }
}
function exportRows() {
  const rows = stats.value ? [
    ['设备','累计事件','活动','已恢复','未确认'],
    ...stats.value.map(s=>[deviceCode(s.deviceId),s.total,s.active,s.total-s.active,s.unconfirmed])
  ] : [
    ['事件编号','设备','范围','位置','类型','首次发生','末次异常','次数','确认时间','确认人','恢复时间','规则版本','告警文案','规则声音','规则编号','模板编号'],
    ...(page.value?.items??[]).map(a=>[a.alarmId,deviceCode(a.deviceId),scope(a),a.location,alarmName(a),time(a.firstAt),
      time(a.lastAt),a.occurrences,time(a.confirmedAt),a.confirmedBy,time(a.recoveredAt),a.ruleVersion,a.content??'',a.sound===false?'关闭':'允许',a.ruleId??'',a.templateId??''])
  ]
  downloadCsv(views[view.value]+'-UTC+8-第'+(offset.value/size+1)+'页.csv',rows)
}
const item = computed(()=>detail.value?.alarm)
</script>
<template>
<dialog ref="dialog" class="ops-dialog" aria-label="告警中心" @cancel="saving && $event.preventDefault()" @close="emit('close')">
  <div class="bar ops-heading">
    <h2>告警中心</h2><small>{{station.name}} · 模拟站 · UTC+8</small><span class="spacer"></span>
    <button autofocus :disabled="saving" @click="dialog?.close()">关闭</button>
  </div>
  <div class="ops-body">
    <p v-if="warning" class="warning">{{warning}}</p>
    <p v-if="error" role="alert">{{error}}　已有数据请重新核对 <button class="link" @click="load(offset,item?.alarmId,true)">重新查询</button></p>
    <template v-if="item">
      <div class="bar">
        <button :disabled="saving" @click="load(offset)">返回列表</button>
        <h3>{{deviceCode(item.deviceId)}} · {{scope(item)}} · {{alarmName(item)}}</h3>
        <strong :class="item.recoveredAt?'FRESH':'hot'">{{item.recoveredAt?'已恢复':'活动中'}}</strong>
        <span class="spacer"></span><button :disabled="saving || !ids.includes(item.deviceId)" @click="emit('device',item)">{{ids.includes(item.deviceId)?'查看设备':'设备已停用'}}</button>
      </div>
      <p>首次发生 {{time(item.firstAt)}}　末次异常 {{time(item.lastAt)}}　共 {{item.occurrences}} 次</p>
      <p>位置 {{item.location || '—'}}　规则 {{item.ruleVersion}}　原始类型 {{item.type}}</p>
      <p v-if="item.content" class="alarm-text">{{item.content}}</p>
      <p v-if="item.ruleId">规则声音 {{item.sound?'允许':'关闭'}}　<span v-if="item.type.startsWith('SMOKE_LEVEL_')">提示门槛 ≥ {{item.threshold}} 级　</span>规则编号 {{item.ruleId}}</p>
      <div class="bar review" v-if="!item.confirmedAt">
        <span>未确认 · 只确认此事件，不发设备指令。</span><span class="spacer"></span>
        <button class="active" :disabled="saving" @click="confirmAlarm(item)">{{saving?'提交中…':'确认此告警'}}</button>
      </div>
      <p v-else class="FRESH">已确认 · {{item.confirmedBy}}　{{time(item.confirmedAt)}}</p>
      <p v-if="notice" role="status">{{notice}}</p>
      <h3>事件时间线</h3>
      <div v-for="change in detail?.changes" :key="change.kind" class="change">
        <b>{{logLabels[change.kind]}}</b>　{{time(change.at)}}　{{change.actor}}
        <small>请求 / 批次　{{change.requestId}}</small>
        <code v-if="change.evidence">{{change.evidence}}</code>
      </div>
      <small>事件编号　{{item.alarmId}}　末次批次　{{item.lastBatch}}</small>
      <code>末次异常帧　{{item.lastFrame}}</code>
    </template>
    <template v-else>
      <div class="bar">
        <button v-for="(label,key) in views" :key="key" :data-view="key" :class="{active:view===key}" @click="view=key;load()">{{label}}</button>
        <span class="spacer"></span><button :disabled="!!error || !(stats?.length || page?.items.length)" @click="exportRows">导出本页 CSV</button>
      </div>
      <form class="bar" @submit.prevent="load()">
        <select aria-label="告警设备" v-model="device"><option value="">全站设备</option><option v-for="id in ids" :key="id" :value="id">{{deviceCode(id)}}</option></select>
        <select aria-label="告警回路" v-model="loop" :disabled="!loops.length"><option value="">全部范围</option>
          <option v-for="n in loops" :key="n" :value="String(n)">{{n}} 路</option></select>
        <label>首次发生 <input aria-label="告警起点" type="datetime-local" step="1" v-model="start"></label>
        <label>至 <input aria-label="告警终点" type="datetime-local" step="1" v-model="end"></label>
        <button class="active">查询</button>
        <button type="button" @click="device=loop=start=end='';load()">重置</button>
      </form>
      <small>含起点，不含终点。未确认包含已恢复事件。{{view==='stats'?'只列有记录的设备。':''}}</small>
      <div class="ops-table" v-if="stats || page">
        <table v-if="stats"><thead><tr><th>设备</th><th>累计事件</th><th>活动</th><th>已恢复</th><th>未确认</th></tr></thead>
          <tbody><tr v-for="s in stats" :key="s.deviceId" :data-stat="s.deviceId">
            <td>{{deviceCode(s.deviceId)}}</td><td>{{s.total}}</td><td>{{s.active}}</td><td>{{s.total-s.active}}</td><td>{{s.unconfirmed}}</td>
          </tr></tbody>
        </table>
        <table v-if="page"><thead><tr><th>首次发生</th><th>设备 / 范围</th><th>位置</th><th>类型</th><th>次数</th><th>状态</th><th>确认人</th><th>操作</th></tr></thead>
          <tbody><tr v-for="a in page.items" :key="a.alarmId" :data-alarm="a.type">
            <td>{{time(a.firstAt).slice(0,19)}}</td><td>{{deviceCode(a.deviceId)}} · {{scope(a)}}</td><td>{{a.location || '—'}}</td>
            <td>{{alarmName(a)}}<small class="alarm-text" v-if="a.content">{{a.content}}</small></td><td>{{a.occurrences}}</td><td><b :class="a.recoveredAt?'FRESH':'hot'">{{a.recoveredAt?'已恢复':'活动中'}}</b> · {{a.confirmedAt?'已确认':'未确认'}}</td>
            <td>{{a.confirmedBy || '—'}}</td><td><button @click="load(offset,a.alarmId)">{{a.confirmedAt?'详情':'详情与确认'}}</button></td>
          </tr></tbody>
        </table>
        <p v-if="!error && !(stats?.length || page?.items.length)" class="empty">无匹配记录</p>
      </div>
      <p v-else-if="!error">{{busy?'正在查询…':'筛选条件已修改，请点击查询'}}</p>
      <div class="bar" v-if="page"><span class="spacer"></span>
        <button :disabled="!offset" @click="load(offset-size)">上一页</button>第 {{offset/size+1}} 页
        <button :disabled="!page.hasMore" @click="load(offset+size)">下一页</button>
      </div>
    </template>
  </div>
</dialog>
</template>
