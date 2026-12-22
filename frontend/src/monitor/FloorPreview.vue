<script setup lang="ts">
import {computed,onUnmounted,ref,watch} from 'vue'
import type {Latest,Module} from './api'
import type {DeviceStatus} from './deviceStatus'

const props = defineProps<{devices:Latest[],module:Module,revision:number,describe:(device:Latest)=>DeviceStatus}>()
defineEmits<{detail:[id:string],locations:[]}>()
const dialog = ref<HTMLDialogElement>()
const url = ref('')
const error = ref('')
const chosen = ref('')
const marks = ref(new Map<string,{x:number,y:number}>())
const picked = computed(()=>props.devices.find(d=>d.deviceId===chosen.value))
function reset(){
  if (url.value) URL.revokeObjectURL(url.value)
  url.value=''
  marks.value.clear()
  chosen.value=''
  error.value=''
}
// 临时标记只用于本窗口预览，换图、切换模块或站端档案更新后立即作废。
watch(()=>[props.module,props.revision] as const,reset)
onUnmounted(reset)
function load(e:Event) {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  input.value=''
  if (!['image/png','image/jpeg'].includes(file.type) || file.size>10*1024*1024){
    error.value='请选择 10 MB 以内的 PNG 或 JPEG 图片'
    return
  }
  reset()
  url.value=URL.createObjectURL(file)
}
function place(e:MouseEvent) {
  if (!picked.value) return
  const rect = (e.currentTarget as HTMLImageElement).getBoundingClientRect()
  marks.value.set(picked.value.deviceId,{x:(e.clientX-rect.left)/rect.width,y:(e.clientY-rect.top)/rect.height})
}
function position(id:string) {
  const p = marks.value.get(id)!
  return {left:p.x*100+'%',top:p.y*100+'%'}
}
defineExpose({open:()=>dialog.value?.showModal()})
</script>
<template>
<dialog ref="dialog" class="floor-preview" aria-label="站点平面图">
  <div class="bar">
    <h2>站点平面图</h2><small>本页设备 · 临时预览</small><span class="fill"></span>
    <button @click="dialog?.close();$emit('locations')">位置管理</button>
    <button autofocus @click="dialog?.close()">关闭</button>
  </div>
  <p>选择本机图纸，在设备列表中选中设备，再点击图纸标点。图纸和标点仅在本窗口预览，换图、切换模块或更新通信档案时清空。</p>
  <div class="bar"><input aria-label="选择平面图" type="file" accept="image/png,image/jpeg" @change="load">
    <button v-if="url" @click="reset">清空预览</button><span v-if="error" role="alert">{{error}}</span>
  </div>
  <div class="floor-body">
    <div class="floor-canvas">
      <div v-if="url" class="floor-image">
        <img :src="url" alt="临时平面图" @click="place" @error="reset();error='图片无法读取'">
        <template v-for="d in devices" :key="d.deviceId">
          <button v-if="marks.has(d.deviceId)" :style="position(d.deviceId)" :class="[describe(d).tone,{picked:d===picked}]"
            :title="d.name+' · '+describe(d).badge" @click="chosen=d.deviceId">{{d.deviceId}}</button>
        </template>
      </div>
      <span v-else>请选择 PNG 或 JPEG 图纸</span>
    </div>
    <div class="floor-list">
      <p v-if="!devices.length">当前筛选范围内没有可标点的设备</p>
      <div v-for="d in devices" :key="d.deviceId" :class="{picked:d===picked}">
        <button @click="chosen=d.deviceId"><b>{{d.name}}</b>
          <small>{{d.deviceId}} · {{d.location||'未定位'}} · {{marks.has(d.deviceId)?'已标点':'未标点'}}</small>
          <span :class="describe(d).tone">{{describe(d).badge}} · 通信{{describe(d).communication}}</span>
        </button>
        <button v-if="d===picked && marks.has(d.deviceId)" class="link" @click="marks.delete(d.deviceId)">移除标点</button>
        <button class="link" @click="dialog?.close();$emit('detail',d.deviceId)">查看设备</button>
      </div>
    </div>
  </div>
</dialog>
</template>
