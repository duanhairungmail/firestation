<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { labels, time, type Latest } from './api'
import type { Series, Target } from './trends'
import SamplePlot from './SamplePlot.vue'

const props = defineProps<{device:Latest,target:Target,series?:Series,levels?:number[],tone?:string,home?:boolean,offline?:boolean}>()
defineEmits<{history:[],detail:[],loop:[no:number],metric:[name:string]}>()
const block = computed(()=>props.device.blocks.find(b=>b.block===props.target.block)!)
const raw = computed(()=>props.target.block==='C72')
const minutes = defineModel<number>('minutes',{required:true})
const previous = ref(false)
watch([()=>props.device.deviceId,()=>props.offline,()=>props.target.point.scopeNo,()=>props.target.point.metric],()=>previous.value=false)
const visible = computed(()=>{
  const end = block.value.reading.receivedAt
  return end==null ? [] : props.series?.samples.filter(p=>p.t>=end-minutes.value*60000 && p.t<=end) ?? []
})
const unit = computed(()=>raw.value?'原始字':props.target.point.unit||'')
const value = computed(()=>raw.value?props.target.point.raw:props.target.point.value)
const circuit = computed(()=>props.device.loops.find(c=>c.loopNo===props.target.point.scopeNo))
</script>
<template>
<section class="box live">
  <div class="row"><h2>实时趋势</h2><span class="fill"></span><button class="link" @click="$emit('history')">查历史 <ico n="right"/></button></div>
  <div class="row charttitle"><b :title="device.name">{{device.name}}{{raw?' · '+target.point.scopeNo+' 路':''}}</b>
    <span class="fill"></span><select v-model.number="minutes" aria-label="趋势时窗"><option v-for="m in [15,30,60]" :key="m" :value="m">近 {{m}} 分钟</option></select>
  </div>
  <div v-if="raw" class="row trend-options">
    <select aria-label="趋势回路" :value="target.point.scopeNo" @change="$emit('loop',Number(($event.target as HTMLSelectElement).value))">
      <option v-for="c in device.loops" :key="c.loopNo" :value="c.loopNo">{{c.loopNo}} 路 {{c.alias||c.location}}{{c.enabled?'':'（停用）'}}</option>
    </select>
    <select v-if="!home" aria-label="趋势指标" :value="target.point.metric" @change="$emit('metric',($event.target as HTMLSelectElement).value)">
      <option v-for="p in block.reading.points.filter(p=>p.scopeNo===target.point.scopeNo)" :key="p.metric" :value="p.metric">{{labels[p.metric]||p.metric}}</option>
    </select>
    <small v-else class="install-text" :title="circuit?.location">{{circuit?.location||'未定位'}}</small>
  </div>
  <div class="muted" :title="'最近 '+visible.length+' 个实际采集批次'">{{labels[target.point.metric]}}（{{unit || '—'}}）<small v-if="raw && block.reading.receivedAt!=null" :title="time(block.reading.receivedAt)">{{time(block.reading.receivedAt).slice(11,19)}}</small></div>
  <div v-if="offline && !previous" class="plot offline-trend">
    <span>设备离线，暂无实时曲线</span>
    <button v-if="visible.length" class="link" @click="previous=true">查看上次趋势</button>
  </div>
  <SamplePlot v-else :points="visible" :minutes="minutes" :unit="unit" :expiry="device.expiryMs" :levels="raw?undefined:levels" :class="tone==='green'?'blue':tone||'blue'"/>
  <small v-if="series?.error" role="alert">历史补查失败 · {{series.error}}</small>
  <small v-if="series?.limited && visible.length===series.samples.length">仅显示最近 {{visible.length}} 批</small>
  <div class="row chartfoot">
    <span>{{value==null?'缺测':offline?'离线上次值':block.freshness==='FRESH'?'当前值':labels[block.freshness]}} <b :class="tone||'blue'">{{value??'—'}}</b> {{unit}}</span>
    <span class="fill"></span><button v-if="home" class="link" aria-label="查看所选设备详情" @click="$emit('detail')">设备详情 <ico n="right"/></button>
  </div>
</section>
</template>
