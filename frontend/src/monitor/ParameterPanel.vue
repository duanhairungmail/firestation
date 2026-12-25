<script setup lang="ts">
import {useCodes} from './displayCodes'
const {deviceCode,lineCode}=useCodes()
import {computed,onUnmounted,ref,watch} from 'vue'
import {devicePath,message,RequestError,time,type Module,type Station} from './api'
import {operation,parameters,settingResults,states,type Receipt} from './operations'

interface Field {
  address:number
  name:string
  min:number
  max:number
  scale:number
  offset:number
  unit:string
  choices:string[]
}
interface Snapshot {
  deviceId:string
  group:string
  revision:number
  readAt:number
  writeFunction:number
  fields:Field[]
  words:number[]
}
const props=defineProps<{station:Station,module:Module,initial?:string,loop:number,state:(id:string)=>string}>()
const groups=parameters[props.module]
const devices=computed(()=>[...new Map(props.station.plans.filter(p=>p.module===props.module).map(p=>[p.deviceId,p])).values()])
const id=ref(props.initial||devices.value[0]?.deviceId||'')
const device=computed(()=>devices.value.find(d=>d.deviceId===id.value))
const group=ref(Object.keys(groups)[0])
const data=ref<Snapshot>()
const draft=ref<string[]>([])
const busy=ref('')
const error=ref('')
const review=ref(false)
const receipt=ref<Receipt>()
const requestId=ref('')
const invalidated=ref(false)
const controller=new AbortController()
onUnmounted(()=>controller.abort())
const state=computed(()=>props.state(id.value))
const valid=computed(()=>state.value==='VALID' && !!device.value)
const single=computed(()=>[5,6].includes(data.value?.writeFunction??0))
const current=props.module==='current'
const loopGroup=computed(()=>['I0','IR','OPEN'].includes(group.value))
const ordered=computed(()=>{
  const fields=data.value?.fields??[]
  // 仅重排显示索引。发送时保持设备寄存器顺序，避免把第六路阈值当成第三路延时。
  const half=fields.length/2
  const paired=loopGroup.value || ['UNDER','OVER'].includes(group.value)
  return fields.map((_,n)=>paired?Math.floor(n/2)+(n%2)*half:n)
})
function value(f:Field,raw:number) {return String((raw-f.offset)/f.scale)}
function label(f:Field,word:number) {return f.choices[word-f.min]??value(f,word)}
function encode(f:Field,text:string) {
  if (!/^-?\d{1,5}(\.\d)?$/.test(text)) return NaN
  const word=Number(text)*f.scale+f.offset
  return Number.isInteger(word) && word>=f.min && word<=f.max ? word : NaN
}
const changes=computed(()=>ordered.value.filter(i=>encode(data.value!.fields[i],draft.value[i])!==data.value!.words[i]))
const problem=computed(()=>{
  const d=data.value
  if (!d) return ''
  if (invalidated.value) return '参数已失效，请重新读取'
  if (single.value && changes.value.length>1) return '本组每次只能写一项，请保留一项修改'
  for (const i of changes.value) {
    const f=d.fields[i]
    if (!Number.isFinite(encode(f,draft.value[i]))) return f.name+' 超出范围或精度不符'
  }
  if (group.value==='CLOCK') {
    const [,year,month,day]=draft.value.map(Number)
    if (new Date(Date.UTC(2000+year,month-1,day)).getUTCMonth()!==month-1) return '请输入有效的日期'
  }
  return ''
})
const canWrite=computed(()=>!!data.value?.writeFunction && valid.value && !busy.value && !problem.value && changes.value.length>0)

