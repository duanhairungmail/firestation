<script setup lang="ts">
import {computed, onUnmounted, ref, watch} from 'vue'
import {message, request, time, type Module} from './api'
import {csvRows,downloadParts} from './csv'
import PeripheralRef from './PeripheralRef.vue'
import {names,status,type Peripheral,type Meter,type Batch,type PowerAlarm} from './peripherals'

const props=defineProps<{operator?:boolean,items:Peripheral[],module:Module,initial:Meter,serverOffset:number}>()
const emit=defineEmits<{back:[],refresh:[]}>()
const type=ref(props.initial)
const meter=computed(()=>props.items.find(p=>p.type===type.value))
const latest=computed(()=>meter.value?.batch)
const alarms=ref(false)
const today=()=>time(props.serverOffset+performance.now()).slice(0,10)
const from=ref(today())
const to=ref(from.value)
const order=ref('desc')
const page=ref(1)
const size=20
type Report={ceiling:number,total:number,items:(Batch|PowerAlarm)[]}
const report=ref<Report>()
const rows=computed(()=>report.value?.items.map(r=>'trigger' in r?{batch:r.trigger,event:r}:{batch:r,event:null})||[])
const focus=ref<Batch>()
const event=ref<PowerAlarm>()
const busy=ref(false), exporting=ref(false)
const error=ref('')
const metrics:Record<string,[string,string]>={
  voltage:['电压','V'],current:['电流','A'],power:['有功功率','kW'],energy:['总电能','kWh'],
  forward:['正向','kWh'],reverse:['反向','kWh'],factor:['功率因数',''],frequency:['频率','Hz'],
  sharp:['尖','kWh'],peak:['峰','kWh'],flat:['平','kWh'],valley:['谷','kWh']
}
const keys=computed(()=>['voltage','current','power','energy',...(type.value==='ac'?['forward','reverse','factor','frequency']:['sharp','peak','flat','valley'])])
const heading=(key:string)=>metrics[key][0]+(metrics[key][1]?' / '+metrics[key][1]:'')
let controller:AbortController|undefined
let base=''
onUnmounted(()=>controller?.abort())
function inspect(batch:Batch,alarm:PowerAlarm|null=null) {
  focus.value=batch
  event.value=alarm??undefined
}
function reset() {
  to.value=from.value=today()
  order.value='desc'
  query()
}
function query() {
  if(exporting.value) return
  const start=Date.parse(from.value+'T00:00:00+08:00')
  const end=Date.parse(to.value+'T00:00:00+08:00')+86400000
  if(!Number.isFinite(start) || !Number.isFinite(end) || start<0 || start>=end) {
    report.value=undefined
    focus.value=undefined
    error.value='请核对起止日期及先后顺序'
    return
  }
  base=(alarms.value?'meters/alarms/history':'reports/meters')+'?'+new URLSearchParams({
    type:type.value,from:String(start),to:String(end),order:order.value
  })
  load(1,true)
}
async function load(n:number,restart=false) {
  controller?.abort()
  const signal=(controller=new AbortController()).signal
  error.value=''
  focus.value=undefined
  event.value=undefined
  busy.value=true
  const ceiling=restart?'':'&ceiling='+report.value?.ceiling
  report.value=undefined
  try {
    const result=await request<Report>(base+'&limit='+size+'&page='+n+ceiling,signal)
    if(signal.aborted) return
    page.value=n
    report.value=result
  } catch(e) {if(!signal.aborted) error.value=message(e)}
  finally {if(!signal.aborted) busy.value=false}
}
// 固定原查询上界，新增批次不挤动后续分页和导出。
async function exportAll() {
  const snapshot=report.value
  if(!snapshot) return
  const signal=(controller=new AbortController()).signal
  exporting.value=true
  error.value=''
  try {
    const parts:BlobPart[]=[csvRows([['模拟表','采集时间 UTC+8','批次','换算版本',...keys.value.map(heading),'原始字','原帧']])]
    let seen=0
    for(let n=1;seen<snapshot.total;n++) {
      const result=await request<Report>(base+'&ceiling='+snapshot.ceiling+'&limit=100&page='+n,signal)
      if(!result.items.length||result.total!==snapshot.total||result.ceiling!==snapshot.ceiling)
        throw new Error('数据范围已变化，请重新查询')
      parts.push('\r\n'+csvRows((result.items as Batch[]).map(b=>[b.model,time(b.receivedAt),b.sampleId,b.version,
        ...keys.value.map(k=>b.values[k]??'缺测'),b.words.join(' '),b.frame])))
      seen+=result.items.length
    }
    if(!signal.aborted) downloadParts(names[type.value]+'电表模拟报表.csv',parts)
  } catch(e) {if(!signal.aborted) error.value=message(e)}
  finally {exporting.value=false}
}
const confirming=ref(false)
async function confirmAlarm(a:PowerAlarm) {
  confirming.value=true
  busy.value=true
  error.value=''
  try {
    const result=await request<PowerAlarm>('meters/'+type.value+'/alarms/confirm',undefined,'POST',{alarmId:a.alarmId})
    if(event.value?.alarmId===result.alarmId) event.value=result
    const record=report.value?.items.find(r=>'alarmId' in r&&r.alarmId===a.alarmId)
    if(record) Object.assign(record,result)
    emit('refresh')
  } catch(e) {error.value=message(e)}
  finally {busy.value=confirming.value=false}
}
watch([from,to],()=>{
  controller?.abort()
  busy.value=false
  report.value=undefined
  focus.value=undefined
  event.value=undefined
  page.value=1
  base=error.value=''
},{flush:'sync'})
watch([type,alarms],()=>{report.value=undefined;focus.value=undefined;query()},{immediate:true})
</script>

