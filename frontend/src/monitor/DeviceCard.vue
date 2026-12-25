<script setup lang="ts">
import {useCodes} from './displayCodes'
const {deviceCode,lineCode}=useCodes()
import {computed} from 'vue'
import {labels,time,type Latest} from './api'
import {states} from './operations'
import type {DeviceStatus} from './deviceStatus'
import type {Series} from './trends'
import SamplePlot from './SamplePlot.vue'
import CurrentLoops from './CurrentLoops.vue'

const props = defineProps<{
  device:Latest, info:DeviceStatus, series?:Series, selected:boolean, state?:string, summary:string, loop:number
}>()
defineEmits<{select:[],detail:[no:number],alarms:[]}>()
const current = computed(()=>props.device.module==='current')
const environment = computed(()=>['temperature','humidity','voltage'].map((metric,i)=>{
  const p = props.info.environment?.reading.points.find(p=>p.metric===metric)
  return {name:labels[metric],icon:['temp','water','bolt'][i],value:p?.value,unit:p?.unit}
}))
const stamp = (t?:number|null)=>t==null?'—':time(t).slice(11,19)
</script>
<template>
<article class="sensor device-card" :data-id="device.deviceId" :class="[info.tone,current?'current-card':'smoke-card',{selected}]" tabindex="0"
  @click="$emit('select')" @dblclick="$emit('detail',loop)" @keydown.enter.self="$emit('detail',loop)" @keydown.space.prevent.self="$emit('select')">
  <div class="row" :title="deviceCode(device.deviceId)+' · '+(device.location||'未定位')">
    <strong :title="device.name">{{device.name}}</strong><span class="fill"></span>
    <span class="state"><i class="dot"></i>{{info.badge}}</span>
  </div>
  <div class="code" :title="deviceCode(device.deviceId)+' · '+lineCode(device.busId)+' / 从站 '+device.slaveAddr+' · '+device.location">
    {{deviceCode(device.deviceId)}} · {{device.location || '未定位'}}
  </div>
  <div v-if="state" class="signal-line">
    <button :title="summary" :class="info.levels.length||info.limit||info.fault?'hot':'blue'" @click.stop="$emit('alarms')" @dblclick.stop>{{summary}}</button>
    <small :class="state==='VALID'?'FRESH':'warning'">{{states[state]||state}} · {{info.communication}}</small>
  </div>
  <div class="readout">
    <small v-if="current" class="trend-caption">{{loop}} 路 · 总泄漏电流（原始字）</small>
    <div v-else class="values">
      <small>热释离子数</small>
      <div><b>{{info.point?.value??'—'}}</b> <small>{{info.point?.unit}}</small></div>
    </div>
    <span v-if="info.offline" class="lost"><ico n="offline"/>离线</span>
    <SamplePlot v-else-if="series?.samples.length" mini :points="series.samples.slice(-60)" :unit="current?'原始字':info.point?.unit||''" :expiry="device.expiryMs"/>
    <small v-else>等待采集</small>
  </div>
  <template v-if="current">
    <CurrentLoops :info="info" :loop="selected?loop:undefined" :state="state" @choose="$emit('detail',$event)"/>
    <div class="status-words"><small v-for="(word,i) in info.words" :key="i">状态字 {{i+4}} <b>{{word}}</b></small></div>
  </template>
  <div v-else class="env">
    <span v-for="p in environment" :key="p.name" :title="p.name"><ico :n="p.icon"/>{{p.value??'—'}} {{p.unit}}</span>
  </div>
  <div class="foot block">
    <div class="stamps">
      <small v-for="(b,i) in info.blocks" :key="i" :class="b?.freshness" :title="time(b?.reading.receivedAt??null)+' · '+(b?.reason || (b?labels[b.freshness]:'缺测'))">
        {{current?(i?'C00':'C72'):(i?'环境':'离子')}} {{b?labels[b.freshness]:'缺测'}} {{stamp(b?.reading.receivedAt)}}
      </small>
    </div>
    <button class="device-heading link" @click.stop="$emit('detail',loop)">详情 <ico n="right"/></button>
  </div>
</article>
</template>