function canLeave() {
  if (busy.value==='设置') return false
  return !changes.value.length || window.confirm('放弃尚未提交的参数修改？')
}
defineExpose({canLeave})
function clear() {
  data.value=receipt.value=undefined
  draft.value=[]
  review.value=invalidated.value=false
  requestId.value=error.value=''
}
function choose(next:string,which:'device'|'group') {
  if (next===(which==='device'?id.value:group.value)) return
  if (busy.value || !canLeave()) return
  clear()
  if (which==='device') id.value=next
  else group.value=next
}
function selectDevice(event:Event) {
  const input=event.target as HTMLSelectElement
  choose(input.value,'device')
  input.value=id.value
}
watch([valid,()=>props.station.networkRevision],()=>{
  if (data.value && (!valid.value || data.value.revision!==props.station.networkRevision)) {
    invalidated.value=true
    review.value=false
  }
})
function restore() {
  const d=data.value!
  draft.value=d.fields.map((f,i)=>value(f,d.words[i]))
  review.value=false
}
function accept(d:Snapshot) {
  if (d.deviceId!==id.value || d.group!==group.value || d.revision!==props.station.networkRevision ||
      !d.fields.length || d.words.length!==d.fields.length || !d.words.every(v=>Number.isInteger(v)&&v>=0&&v<=65535))
    throw new Error('设备、版本或参数回读不匹配')
  data.value=d
  invalidated.value=!valid.value
  restore()
}
async function read() {
  if (!valid.value || busy.value || !canLeave()) return
  clear()
  busy.value='读取'
  try {
    accept(await operation<Snapshot>(devicePath(id.value)+'reads',controller.signal,
      {group:group.value,revision:props.station.networkRevision}))
  } catch(e) {error.value=message(e)}
  finally {busy.value=''}
}
function checkReceipt(r:Receipt) {
  if (r.requestId!==requestId.value || r.deviceId!==id.value || r.action!=='SET_'+group.value)
    throw new Error('设置回执与原请求不匹配')
  receipt.value=r
}
async function write() {
  if (!canWrite.value || !review.value) return
  const d=data.value!
  const values=draft.value.slice()
  review.value=false
  error.value=''
  receipt.value=undefined
  busy.value='设置'
  // 每次人工确认只下发一次。请求中断后仅允许用原号查询，重新设置前必须再读设备。
  invalidated.value=true
  try {
    requestId.value=crypto.randomUUID()
    const result=await operation<{receipt:Receipt,readback:Snapshot|null}>(devicePath(id.value)+'settings',controller.signal,
      {requestId:requestId.value,group:d.group,revision:d.revision,expected:d.words,values})
    if (result.receipt.outcome==='VERIFIED' && (!result.readback ||
        d.fields.some((f,i)=>encode(f,values[i])!==result.readback!.words[i])))
      throw new Error('回读数据与提交值不符')
    checkReceipt(result.receipt)
    if (result.readback) accept(result.readback)
    if (result.receipt.outcome!=='VERIFIED') invalidated.value=true
  } catch(e) {
    receipt.value=undefined
    if (e instanceof RequestError && [400,404,409].includes(e.status)) {
      requestId.value=''
      error.value=message(e)
    } else {
      error.value=message(e)+'。请核对原请求和设备读数，系统不会重发。'
    }
  } finally {busy.value=''}
}
async function query() {
  busy.value='查询'
  error.value=''
  try {checkReceipt(await operation<Receipt>('controls/'+requestId.value,controller.signal))}
  catch(e) {error.value='未查到可靠回执，请从设备控制流水核对。'+message(e)}
  finally {busy.value=''}
}
</script>

