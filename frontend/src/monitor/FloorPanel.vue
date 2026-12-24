<script setup lang="ts">
import {computed,nextTick,onUnmounted,reactive,ref} from 'vue'
import {message,request,type Module,type Station} from './api'
import {areaTree,floorView,objects,type FloorObject,type FloorView,type Layout,type Position} from './floor'
import type {Alarm} from './operations'
import FloorCanvas from './FloorCanvas.vue'

const props=defineProps<{station:Station,module:Module,initialId?:string,view?:FloorView,error:string,
  events:(id:string)=>Alarm[],state:(id:string)=>string}>()
const emit=defineEmits<{detail:[string,number,FloorView]}>()
const v=reactive({...floorView(),...props.view})
const data=ref<Layout>()
const busy=ref(false)
const error=ref('')
const notice=ref('')
const list=ref<HTMLElement>()
const draft=ref<Position>()
const stack=ref(false)
const imageRead=ref(0)
const form=ref<'newArea'|'editArea'|'upload'|'replace'>()
const name=ref('')
const parent=ref(0)
const file=ref<File>()
const controller=new AbortController()
const path='floor/'+props.module+'/'
const areaForm=computed(()=>form.value==='newArea'||form.value==='editArea')
const dirty=computed(()=>!!draft.value||!!form.value)
const stale=computed(()=>data.value && props.station.networkRevision!==data.value.networkRevision)
const tree=computed(()=>areaTree(data.value?.areas||[],props.station.name))
const area=computed(()=>tree.value.find(a=>a.id===v.area))
const plans=computed(()=>data.value?.plans.filter(p=>p.areaId===v.area)||[])
const plan=computed(()=>plans.value.find(p=>p.id===v.plan))
const rows=computed(()=>data.value?objects(data.value,props.station,props.events,props.state,props.error):[])
const options={all:'全部对象',area:'本区及下级',plan:'当前图纸',missing:'未定位',review:'待复核',alarm:'活动告警',abnormal:'通信异常或待核'}
const visible=computed(()=>rows.value.filter(r=>{
  if(draft.value && r.key===v.selected) return true
  if(v.subset && !v.subset.includes(r.id)) return false
  if(v.layer==='device' && r.n || v.layer==='loop' && !r.n) return false
  if(![r.label,r.name,r.location,r.alias,r.plan?.name].join(' ').toLowerCase().includes(v.search.trim().toLowerCase())) return false
  switch(v.filter){
    case 'area':return !!r.plan && tree.value.find(a=>a.id===r.plan!.areaId)?.path.includes(v.area)
    case 'plan':return r.plan?.id===v.plan
    case 'missing':return !r.mark
    case 'review':return r.review
    case 'alarm':return r.alarms.length>0
    case 'abnormal':return r.abnormal
    default:return true
  }
}))
const selected=computed(()=>visible.value.find(o=>o.key===v.selected))
const totals=computed(()=>{
  const count=(items:FloorObject[])=>new Set(items.map(o=>o.id)).size
  const active=visible.value.filter(o=>o.alarms.length)
  return {devices:count(visible.value),loops:visible.value.filter(o=>o.n).length,alarms:count(active),
    alarmLoops:active.filter(o=>o.n).length,missing:visible.value.filter(o=>!o.mark).length,
    review:visible.value.filter(o=>o.review).length,abnormal:count(visible.value.filter(o=>o.abnormal))}
})
const imageUrl=computed(()=>'/api/v1/'+path+'image?'+new URLSearchParams({stationId:props.station.stationId,
  id:String(v.plan),version:String(plan.value?.version)}))
