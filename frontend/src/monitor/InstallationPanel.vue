<script setup lang="ts">
import {computed, onUnmounted, ref, watch} from 'vue'
import {labels, message, RequestError, type Module, type Station} from './api'
import {gatewayCode, circuitFields, inventory, type Circuit, type Equipment, type Inventory} from './network'
import {downloadCsv} from './csv'

const props=defineProps<{station:Station,module:Module,mode:'loops'|'locations',initialId?:string,initialLoop?:number}>()
const emit=defineEmits<{changed:[],back:[string],detail:[string,number]}>()
const circuits=props.mode==='loops'
const data=ref<Inventory>()
const remote=ref<Inventory>()
const busy=ref(false)
const error=ref('')
const notice=ref('')
const search=ref('')
const unlocated=ref(false)
const rows=ref<HTMLDivElement>()
const id=ref(props.initialId??'')
const no=ref(props.initialLoop || (circuits?1:0))
const draft=ref<Circuit[]>([])
const position=ref({location:'',siteAddress:''})
const controller=new AbortController()
onUnmounted(()=>controller.abort())

const devices=computed(()=>(data.value?.devices??[]).filter(d=>d.module===props.module)
  .sort((a,b)=>a.sort-b.sort||a.code.localeCompare(b.code)))
const device=computed(()=>devices.value.find(d=>d.id===id.value))
// 展示序号按本模块完整档案排序，筛选不重新编号。查询和写入只用设备内部 ID、本机号。
const offsets=computed(()=>new Map(devices.value.map((d,index)=>[d.id,index*6])))
function displayNumber(deviceId:string,loopNo:number) {
  return String((offsets.value.get(deviceId)??0)+loopNo).padStart(2,'0')
}
const selected=computed(()=>draft.value.find(l=>l.loopNo===no.value))
const source=computed(()=>device.value?.loops.find(l=>l.loopNo===no.value))
const stale=computed(()=>data.value && Math.max(props.station.networkRevision,remote.value?.revision??0)>data.value.revision)
const keys=[...Object.keys(circuitFields),'enabled'] as (keyof typeof circuitFields|'enabled')[]
const changedNos=computed(()=>draft.value.filter(l=>{
  const original=device.value?.loops.find(o=>o.loopNo===l.loopNo)
  return original && keys.some(k=>original[k]!==l[k])
}).map(l=>l.loopNo))
const dirty=computed(()=>!!device.value && (circuits ? changedNos.value.length>0 :
  position.value.location!==(source.value??device.value).location || (!no.value && position.value.siteAddress!==device.value.siteAddress)))
const fieldLimit={alias:64,location:128,startPoint:100,endPoint:100,model:64,specification:100}
const matching=computed(()=>{
  const term=search.value.trim().toLowerCase()
  return devices.value.flatMap(d=>{
    const targets:(Circuit|undefined)[]=circuits ? d.loops : [undefined,...d.loops]
    return targets.filter(l=>{
      const location=(l??d).location
      return !(unlocated.value && location) &&
        [d.code,d.name,gatewayCode(data.value,d.gatewayId),l?.alias,location,l?'第'+l.loopNo+'路':d.siteAddress,
          l?displayNumber(d.id,l.loopNo):''].join(' ').toLowerCase().includes(term)
    }).map(l=>({d,l}))
  })
})
const target=computed(()=>device.value?.name+' · '+(no.value?no.value+' 路':'整机'))
// 搜索或补全位置后，编辑区必须对应列表中仍然可见的对象。
watch(matching,items=>{
  if(circuits || dirty.value || !items.length || items.some(({d,l})=>d.id===id.value && (l?.loopNo??0)===no.value)) return
  id.value=items[0].d.id
  no.value=items[0].l?.loopNo??0
  const saved=notice.value
  reset()
  notice.value=saved
})
watch([matching,id,no],()=>{
  const pane=rows.value
  const row=pane?.querySelector('tr.picked')
  if(!pane || !row) return
  const box=pane.getBoundingClientRect(), item=row.getBoundingClientRect()
  const top=box.top+(pane.querySelector('thead')?.clientHeight??0)
  if(item.top<top) pane.scrollTop+=item.top-top-1
  else if(item.bottom>box.bottom) pane.scrollTop+=item.bottom-box.bottom+1
},{flush:'post'})
const latest=computed(()=>remote.value?.devices.find(d=>d.id===id.value && d.module===props.module &&
  d.createdRevision===device.value?.createdRevision))
