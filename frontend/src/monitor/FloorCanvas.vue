<script setup lang="ts">
import {computed, onUnmounted, ref, watch} from 'vue'
import type {FloorObject, Plan, Position} from './floor'
const props=defineProps<{src:string, plan:Plan, rows:FloorObject[], selected:string, draft?:Position, zoom:number, locked:boolean, stack:boolean}>()
const emit=defineEmits<{place:[Position],pick:[FloorObject]}>()
const image=ref<HTMLImageElement>()
const canvas=ref<HTMLElement>()
const fit=ref(0)
const size=ref({width:0,height:0})
const candidates=ref<string[]>([])
const failed=ref(false)
const loaded=ref(false)
// 100% 是可视范围内的完整底图，放大后允许滚动。标点只参考实际图片尺寸。
const observer=new ResizeObserver(entries=>{
  for(const entry of entries) {
    const {width,height}=entry.contentRect
    if(entry.target===canvas.value) fit.value=Math.min(width,height*props.plan.width/props.plan.height)
    else size.value={width,height}
  }
})
watch([canvas,image],([container,el])=>{
  observer.disconnect()
  if(container) observer.observe(container)
  if(el) observer.observe(el)
})
watch(()=>props.stack,()=>candidates.value=[])
onUnmounted(()=>observer.disconnect())

function position(p:Position) {
  return {left:p.x*100+'%',top:p.y*100+'%'}
}
// 直接取缩放后图片的边界，不包含滚动容器、居中留白和工具栏。
function place(e:MouseEvent) {
  if(props.stack || !image.value || !props.selected || props.locked || !loaded.value) return
  const rect=image.value.getBoundingClientRect()
  const x=(e.clientX-rect.left)/rect.width, y=(e.clientY-rect.top)/rect.height
  if(x>=0 && y>=0 && x<=1 && y<=1) emit('place',{x,y})
  candidates.value=[]
}
const groups=computed(()=>{
  const result:{at:Position,items:FloorObject[]}[]=[]
  const {width,height}=size.value
  for(const row of props.rows) {
    const p=row.mark
    if(!p || p.planId!==props.plan.id) continue
    const group=result.find(g=>Math.hypot((g.at.x-p.x)*width,(g.at.y-p.y)*height)<27)
    if(group) group.items.push(row)
    else result.push({at:p,items:[row]})
  }
  return result
})
const options=computed(()=>props.rows.filter(r=>candidates.value.includes(r.key)))
function choose(rows:FloorObject[]) {
  if(props.stack && rows.length===1) {
    const {x,y}=rows[0].mark!
    emit('place',{x,y})
    candidates.value=[]
    return
  }
  candidates.value=rows.length>1?rows.map(r=>r.key):[]
  if(rows.length===1) emit('pick',rows[0])
}
</script>
<template>
<div class="canvas-wrap">
  <div ref="canvas" class="floor-canvas">
    <span v-if="failed" role="alert">图纸无法读取或版本已失效，请重新读取。仍可从列表查看设备。</span>
    <div v-else class="floor-image" :style="{width:fit*zoom/100+'px'}">
      <img ref="image" :src="src" :alt="plan.name" draggable="false" @load="loaded=true" @error="failed=true" @click="place">
      <template v-if="loaded">
        <button v-for="g in groups" :key="g.items[0].key" type="button" :style="position(g.at)"
          :class="{picked:g.items.some(i=>i.key===selected),alarm:g.items.some(i=>i.alarms.length),review:g.items.some(i=>i.review)}"
          :title="g.items.map(i=>i.label+' '+i.name+' '+i.alarms.join('、')).join(' / ')" :disabled="locked||!!draft" @click="choose(g.items)">
          {{g.items.length>1?'×'+g.items.length:g.items[0].n||'●'}}
        </button>
        <span v-if="draft" class="draft-pin" :style="position(draft)">＋</span>
      </template>
    </div>
  </div>
  <div class="bar overlap" v-if="options.length">
    <strong>{{stack?'选择要复用的位置':'重叠标点'}}</strong><button v-for="o in options" :key="o.key" @click="choose([o])">{{o.label}} {{o.alias}}</button>
    <button @click="candidates=[]">收起</button>
  </div>
</div>
</template>
<style scoped>
.canvas-wrap{position:relative;min-width:0}
.floor-canvas{height:clamp(250px,39vh,480px);overflow:auto;display:flex;background-color:#071627;background-image:radial-gradient(#22405b 1px,transparent 1px);background-size:16px 16px;border:1px solid #2a4767;border-radius:8px;padding:20px}
.floor-image{position:relative;flex:none;margin:auto}
.floor-image img{display:block;width:100%;cursor:crosshair}
.online .floor-image button,.draft-pin{position:absolute;transform:translate(-50%,-50%);width:28px;height:28px;border:2px solid white;border-radius:50%;box-shadow:0 2px 6px #06132399;color:white;background:#0c71c8;font-size:13px;font-weight:bold;display:grid;place-items:center;padding:0}
.online .floor-image button.review{border:3px dashed #ffbc43;background:#71430e}
.online .floor-image button.alarm{background:#cf2946}
.online .floor-image button.picked{outline:3px solid #42f3ff;box-shadow:0 0 0 5px #0a4463}
.online .floor-image button:disabled{opacity:1}
.draft-pin{background:#03765e;border:2px dashed #b6ffed;color:white;pointer-events:none}
.overlap{position:absolute;bottom:8px;left:8px;right:8px;max-height:65%;overflow:auto;background:#102942fa;border:1px solid #3685bc;border-radius:8px}
.online .overlap{padding:10px}
</style>