function switchArea(id:number,planId?:number) {
  stack.value=false
  v.area=id
  v.plan=planId??plans.value[0]?.id??0
  v.version=plan.value?.version??0
  v.zoom=100
}
function pick(row:FloorObject) {
  if(dirty.value||busy.value) return
  stack.value=false
  v.selected=row.key
  if(row.plan && row.plan.id!==v.plan) switchArea(row.plan.areaId,row.plan.id)
  nextTick(()=>list.value?.querySelector('[aria-pressed=true]')?.scrollIntoView({block:'nearest'}))
}
function resetFilters() {
  stack.value=false
  Object.assign(v,{search:'',layer:'all',filter:'all',subset:undefined})
}
function cancel() {
  stack.value=false
  draft.value=undefined
  form.value=undefined
  file.value=undefined
  error.value=''
  notice.value=''
}
function canLeave(){
  return !busy.value && (!dirty.value || window.confirm('放弃未保存的地图修改？'))
}
defineExpose({canLeave})
onUnmounted(()=>controller.abort())

async function run(task:()=>Promise<void>) {
  busy.value=true
  error.value=notice.value=''
  try {await task()} catch(e){error.value=message(e)} finally {busy.value=false}
}
function validate(result:Layout) {
  if(result.stationId!==props.station.stationId || result.module!==props.module || !result.areas.some(a=>a.id===0))
    throw new Error('平面图与当前站点或模块不一致，请重新登录')
  return result
}
function load(first=false) {
  if(!canLeave()) return
  run(async()=>{
    const result=validate(await request<Layout>(path+'layout',controller.signal))
    cancel()
    data.value=result
    imageRead.value++
    const previous=v.version
    if(!area.value || !plan.value) {
      const firstPlan=first && !v.plan?result.plans[0]:undefined
      switchArea(firstPlan?.areaId??area.value?.id??0)
    }
    if(first && !v.selected && props.initialId) v.selected=props.initialId+'/0'
    const target=selected.value
    if(first && !previous && target?.plan) switchArea(target.plan.areaId,target.plan.id)
    if(previous && plan.value?.version!==previous) notice.value='原图纸已变更或移除，请核对标点与图版'
    v.version=plan.value?.version??0
    await nextTick()
    if(list.value) {
      if(v.scroll) list.value.scrollTop=v.scroll
      else list.value.querySelector('[aria-pressed=true]')?.scrollIntoView({block:'nearest'})
    }
  })
}
function edit(kind:NonNullable<typeof form.value>) {
  cancel()
  form.value=kind
  name.value=kind==='editArea'?area.value!.name:kind==='replace'?plan.value!.name:''
  parent.value=kind==='editArea'?data.value!.areas.find(a=>a.id===v.area)!.parentId:v.area
}
function chooseFile(e:Event) {
  const input=e.target as HTMLInputElement
  file.value=input.files?.[0]
  error.value=''
  if(!file.value) return
  if(!['image/png','image/jpeg'].includes(file.value.type) || file.value.size>10*1024*1024 || !file.value.size){
    error.value='请选择 10 MB 以内的 PNG 或 JPEG 图片'
    file.value=undefined
    input.value=''
  } else if(!name.value) name.value=file.value.name.replace(/\.[^.]+$/,'').slice(0,64)
}

