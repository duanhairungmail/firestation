<script setup lang="ts">
import {computed} from 'vue'
import {labels,time,type Latest} from './api'
import {states} from './operations'
import type {SmokeStatus} from './smoke'
import type {Series} from './trends'
import SamplePlot from './SamplePlot.vue'

const props = defineProps<{
  device:Latest, info:SmokeStatus, series?:Series, selected:boolean, state?:string, summary:string
}>()
defineEmits<{select:[],detail:[],alarms:[]}>()
const environment = computed(()=>['temperature','humidity','voltage'].map((metric,i)=>{
  const p = props.info.environment?.reading.points.find(p=>p.metric===metric)
  return {name:labels[metric],icon:['temp','water','bolt'][i],value:p?.value,unit:p?.unit}
}))
const stamp = (t?:number|null)=>t==null?'—':time(t).slice(11,19)
</script>
<template>
<article class="sensor smoke-card" :data-id="device.deviceId" :class="[info.tone,{selected}]" tabindex="0"
  @click="$emit('select')" @dblclick="$emit('detail')" @keydown.enter.self="$emit('detail')" @keydown.space.prevent.self="$emit('select')">
  <div class="row">
    <strong :title="device.name">{{device.name}}</strong><span class="fill"></span>
    <span class="state"><i class="dot"></i>{{info.badge}}</span>
  </div>
  <div class="code" :title="device.deviceId+' · '+device.busId+' / 从站 '+device.slaveAddr+' · '+device.location">
    {{device.deviceId}} · {{device.location || '未定位'}}
  </div>
  <div v-if="state" class="signal-line">
    <button :title="summary" :class="info.levels.length||info.fault?'hot':'blue'" @click.stop="$emit('alarms')" @dblclick.stop>{{summary}}</button>
    <small :class="state==='VALID'?'FRESH':'warning'">{{states[state]||state}} · {{info.communication}}</small>
  </div>
  <div class="readout">
    <div class="values">
      <small>热释离子数</small>
      <div><b>{{info.point?.value??'—'}}</b> <small>{{info.point?.unit}}</small></div>
    </div>
    <span v-if="info.offline" class="lost"><ico n="offline"/>离线</span>
    <SamplePlot v-else-if="series?.samples.length" mini :points="series.samples.slice(-60)" :unit="info.point?.unit||''" :expiry="device.expiryMs"/>
    <small v-else>等待采集</small>
  </div>
  <div class="env">
    <span v-for="p in environment" :key="p.name" :title="p.name"><ico :n="p.icon"/>{{p.value??'—'}} {{p.unit}}</span>
  </div>
  <div class="foot block">
    <div class="stamps">
      <small v-for="(b,i) in [info.ion,info.environment]" :key="i" :class="b?.freshness" :title="time(b?.reading.receivedAt??null)+' · '+(b?.reason || (b?labels[b.freshness]:'缺测'))">
        {{i?'环境':'离子'}} {{b?labels[b.freshness]:'缺测'}} {{stamp(b?.reading.receivedAt)}}
      </small>
    </div>
    <button class="device-heading link" @click.stop="$emit('detail')">详情 <ico n="right"/></button>
  </div>
</article>
</template>