const differences=computed(()=>{
  const old=device.value, next=latest.value
  if(!old || !next) return []
  const changes:string[]=[]
  if(!circuits && !no.value) {
    if(next.location!==old.location) changes.push('安装位置 · '+(next.location||'未定位'))
    if(next.siteAddress!==old.siteAddress) changes.push('安装地址 · '+(next.siteAddress||'未填写'))
  } else for(const l of next.loops) {
    if(!circuits && no.value!==l.loopNo) continue
    const original=old.loops.find(v=>v.loopNo===l.loopNo)
    for(const k of keys) if(original && original[k]!==l[k] && (circuits || k==='location'))
      changes.push(l.loopNo+' 路'+(k==='enabled'?'状态':circuitFields[k])+' · '+(k==='enabled'?(l.enabled?'启用':'停用'):l[k]||'未填写'))
  }
  return changes
})

function canLeave() { return !busy.value && (!dirty.value || window.confirm('尚有未保存的修改，确定放弃草稿吗？')) }
defineExpose({canLeave})
function reset() {
  draft.value=device.value?.loops.map(l=>({...l}))??[]
  position.value={location:(source.value??device.value)?.location??'',siteAddress:device.value?.siteAddress??''}
  error.value=notice.value=''
}
function choose(d:Equipment,n:number) {
  if(busy.value || (d.id===id.value && n===no.value)) return
  if(circuits && d.id===id.value) { no.value=n;notice.value='';return }
  if(!canLeave()) return
  id.value=d.id
  no.value=n
  reset()
}
function selectDevice(event:Event) {
  const input=event.target as HTMLSelectElement
  const found=devices.value.find(d=>d.id===input.value)
  if(found) choose(found,1)
  input.value=id.value
}
async function load() {
  if(!canLeave()) return
  busy.value=true
  try {
    data.value=await inventory(props.station.stationId,controller.signal)
    remote.value=undefined
    if(!device.value) { id.value=devices.value[0]?.id??'';no.value=circuits?1:0 }
    reset()
  } catch(e) { error.value=message(e) }
  finally { busy.value=false }
}
async function compare() {
  try {
    const result=await inventory(props.station.stationId,controller.signal)
    if(result.revision>(remote.value?.revision??data.value?.revision??0)) remote.value=result
  } catch(e) { error.value=message(e) }
}
watch(()=>props.station.networkRevision,()=>{ if(stale.value) compare() })
// 仅把用户实际改过的字段放回新版本。回路始终按设备 ID 和本机号匹配。
function resume() {
  if(!remote.value || !device.value || !latest.value) return
  const previous=device.value
  const priorLocation=(source.value??previous).location
  const edits=draft.value, text=position.value
  data.value=remote.value
  remote.value=undefined
  reset()
  if(!circuits) {
    if(priorLocation!==text.location) position.value.location=text.location
    if(previous.siteAddress!==text.siteAddress) position.value.siteAddress=text.siteAddress
    return
  }
  for(const item of edits) {
    const old=previous.loops.find(l=>l.loopNo===item.loopNo)
    const next=draft.value.find(l=>l.loopNo===item.loopNo)
    if(old && next) for(const k of keys) if(old[k]!==item[k]) Object.assign(next,{[k]:item[k]})
  }
}
async function save() {
  if(!data.value || busy.value || stale.value || !dirty.value) return
  const {stationId,revision}=data.value
  const changes=circuits ? {loops:draft.value} : no.value ? {loopNo:no.value,location:position.value.location} : position.value
  busy.value=true
  error.value=notice.value=''
  try {
    const next=await inventory(stationId,controller.signal,{
      path:'devices/'+id.value+(circuits?'/loops':'/position'),method:circuits?'PUT':'PATCH',revision,fields:changes
    })
    data.value=next
    remote.value=undefined
    reset()
    notice.value=circuits?'六回路资料已保存':'安装位置已保存'
    emit('changed')
  } catch(e) {
    error.value=message(e)
    if(e instanceof RequestError && e.status===409) await compare()
  } finally { busy.value=false }
}
function exportRows() {
  downloadCsv(labels[props.module]+(circuits?'回路资料':'安装位置')+'.csv',[
    ['设备编号','设备名称','网关','从站','设备状态','对象','展示序号','回路别名','回路状态','安装位置','整机地址','起点','终点','线缆型号','规格'],
    ...matching.value.map(({d,l})=>[d.code,d.name,gatewayCode(data.value,d.gatewayId),d.slave,d.enabled?'启用':'停用',l?l.loopNo+' 路':'整机',
      l?displayNumber(d.id,l.loopNo):'',l?.alias,l?(l.enabled?'启用':'停用'):'',(l??d).location,d.siteAddress,l?.startPoint,l?.endPoint,l?.model,l?.specification])
  ])
}
load()
</script>