// 草稿与服务端快照隔离。任何失败均保留原图、正式点及草稿，便于重载前核对。
function save(action:string,fields:object,success:string) {
  const base=data.value!
  const stamp={stationId:base.stationId,revision:base.revision,networkRevision:base.networkRevision}
  const mode=form.value
  const oldParent=area.value?.path.at(-2)
  const oldPlan=v.plan
  run(async()=>{
    const query=new URLSearchParams({stationId:base.stationId,revision:String(base.revision),networkRevision:String(base.networkRevision),
      areaId:String(v.area),id:String(mode==='replace'?v.plan:0),name:name.value.trim()})
    const result=validate(action==='upload'
      ?await request<Layout>(path+'plans?'+query,controller.signal,'POST',file.value)
      :await request<Layout>(path+'layout',controller.signal,'PUT',{...stamp,action,...fields}))
    if(result.revision!==base.revision+1) throw new Error('保存结果待核对，请重新读取')
    data.value=result
    if(mode==='newArea') switchArea(result.revision)
    if(action==='deleteArea') switchArea(oldParent??0)
    if(action==='deletePlan') switchArea(v.area)
    if(action==='upload') switchArea(v.area,mode==='replace'?oldPlan:result.revision)
    cancel()
    notice.value=success
  })
}
function submit() {
  if(areaForm.value) save('area',{id:form.value==='editArea'?v.area:0,parentId:parent.value,name:name.value.trim()},'区域已保存')
  else if(file.value && (form.value!=='replace'||confirm('替换后两个模块的原标点均须复核，确认替换？')))
    save('upload',{},form.value==='replace'?'图纸已替换，请逐一复核旧标点':'平面图已上传')
}
function remove(type:'Area'|'Plan') {
  const item=type==='Area'?area.value:plan.value
  if(item && confirm('确认删除「'+item.name+'」？')) save('delete'+type,{id:item.id},'已删除「'+item.name+'」')
}
function locate(point?:Position) {
  const o=selected.value
  if(!o) return
  const target={deviceId:o.id,...(o.n?{loopNo:o.n}:{})}
  if(!point) {
    if(confirm('解除 '+o.label+' 的定位？')) save('unmark',target,'已解除定位')
  } else if(plan.value) {
    save('mark',{...target,planId:v.plan,version:plan.value.version,x:point.x,y:point.y},'已保存 '+o.label+' 的定位')
  }
}
function detail() {
  const o=selected.value
  if(o && canLeave()) emit('detail',o.id,o.n,{...v,scroll:list.value?.scrollTop||0})
}
load(true)
</script>

