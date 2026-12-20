<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { devicePath, labels, message, request, time, type Latest, type Point, type Page, type Reading } from './api'

const props = defineProps<{device:Latest,target:{block:string,point:Point}}>()
defineEmits<{history:[]}>()
const block = computed(()=>props.device.blocks.find(b=>b.block===props.target.block)!)
const raw = computed(()=>props.target.block==='C72')
const value = (point:Point)=>raw.value?point.raw:point.value
const points = ref<{t:number,v:number,id:string}[]>([])
const error = ref('')
const minutes = ref(30)
const start = computed(()=>(block.value.reading.receivedAt??0)-minutes.value*60000)
const visible = computed(()=>points.value.filter(p=>p.t>=start.value))
const unit = computed(()=>raw.value?'原始字':props.target.point.unit||'')
const key = computed(()=>JSON.stringify([props.device.deviceId,props.target.block,props.target.point.scopeNo]))
// 切换设备后只补查一次最近样本，再按批次合并轮询读数。缺测时不生成替代点。
function merge(readings:Reading[]){
  const samples = new Map(points.value.map(p=>[p.id,p]))
  for(const r of readings){
    const p=r.points.find(p=>p.metric===props.target.point.metric&&p.scopeNo===props.target.point.scopeNo)
    if(!p||r.block!==props.target.block||r.receivedAt==null||!r.sampleId)continue
    const v=value(p)
    if(v!=null)samples.set(r.sampleId,{v,t:r.receivedAt,id:r.sampleId})
  }
  points.value=[...samples.values()].sort((a,b)=>a.t-b.t).slice(-20)
}
// 首次打开时可能还未采到任何样本，首批到达后再补查历史。
const hasSample = computed(()=>block.value.reading.receivedAt!=null)
watch([key,minutes,hasSample],async (_,__,cleanup)=>{
  points.value=[]
  error.value=''
  const r=block.value.reading
  if(r.receivedAt==null)return
  merge([r])
  const abort=new AbortController()
  cleanup(()=>abort.abort())
  const {block:code,point}=props.target
  const q=new URLSearchParams({block:code,metric:point.metric,from:String(start.value),to:String(r.receivedAt+1),limit:'20'})
  if(raw.value) q.set('loopNo',String(point.scopeNo))
  try{
    const data=await request<Page<Reading>>(devicePath(props.device.deviceId)+'history?'+q,abort.signal)
    if(!abort.signal.aborted)merge(data.items)
  }catch(e){if(!abort.signal.aborted)error.value=message(e)}
},{immediate:true})
watch(()=>block.value.reading,r=>merge([r]))
const bounds=computed(()=>{
  const values=visible.value.map(p=>p.v)
  const low=Math.min(...values),high=Math.max(...values)
  const pad=(high-low)*.15||1
  return {low:Math.max(0,low-pad),high:high+pad}
})
function x(t:number){
  const first=visible.value[0].t
  const span=visible.value.at(-1)!.t-first
  return span?44+252*(t-first)/span:170
}
function y(v:number){return 10+100*(bounds.value.high-v)/(bounds.value.high-bounds.value.low)}
</script>
<template>
<section class="box live">
  <div class="row"><h2>实时趋势</h2><span class="fill"></span><button class="link" @click="$emit('history')">查历史 <ico n="right"/></button></div>
  <div class="row charttitle"><b>{{device.name}}{{raw?' · '+target.point.scopeNo+' 路':''}}</b>
    <span class="fill"></span><select v-model.number="minutes" aria-label="趋势时窗"><option v-for="m in [10,30,60]" :value="m">近 {{m}} 分钟</option></select>
  </div>
  <small>{{labels[target.point.metric]}}（{{unit}}） · 最近 {{visible.length}} 批</small>
  <div class="plot">
    <svg v-if="visible.length" width="100%" height="100%" viewBox="0 0 318 136" role="img" aria-label="实际采集点，时间为 UTC+8">
      <g v-for="i in [0,1,2,3,4]" :key="i" :transform="'translate(0,'+(10+i*25)+')'">
        <path d="M44 0H296" stroke="#344e68" stroke-dasharray="3 4"/>
        <text x="38" y="4" text-anchor="end">{{+(bounds.high-i*(bounds.high-bounds.low)/4).toFixed(3)}}</text>
      </g>
      <circle v-for="p in visible" :key="p.id" :cx="x(p.t)" :cy="y(p.v)" r="3.3" fill="#45def1">
        <title>{{time(p.t)}} · {{p.v}} {{unit}}</title>
      </circle>
      <text x="44" y="131">{{time(visible[0].t).slice(11,19)}}</text>
      <text v-if="visible.length>1" x="296" y="131" text-anchor="end">{{time(visible.at(-1)!.t).slice(11,19)}}</text>
    </svg>
    <small v-else>等待采集</small>
  </div>
  <small v-if="error" role="alert">{{error}}</small>
  <div class="row chartfoot">{{labels[block.freshness]}} <b class="blue">{{value(target.point)??'—'}}</b> {{unit}}</div>
</section>
</template>