<template>
<div class="assets">
  <div class="bar header">
    <h3>{{circuits?'六回路管理':'设备安装位置'}}</h3><small v-if="data">配置版本 {{data.revision}}</small>
    <span class="spacer"></span>
    <button :disabled="busy" @click="emit('back',id)">设备档案</button>
    <button :disabled="busy" @click="load">刷新</button>
    <button :disabled="!matching.length || busy || dirty || !!stale" @click="exportRows">{{circuits?'导出全部回路':'导出 CSV'}}</button>
  </div>
  <div v-if="error || stale" role="alert">
    {{error || '其他窗口已更新配置，请核对草稿。'}}
    <button :disabled="busy" @click="load">重新读取</button>
    <template v-if="remote && remote.revision>=station.networkRevision && stale">
      <button v-if="latest" :disabled="busy" @click="resume">保留修改并继续编辑</button>
      <span v-else>原设备已删除或重建，请重新读取。</span>
      <div v-for="change in differences" :key="change">最新值　{{change}}</div>
    </template>
  </div>
  <div v-if="!data && busy">正在读取档案…</div>
  <p v-else-if="data && !device">尚无{{labels[module]}}设备，请先在设备档案中新增。</p>
  <template v-if="data && device">
    <div v-if="circuits" class="bar filters">
      <select :value="id" aria-label="选择电流设备" :disabled="busy" @change="selectDevice">
        <option v-for="d in devices" :key="d.id" :value="d.id">{{d.name}} · {{d.code}}{{d.enabled?'':'（已停用）'}}</option>
      </select>
      <span>{{gatewayCode(data,device.gatewayId)}} / 从站 {{device.slave}}</span><small>整机位置　{{device.location||'未定位'}}</small>
    </div>
    <div v-else class="bar filters">
      <input type="search" aria-label="位置查询" placeholder="设备名称、编号、别名或位置" v-model="search" :disabled="busy || dirty">
      <label><input type="checkbox" v-model="unlocated" :disabled="busy || dirty"> 仅未定位</label>
      <button @click="search='';unlocated=false" :disabled="busy || dirty">重置</button>
      <small>共 {{matching.length}} 项</small>
    </div>
    <div class="layout">
      <div class="rows" ref="rows">
        <table v-if="circuits">
          <thead><tr><th>序号</th><th>本机号</th><th>回路别名</th><th>安装位置</th><th>状态</th></tr></thead>
          <tbody><tr v-for="l of draft" :key="l.loopNo" :class="{picked:no===l.loopNo}" :data-loop="l.loopNo" @click="choose(device,l.loopNo)">
            <td>{{displayNumber(id,l.loopNo)}}</td>
            <td><button type="button" :aria-pressed="no===l.loopNo">{{l.loopNo}} 路</button><i v-if="changedNos.includes(l.loopNo)">*</i></td>
            <td>{{l.alias||'未配置'}}</td><td>{{l.location||'未定位'}}</td>
            <td :class="l.enabled?'blue':'warning'">{{l.enabled?'启用':'停用'}}</td>
          </tr></tbody>
        </table>
        <table v-else>
          <thead><tr><th>设备名称 / 编号</th><th>对象</th><th>安装位置</th></tr></thead>
          <tbody><tr v-for="{d,l} in matching" :key="d.id+'/'+(l?.loopNo??0)" :class="{picked:id===d.id && no===(l?.loopNo??0)}"
            :data-position="d.id+'/'+(l?.loopNo??0)" @click="choose(d,l?.loopNo??0)">
            <td>{{d.name}}<small>{{d.code}}{{d.enabled?'':' · 停用'}}</small></td>
            <td><button type="button">{{l?l.loopNo+' 路':'整机'}}</button><small v-if="l?.alias">{{l.alias}}</small></td>
            <td>{{(l??d).location||'未定位'}}</td>
          </tr><tr v-if="!matching.length"><td colspan="3">无匹配位置，请修改筛选条件。</td></tr></tbody>
        </table>
      </div>
      <form v-if="matching.length" @submit.prevent="save" @input="notice='';error=''">
        <div class="target"><strong>{{target}}</strong><small>{{device.code}}</small></div>
        <fieldset :disabled="busy">
          <template v-if="circuits && selected">
            <label v-for="(label,key) in circuitFields" :key="key" :class="{wide:key==='location'}">{{label}}
              <input :name="key" :maxlength="fieldLimit[key]" v-model.trim="selected[key]" placeholder="未配置">
            </label>
            <label class="loop-enabled">回路状态<select name="enabled" v-model="selected.enabled">
              <option :value="true">启用</option><option :value="false">停用</option>
            </select></label>
          </template>
          <template v-else>
            <label class="wide">安装位置<input name="location" v-model.trim="position.location" :maxlength="no?128:100" placeholder="留空表示未定位"></label>
            <label class="wide" v-if="!no">安装地址<input name="siteAddress" v-model.trim="position.siteAddress" maxlength="100"></label>
            <small class="wide">原位置　{{(source??device).location||'未定位'}}</small>
            <small class="wide">只更新选中对象，历史告警保留发生时的位置。</small>
          </template>
        </fieldset>
        <div class="bar">
          <small role="status" v-if="notice && circuits">{{notice}}</small>
          <button type="button" :disabled="busy || !dirty" @click="reset">撤销修改</button>
          <button class="active" :disabled="busy || !dirty || !!stale">{{busy?'保存中…':circuits?'保存六回路':'保存位置'}}</button>
        </div>
      </form>
    </div>
    <div class="bar">
      <small v-if="circuits">已修改 {{changedNos.length}} 路 · 六路统一保存，停用单路仍保留整机采样。</small>
      <small v-else>整机和回路的位置分别维护，留空可清除。</small>
      <small role="status" v-if="notice && !circuits">{{notice}}</small>
      <span class="spacer"></span>
      <button v-if="matching.length && device.enabled" :disabled="busy || !!stale" @click="canLeave() && emit('detail',id,no||1)">{{no?'查看第 '+no+' 路':'设备详情'}}</button>
    </div>
  </template>