<template>
<div class="floor-panel">
  <div class="bar floor-tools">
    <select aria-label="区域树" :value="v.area" :disabled="busy||dirty" @change="switchArea(Number(($event.target as HTMLSelectElement).value))">
      <option v-for="a in tree" :key="a.id" :value="a.id">{{a.label}}</option>
    </select>
    <button :disabled="!data||busy||dirty" @click="edit('newArea')">新增区域</button>
    <button :disabled="!v.area||busy||dirty" @click="edit('editArea')">修改区域</button>
    <button :disabled="!v.area||busy||dirty" @click="remove('Area')">删除区域</button>
    <span class="spacer"></span><small v-if="data">地图 v{{data.revision}}</small>
    <button :disabled="busy" @click="load()">重新读取</button>
  </div>
  <div v-if="error||stale" role="alert">{{error||'设备档案已更新，请重新读取后核对'}}</div>
  <div v-else-if="notice||busy" role="status" class="blue">{{busy?'正在处理…':notice}}</div>
  <template v-if="data">
    <div class="bar floor-tools">
      <select aria-label="区域图纸" :value="v.plan" :disabled="!plans.length||busy||dirty" @change="switchArea(v.area,Number(($event.target as HTMLSelectElement).value))">
        <option v-if="!plans.length" :value="0">本区未上传图纸</option>
        <option v-for="p in plans" :key="p.id" :value="p.id">{{p.name}} · v{{p.version}}</option>
      </select>
      <button class="active" :disabled="busy||dirty" @click="edit('upload')">上传平面图</button>
      <button :disabled="!plan||busy||dirty" @click="edit('replace')">替换图纸</button>
      <button :disabled="!plan||busy||dirty" @click="remove('Plan')">删除图纸</button>
      <span class="spacer"></span>
      <template v-if="plan">
        <small>{{plan.width}} × {{plan.height}}</small>
        <button aria-label="缩小" :disabled="v.zoom<=50" @click="v.zoom-=25">−</button>
        <button title="恢复 100%" @click="v.zoom=100">{{v.zoom}}%</button>
        <button aria-label="放大" :disabled="v.zoom>=300" @click="v.zoom+=25">＋</button>
      </template>
    </div>
    <form v-if="form" class="bar floor-form" @submit.prevent="submit">
      <template v-if="areaForm">
        <label>上级区域 <select aria-label="上级区域" v-model.number="parent" :disabled="busy">
          <option v-for="a in tree.filter(a=>form!=='editArea'||!a.path.includes(v.area))" :key="a.id" :value="a.id">{{a.label}}</option>
        </select></label>
      </template>
      <template v-else>
        <input aria-label="选择平面图" type="file" accept="image/png,image/jpeg" :disabled="busy" @change="chooseFile">
        <small>PNG / JPEG · ≤ 10 MB</small>
      </template>
      <input v-model="name" :aria-label="areaForm?'区域名称':'图纸名称'" :placeholder="areaForm?'区域名称':'图纸名称'" maxlength="64" :disabled="busy">
      <button class="active" :disabled="busy||!name.trim()||(!areaForm&&!file)">{{areaForm?'保存区域':form==='replace'?'确认替换':'确认上传'}}</button>
      <button type="button" :disabled="busy" @click="cancel">取消</button>
    </form>
    <div class="bar floor-filters">
      <input type="search" v-model="v.search" placeholder="设备、回路、位置或图纸" aria-label="定位搜索" :disabled="dirty||busy">
      <select v-if="module==='current'" v-model="v.layer" aria-label="标点图层" :disabled="dirty||busy">
        <option value="all">整机与回路</option><option value="device">仅整机</option><option value="loop">仅回路</option>
      </select>
      <select v-model="v.filter" aria-label="定位筛选" :disabled="dirty||busy">
        <option v-for="(label,key) in options" :key="key" :value="key">{{label}}</option>
      </select>
      <button :disabled="dirty||busy" @click="resetFilters">{{v.subset?'清除首页筛选':'重置筛选'}}</button>
      <span class="spacer"></span>
      <strong>{{totals.devices}} 台 <template v-if="module==='current'">· {{totals.loops}} 路</template></strong>
      <span>未定位 {{totals.missing}}</span><span class="warning" v-if="totals.review">待复核 {{totals.review}}</span>
      <span v-if="station.operationsEnabled" class="hot">告警 {{totals.alarms}} 台 <template v-if="module==='current'">· {{totals.alarmLoops}} 路</template></span>
      <span v-if="totals.abnormal" class="warning">通信异常或待核 {{totals.abnormal}} 台</span>
    </div>
    <div class="floor-body">
      <div class="floor-main">
        <FloorCanvas v-if="plan" :key="imageUrl+':'+imageRead" :stack="stack && !!selected" :src="imageUrl" :plan="plan" :rows="visible" :selected="selected?.key||''" :zoom="v.zoom"
          :locked="busy||!!form||!!stale" :draft="draft" @pick="pick" @place="draft=$event;stack=false;notice='';error=''"/>
        <div v-else class="no-plan"><b>{{area?.name}} · 暂无平面图</b><span>上传图纸后可标点，也可以从列表查看设备。</span></div>
        <div class="bar chosen" v-if="selected">
          <strong>{{selected.label}} {{selected.alias}}</strong>
          <span>{{selected.name}} · {{selected.location||'未填写文字位置'}}</span>
          <span :class="{warning:selected.abnormal}">{{selected.communication}}</span>
          <span class="hot" v-if="selected.alarms.length">{{selected.alarms.join('、')}}</span>
          <span v-else>{{!station.operationsEnabled?'未启用告警':state(selected.id)==='VALID'?'无活动告警':'告警待核'}}</span>
          <span class="spacer"></span>
          <button :disabled="busy||dirty||!selected.enabled" @click="detail">设备详情</button>
        </div>
        <div v-if="selected" class="bar floor-actions">
          <template v-if="draft">
            <b class="green">预览 {{(draft.x*100).toFixed(2)}}% / {{(draft.y*100).toFixed(2)}}%</b>
            <button class="active" :disabled="busy||stale" @click="locate(draft)">保存定位</button>
            <button :disabled="busy" @click="cancel">取消移点</button>
          </template>
          <template v-else>
            <span v-if="plan">{{stack?'请选择图中的已有标点':'点击图纸预览'+(selected.mark?'新位置':'标点')}}</span>
            <button v-if="plan && visible.some(o=>o.plan===plan && o!==selected)" :class="{active:stack}" :disabled="busy||dirty||stale" @click="stack=!stack">{{stack?'取消同点定位':'同点定位'}}</button>
            <button v-if="selected.review && selected.plan===plan && plan" :disabled="busy||dirty||stale" @click="locate(selected.mark)">确认原位置</button>
            <button v-if="selected.mark" :disabled="busy||dirty||stale" @click="locate()">解除定位</button>
          </template>
        </div>
        <p v-else>从列表选择对象，点击图纸预览标点，再保存定位。</p>
      </div>
      <div ref="list" class="floor-list">
        <p v-if="!visible.length">{{rows.length?'没有匹配的对象，请重置筛选':'本模块暂无设备，请先到设备管理新增设备'}}</p>
        <button v-for="o in visible" :key="o.key" :data-object="o.key" :aria-pressed="o===selected" :disabled="dirty||busy" @click="pick(o)">
          <b>{{o.label}} {{o.alias}}</b><small>{{o.name}} {{o.disabled?'· 回路停用':''}}</small>
          <span :class="o.review?'warning':o.mark?'blue':'muted'">{{o.plan?.name||'未定位'}} {{o.review?'· 待复核':''}}</span>
          <small :class="{warning:o.abnormal}">{{o.communication}}</small>
          <span v-if="o.alarms.length" class="hot">{{o.alarms.join('、')}}</span>
        </button>
      </div>
    </div>
  </template>