<template>
<div class="parameters">
  <div class="bar">
    <select :value="id" aria-label="参数设备" :disabled="!!busy" @change="selectDevice">
      <option v-for="d in devices" :key="d.deviceId" :value="d.deviceId">{{deviceCode(d.deviceId)}} · {{lineCode(d.busId)}} / 从站 {{d.slave}}</option>
    </select>
    <b :class="valid?'FRESH':'warning'">{{device?states[state]||state:'暂无可用设备'}}</b>
    <span class="spacer"></span>
    <button :disabled="!valid || !!busy" class="active" @click="read">读取参数</button>
  </div>
  <div class="bar groups">
    <button v-for="(name,key) in groups" :key="key" :disabled="!!busy" :aria-pressed="group===key"
      :class="{active:group===key}" @click="choose(key,'group')">{{name}}</button>
  </div>
  <p class="note" v-if="current">电压、温湿度沿用旧页换算，仅供模拟核对。电流和延时使用原字，现场量程、单位及校时格式待确认。</p>
  <p class="note" v-else-if="group==='CLOCK'">模拟时钟为静态寄存器快照，年份为 2000 至 2099。设置不会修改计算机时间。</p>
  <p class="note" v-else-if="group==='COMM'">通信信息只读。波特率编码 0、7、8、9、10 分别对应 115200、9600、14400、19200、38400。</p>
  <p class="note" v-else>V1.5 模拟设备 · 参数独立于本机趋势参考线，模拟告警由设备面板单独触发。</p>
  <div v-if="busy" role="status">正在{{busy}}，请稍候…</div>
  <p v-if="error" role="alert">{{error}}</p>
  <div v-if="requestId" class="result">
    <div class="bar">
      <b v-if="receipt" :class="receipt.outcome==='VERIFIED'?'FRESH':'warning'" :data-setting="receipt.outcome">
        {{settingResults[receipt.outcome]||receipt.outcome}}
      </b>
      <small>请求号 {{requestId}}</small><span class="spacer"></span>
      <button :disabled="!!busy" @click="query">查询原请求</button>
    </div>
  </div>
  <template v-if="data">
    <div class="bar">
      <h3>{{groups[group]}}</h3><small>设备读数 · {{time(data.readAt)}} UTC+8</small>
      <span class="spacer"></span>
      <span v-if="!data.writeFunction">只读</span>
      <template v-else-if="!review">
        <small>{{single?'单项写入':'整组写入'}} · 已改 {{changes.length}} 项</small>
        <button :disabled="!!busy || !changes.length" @click="restore">撤销修改</button>
        <button class="active" :disabled="!canWrite" @click="review=true">设置参数</button>
      </template>
    </div>
    <p v-if="problem && !busy && !error" role="alert">{{problem}}</p>
    <div v-if="review" class="review">
      <div class="bar"><strong>核对 {{deviceCode(id)}} · {{lineCode(device?.busId??'')}} / 从站 {{device?.slave}} · {{groups[group]}}</strong>
        <span class="spacer"></span><button @click="review=false">取消</button>
        <button class="active" :disabled="!canWrite" @click="write">确认写入</button>
      </div>
      <div v-for="i in changes" :key="i">{{data.fields[i].name}}　{{label(data.fields[i],data.words[i])}} → {{label(data.fields[i],encode(data.fields[i],draft[i]))}}　{{data.fields[i].unit}}</div>
    </div>
    <div class="fields" :class="{loops:loopGroup}">
      <label v-for="i in ordered" :key="i" :class="{changed:changes.includes(i),focused:loopGroup && i%6+1===loop && id===initial}">
        <span>{{data.fields[i].name}} <small>#{{data.fields[i].address}}</small></span>
        <small>原字 {{data.words[i]}}</small>
        <select v-if="data.fields[i].choices.length" v-model="draft[i]" :aria-label="data.fields[i].name"
          :disabled="!!busy||review||invalidated">
          <option v-for="(name,j) in data.fields[i].choices" :key="j" :value="String(data.fields[i].min+j)">{{name}}</option>
        </select>
        <input v-else v-model="draft[i]" :aria-label="data.fields[i].name" inputmode="decimal"
          :disabled="!!busy||review||invalidated||!data.writeFunction||data.fields[i].min===data.fields[i].max" maxlength="8">
        <small v-if="data.writeFunction && !data.fields[i].choices.length">{{value(data.fields[i],data.fields[i].min)}}～{{value(data.fields[i],data.fields[i].max)}} {{data.fields[i].unit}}</small>
      </label>
    </div>
  </template>
  <div v-else-if="!busy && !error" class="empty">
    <h3>{{groups[group]}}</h3>
    <p>{{valid?'点击「读取参数」获取所选设备的当前值。':'请等待设备恢复有效通信后再读取。'}}</p>
  </div>
</div>
</template>

<style scoped>
.parameters .bar{padding:7px 0}
.groups{border-bottom:1px solid var(--line)}
.parameters small,.note{color:#a3bed9;font-size:.88em;overflow-wrap:anywhere}
.note{margin:8px 0}
.fields{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px;margin-bottom:14px}
.fields label{display:grid;align-items:center;grid-template-columns:1fr auto;gap:4px 10px;background:#0b1c31;padding:8px 12px;border:1px solid #234565;border-radius:6px}
.fields input,.fields select{width:100%;min-width:0;height:32px;border:1px solid #38638d;border-radius:5px;background:#102b48;padding:4px 9px;color:white}
.fields select{grid-column:span 2}
.fields label.focused{border-color:#3290db}
.fields label.changed{border-color:#e5b360;background:#302b24}
.fields :disabled{opacity:.75}
.result,.review{padding:4px 12px;background:#102f4d;border-radius:6px;overflow-wrap:anywhere}
.review{padding-bottom:10px;margin-bottom:10px;border:1px solid #d6aa57}
@media(max-height:800px) and (min-width:971px){
  .fields{gap:5px}
  .fields label{padding:4px 10px;gap:2px 8px}
  .fields.loops label{grid-template-columns:auto 1fr auto;grid-template-rows:auto auto}
  .fields.loops input{grid-column:2;grid-row:1/3}
  .fields.loops label>span{grid-row:1/3}
  .fields.loops label>small{grid-column:3;text-align:right}
  .fields.loops span small{display:block}
  .fields input,.fields select{height:28px}
  .parameters .bar{padding:5px 0}
}
@media(max-width:760px){.fields{grid-template-columns:1fr}.parameters .empty{padding:2em 0}}
</style>