</div>
</template>
<style scoped>
.assets{min-width:0;overflow-wrap:anywhere}
.assets .header{padding:0}
.filters {margin:4px 0}
.assets input:not([type=checkbox]),.assets select{display:block;background:#091e33;border:1px solid #345879;color:#e4f2ff;border-radius:5px;padding:8px;width:100%;min-width:0}
.assets .filters select,.assets .filters input[type=search]{width:min(300px,100%)}
.assets .filters input[type=checkbox]{width:auto;vertical-align:middle;accent-color:#36baff}
.layout{display:grid;grid-template-columns:minmax(0,1.35fr) minmax(300px,1fr);gap:16px;align-items:start}
.rows{max-height:min(432px,52vh);overflow:auto;border:1px solid #284662;border-radius:7px}
.assets table{margin:0}
.assets td,.assets th{text-align:left;padding:9px 10px;white-space:normal;line-height:1.45}
.assets th{position:sticky;top:0;background:#19334d;z-index:1}
.assets td button{white-space:nowrap;padding:5px 9px}
.assets td small{display:block}
.assets i{color:#ffbe52;margin-left:4px}
.assets tbody tr{cursor:pointer}
.assets tbody tr:hover{background:#173759}
.assets tr.picked{background:#153f6a;box-shadow:inset 3px 0 #36baff}
.picked td button{background:#166db5;color:white}
.assets form{border:1px solid #29486b;background:#0d2138;border-radius:7px;padding:12px 15px}
.assets fieldset{border:none;min-width:0;display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px 14px;margin:10px 0 0;padding:0}
.assets fieldset label{color:#aec6de;font-size:.94em}
.assets fieldset input,.assets fieldset select{margin-top:4px}
.assets .wide{grid-column:1/-1}
.assets .loop-enabled{grid-column:2;grid-row:1}
.assets [role=status]{color:#43dfb7;margin-right:auto}
.target{display:flex;align-items:center;justify-content:space-between;gap:8px}
.assets form .bar{justify-content:flex-end;padding:14px 0 0}
.assets [role=alert]{margin:8px 0;line-height:1.8}
.assets [role=alert] button{margin-left:10px;color:#8ccaff}
@media(max-height:800px){
  .assets .filters{padding:6px 0;margin:3px 0}
  .assets fieldset{gap:5px 12px;margin-top:6px}
  .assets input:not([type=checkbox]),.assets select{padding:5px 8px}
  .assets form{padding:9px 12px}
  .assets form .bar{padding-top:10px}
  .assets td,.assets th{padding-block:7px}
  .rows{max-height:326px}
}
@media(max-width:970px){.layout{grid-template-columns:1fr}.rows{max-height:230px}}
</style>