<template>
<div class="power-panel">
  <div class="bar">
    <button v-for="k in (['ac','dc'] as const)" :key="k" :disabled="busy||exporting" :class="{active:type===k}" @click="type=k">{{names[k]}}电表</button>
    <b>{{meter?.model}} · {{meter?.deviceId}}</b><span class="spacer"></span>
    <PeripheralRef v-if="meter&&!operator" :item="meter" :module="module" @refresh="emit('refresh')"/>
    <button @click="emit('back')">返回</button>
  </div>
  <section v-if="meter?.view==='bound'" class="panel latest">
    <div class="bar">
      <span :class="meter.quality==='FRESH'?'green':'warning'">{{status(meter)}}</span>
      <span>{{meter.quality==='FRESH'?'采集':'上次有效'}} {{time(latest?.receivedAt??null)}}</span>
      <span v-if="latest">低压计数 {{latest.lowCount}} / {{latest.threshold}} · 低于 {{latest.limitV}} V</span>
      <button v-if="meter.alarm" class="hot" @click="inspect(meter.alarm.trigger,meter.alarm)">低压活动 · {{meter.alarm.confirmedAt?'已确认':'未确认'}}</button>
      <button v-if="latest" @click="inspect(latest)">核对批次</button>
    </div>
    <div class="readings">
      <div v-for="key in keys" :key="key"><small>{{metrics[key][0]}}</small>
        <b :class="key==='voltage'&&meter.alarm?'hot':'blue'">{{latest?.values[key]??'--'}}</b> {{metrics[key][1]}}
      </div>
    </div>
  </section>
  <p v-else class="warning">{{meter?(operator?'本模块未引用该表，历史仍可查询。':'本模块未引用该表，可在右上方选择共享表。历史仍可查询。'):'正在读取共享档案…'}}</p>
  <small>模拟规则 SIM-U32-1 · 双字按高字在前换算，现场编码待核。{{type==='ac'?'交流表不支持尖峰平谷。':'直流表不支持正反向电能、功率因数和频率。'}}</small>
  <div class="bar">
    <button :class="{active:!alarms}" :disabled="busy||exporting" @click="alarms=false">数据报表</button>
    <button :class="{active:alarms}" :disabled="busy||exporting" @click="alarms=true">低压告警</button>
    <span class="spacer"></span>
    <button v-if="!alarms&&!exporting" :disabled="!report?.total||busy" @click="exportAll">导出区间 CSV</button>
    <button v-if="exporting" @click="controller?.abort()">取消导出</button>
  </div>
  <form class="bar" @submit.prevent="query">
    <label>从 <input type="date" v-model="from" :disabled="exporting||confirming" required></label><label>至 <input type="date" v-model="to" :disabled="exporting||confirming" required></label>
    <select aria-label="时间排序" v-model="order" :disabled="busy||exporting" @change="query">
      <option value="desc">时间倒序</option><option value="asc">时间正序</option>
    </select>
    <button class="active" :disabled="busy||exporting">查询</button>
    <button type="button" :disabled="busy||exporting" @click="reset">重置</button>
    <small>含结束日 · UTC+8</small>
  </form>
  <p v-if="error" role="alert">{{error}}</p>
  <section v-if="focus" class="panel evidence">
    <div class="bar"><strong>{{event?'低压事件':'采集批次'}}</strong>{{time(focus.receivedAt)}}
      <span class="spacer"></span><button @click="focus=undefined">收起</button>
    </div>
    <p>{{focus.sampleId}} · {{focus.model}} · {{focus.version}}</p>
    <p>模拟限值 {{focus.limitV}} V · 电压 {{focus.values.voltage}} V · 计数 {{focus.beforeCount}} → {{focus.lowCount}} · 门槛 {{focus.threshold}} 次 · 中断 {{focus.interruption||'无'}}</p>
    <div v-if="event" class="bar">
      {{event.recoveredAt?'恢复于 '+time(event.recoveredAt):'活动中'}}
      <span v-if="event.confirmedAt">{{event.confirmedBy}} 已确认 · {{time(event.confirmedAt)}}</span>
      <button v-else class="active" :disabled="busy" @click="confirmAlarm(event)">站内人工确认</button>
      <small>确认保留活动状态，电压恢复后自动结束。</small>
    </div>
    <p>原始字　{{focus.words.join(' · ')}}</p><p>原帧　{{focus.frame}}</p>
    <details><summary>双字换算对照 · 表显及旧接口样本待补</summary>
      <table><thead><tr><th>项目</th><th>起始地址</th><th>旧算法</th><th>高字在前</th><th>倍率</th></tr></thead>
        <tbody><tr v-for="(pair,key) in focus.comparisons" :key="key"><td>{{metrics[key][0]}}</td><td>{{pair.address}}</td>
          <td>{{pair.legacy}}</td><td>{{pair.unsigned}}</td><td>÷ {{10**pair.decimals}}</td></tr></tbody>
      </table>
    </details>
  </section>
  <div class="scroll">
    <table><thead><tr><th>{{alarms?'触发时间':'采集时间'}}</th>
      <template v-if="alarms"><th>电压 / V</th><th>限值 / V</th><th>计数</th><th>恢复时间</th><th>确认状态</th></template>
      <template v-else><th v-for="k in keys" :key="k">{{heading(k)}}</th></template>
    </tr></thead><tbody>
      <tr v-for="r in rows" :key="r.batch.sampleId">
        <td><button :title="r.batch.sampleId" @click="inspect(r.batch,r.event)">{{time(r.batch.receivedAt)}}</button></td>
        <template v-if="r.event"><td class="hot">{{r.batch.values.voltage}}</td><td>{{r.batch.limitV}}</td><td>{{r.batch.lowCount}}</td>
          <td>{{r.event.recoveredAt?time(r.event.recoveredAt):'活动中'}}</td>
          <td><button @click="inspect(r.batch,r.event)">{{r.event.confirmedAt?'已确认':'待确认'}} · 详情</button></td></template>
        <template v-else><td v-for="k in keys" :key="k">{{r.batch.values[k]??'缺测'}}</td></template>
      </tr>
      <tr v-if="!rows.length"><td colspan="9">{{busy?'查询中…':error?'查询未完成':report?'区间内无记录':'请点击查询'}}</td></tr>
    </tbody></table>
  </div>
  <div class="bar" v-if="report">
    <small>共 {{report.total}} 条 · 点击时间查看详情</small><span class="spacer"></span>
    <button :disabled="busy||exporting||page===1" @click="load(page-1)">上一页</button>
    {{page}} / {{Math.max(1,Math.ceil(report.total/size))}}
    <button :disabled="busy||exporting||page*size>=report.total" @click="load(page+1)">下一页</button>
  </div>
</div>
</template>
<style scoped>
.power-panel .bar{padding:6px 0}
.latest{background:linear-gradient(110deg,#15375a,#10233b);margin:8px 0}
.readings{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:9px;padding:6px 0}
.readings div{background:#081c32a6;border-radius:6px;padding:7px 12px;font-size:.9em}
.readings b{font-size:1.35em}
.readings small{display:block}
.scroll{overflow:auto;max-height:38vh}
.scroll th{position:sticky;top:0;background:#172f4b;z-index:1}
.scroll td,.scroll th{white-space:nowrap;font-size:.92em}
.power-panel input{background:#0a1c30;border:1px solid #325273;border-radius:6px;padding:5px;width:auto}
.evidence{border-color:#3980b3;margin-top:8px}
summary{cursor:pointer;color:#88d5ff}
@media(max-width:700px){.readings{grid-template-columns:repeat(2,1fr)}}
</style>
