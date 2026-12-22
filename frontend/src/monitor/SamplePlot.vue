<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, useId, watch } from 'vue'
import { time } from './api'
import { smokeLevels } from './operations'
import type { Sample } from './trends'

const props = defineProps<{points:Sample[],unit:string,mini?:boolean,expiry?:number,levels?:number[],minutes?:number}>()
const gradient = useId()
const host = ref<HTMLElement>()
const width = ref(360)
const height = ref(170)
const left = props.mini ? 3 : 40
const right = computed(()=>props.mini?117:width.value-19)
const bottom = computed(()=>props.mini?45:height.value-25)
const top = props.mini ? 4 : 14
const hover = ref<Sample>()
let observer: ResizeObserver | undefined
onMounted(()=>{
  if (props.mini) return
  observer = new ResizeObserver(([entry])=>{
    width.value=Math.max(180,entry.contentRect.width)
    height.value=Math.max(80,entry.contentRect.height)
  })
  observer.observe(host.value!)
})
onUnmounted(()=>observer?.disconnect())
watch(()=>props.points,()=>hover.value=undefined)
const range = computed(()=>{
  const values = [...props.points.map(p=>p.v),...(props.levels??[])]
  const low = Math.min(...values), high = Math.max(...values)
  const pad = (high-low)*.16 || 1
  return {low:Math.max(0,low-pad),high:high+pad}
})
const end = computed(()=>props.points.at(-1)?.t??0)
const start = computed(()=>props.minutes?end.value-props.minutes*60000:props.points[0]?.t??0)
const ticks = computed(()=>width.value<330?3:width.value<600?4:10)
function tick(i:number) {
  const span=range.value.high-range.value.low
  return +(range.value.high-span*i/4).toFixed(span>10?0:span>1?1:2)
}
const y = (v:number)=>top+(bottom.value-top)*(range.value.high-v)/(range.value.high-range.value.low)
function x(t:number) {
  const span = end.value-start.value
  return span ? left+(right.value-left)*(t-start.value)/span : (left+right.value)/2
}
// 用采样时刻找最近点，不能把稀疏采样强行等距排列。
function inspect(e:PointerEvent) {
  if(props.mini || !props.points.length) return
  const px = e.clientX-host.value!.getBoundingClientRect().left
  const nearest = props.points.reduce((a,b)=>Math.abs(x(b.t)-px)<Math.abs(x(a.t)-px)?b:a)
  hover.value = Math.abs(x(nearest.t)-px)<24 ? nearest : undefined
}
const tipX = computed(()=>Math.max(left,Math.min(x(hover.value!.t)-75,right.value-150)))
// 超过站端有效期的间隔断开。只有一个批次时保留独立圆点。
const segments = computed(()=>{
  const lines:Sample[][] = []
  for (const p of props.points) {
    const last = lines.at(-1)
    if (!last || !props.expiry || p.t-last.at(-1)!.t>props.expiry) lines.push([p])
    else last.push(p)
  }
  return lines.map(line=>{
    const path = 'M'+line.map(p=>x(p.t)+','+y(p.v)).join(' L')
    return {path,area:path+' V'+bottom.value+' H'+x(line[0].t)+' Z',last:line.at(-1)!,single:line.length===1}
  })
})
</script>
<template>
<div ref="host" :class="mini?'spark':'plot'" @pointermove="inspect" @pointerleave="hover=undefined">
  <svg v-if="points.length" width="100%" height="100%" :viewBox="mini?'0 0 120 50':undefined"
    preserveAspectRatio="none" role="img" aria-label="实际采集点，时间为 UTC+8">
    <defs><linearGradient :id="gradient" x2="0" y2="1">
      <stop stop-color="currentColor" stop-opacity=".31"/><stop offset="1" stop-color="currentColor" stop-opacity=".01"/>
    </linearGradient></defs>
    <template v-if="!mini">
      <g v-for="i in [0,1,2,3,4]" :key="i" :transform="'translate(0,'+(top+(bottom-top)*i/4)+')'">
        <path :d="'M'+left+' 0H'+right" stroke="#27415e" stroke-dasharray="3 4"/>
        <text :x="left-9" y="4" text-anchor="end">{{tick(i)}}</text>
      </g>
      <text v-for="i in ticks+1" :key="i" :x="left+(right-left)*(i-1)/ticks" :y="height-4" text-anchor="middle">
        {{time(start+(end-start)*(i-1)/ticks).slice(11,16)}}
      </text>
      <g v-for="(v,i) in levels" :key="'level'+i" :class="'level'+i">
        <path :d="'M'+left+' '+y(v)+'H'+right" stroke="currentColor" stroke-dasharray="5 4"/>
        <title>{{smokeLevels[i]}}参考值 {{v}} {{unit}}</title>
        <text v-if="i===1" :x="left+5" :y="y(v)-5" style="fill:currentColor">预警参考 {{v}}</text>
      </g>
    </template>
    <g v-for="(s,i) in segments" :key="i" class="sample-segment">
      <template v-if="!s.single">
        <path :d="s.area" :fill="'url(#'+gradient+')'"/>
        <path :d="s.path" fill="none" stroke="currentColor" :stroke-width="mini?1.5:2" stroke-linejoin="round"/>
      </template>
      <circle v-if="!mini || s.single" :cx="x(s.last.t)" :cy="y(s.last.v)" :r="mini?1.5:3" fill="currentColor" :stroke="mini?'none':'white'"/>
    </g>
    <g v-if="hover" class="sample-tip">
      <path :d="'M'+x(hover.t)+' '+top+'V'+bottom" stroke="#91bfe5"/>
      <circle :cx="x(hover.t)" :cy="y(hover.v)" r="3" fill="currentColor" stroke="white"/>
      <rect :x="tipX" y="0" width="150" height="25" rx="4" fill="#234769"/>
      <text :x="tipX+75" y="17" text-anchor="middle" style="fill:white">{{time(hover.t).slice(11,19)}}　{{hover.v}} {{unit}}</text>
      <title>{{time(hover.t)}} · {{hover.quality}} · {{hover.id}}</title>
    </g>
  </svg>
  <small v-else>等待采集</small>
</div>
</template>