</div>
</template>

<style scoped>
.floor-panel{overflow-wrap:anywhere}
.online .floor-panel .bar{padding:6px 0}
.floor-panel select,.floor-panel input{background:#0a1c30;border:1px solid #315272;border-radius:6px;padding:6px 9px;width:auto;max-width:100%;color:#d4eaff}
.floor-tools select{width:clamp(170px,19vw,275px)}
.floor-form input,.floor-form select{max-width:min(100%,235px)}
.online .floor-panel .floor-form{padding:12px;background:#112f4b;border-radius:8px;border:1px solid #2a608e}
.online .floor-filters{font-size:.93em;border-top:1px solid #2b4665;margin:4px 0 6px}
.floor-body{display:grid;grid-template-columns:minmax(0,1fr) minmax(218px,24%);gap:14px}
.floor-main,.floor-list{min-width:0}
.floor-list{overflow:auto;max-height:clamp(330px,51vh,570px);border:1px solid #294866;border-radius:8px;background:#0b1c30}
.online .floor-list button{width:100%;padding:10px 12px;white-space:normal;text-align:left;display:grid;grid-template-columns:minmax(0,1fr) auto;justify-items:start;gap:5px;border-bottom:1px solid #25425f}
.floor-list button b,.floor-list button small:first-of-type{grid-column:1/-1}
.floor-list button small{color:#a3c0db}
.floor-list button[aria-pressed=true],.floor-list button:hover{box-shadow:inset 3px 0 #4fc9ff;background:#163e67}
.no-plan{border-radius:8px;border:1px dashed #396690;min-height:clamp(250px,39vh,480px);background:#0a1c30;display:grid;place-content:center;text-align:center;gap:12px;color:#a5c0dc}
.floor-panel p{color:#9db6d2;padding:8px}
.online .floor-panel .chosen{border-bottom:1px solid #294866}
@media(max-width:960px){.floor-body{grid-template-columns:minmax(0,1fr)}.floor-list{max-height:260px}}
</style>
