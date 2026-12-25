<script setup lang="ts">
import {computed, onUnmounted, ref, watch} from 'vue'
import {labels as deviceLabels, message, request, RequestError, time, type Station, type Module} from './api'
import {downloadCsv} from './csv'
import {binding, gatewayCode, busCode, details, inventory, kinds, lineFor, tasks, type Inventory, type Item, type Kind} from './network'
import NetworkEdit from './NetworkEdit.vue'
import Records from './Records.vue'

const props=defineProps<{kind:Kind,station:Station,module:Module,initialId?:string}>()
const emit=defineEmits<{changed:[],detail:[string],ledger:[],navigate:[Kind],maintain:['loops'|'locations'|'map',string]}>()
const kind=props.kind
const locked=computed(()=>!props.station.simulation && props.station.pollingEnabled)
const isMeter=props.module==='current'
const title={gateways:'MQTT 网关',buses:'通信线路',devices:deviceLabels[props.module]+'设备'}[kind]
const storage:Record<string,string>={NOT_PAUSED:'未暂停',PAUSED:'存储暂停',TRIAL:'试采中'}
const data=ref<Inventory>()
const selected=ref('')
const editing=ref(false)
const editor=ref<InstanceType<typeof NetworkEdit>>()
const latest=ref<Inventory>()
const restore=ref<object>()
const search=ref('')
const bus=ref('')
const state=ref('')
const page=ref(1)
const size=ref(6)
const busy=ref(false)
const error=ref('')
const notice=ref('')
const history=ref(false)
const controller=new AbortController()
type Uplink={receivedAt:number,messages:number,bytes:number,result:string}
const uplinks=ref<Record<string,Uplink>>({})
const checks:Record<string,string>={
  VALID:'读响应帧格式正常',EXCEPTION:'设备异常响应',RETAINED:'保留消息，已丢弃',LENGTH:'长度异常',
  SHORT_FRAME:'帧不完整',ODD_BYTE_COUNT:'数据长度为奇数',BAD_CRC:'CRC 错误',ADDRESS:'地址异常',FUNCTION:'非 03/04 响应'
}
async function checkUplinks() {
  busy.value=true
  clear()
  try {
    uplinks.value=await request<Record<string,Uplink>>('network/uplinks',controller.signal)
  } catch(e) { error.value=message(e) }
  finally { busy.value=false }
}
function describeUplink(topic:string) {
  const u=uplinks.value[topic]
  return u ? '累计 '+u.messages+' 条，最近 '+time(u.receivedAt)+' · '+u.bytes+' 字节 · '+(checks[u.result]||u.result)
    : '尚无记录。请点「核对上行」，静默设备停采时可能没有响应。'
}
const now=()=>performance.now()
onUnmounted(()=>controller.abort())
const items=computed<Item[]>(()=>{
  if(!data.value) return []
  if(kind!=='devices') return data.value[kind]
  return data.value.devices.filter(d=>d.module===props.module).sort((a,b)=>a.sort-b.sort || a.code.localeCompare(b.code))
})
const current=computed(()=>items.value.find(row=>row.id===selected.value))
const filtered=computed(()=>items.value.filter(row=>{
  if ('busId' in row && ((bus.value && row.busId!==bus.value) || (state.value && String(row.enabled)!==state.value))) return false
  const extra='busId' in row?[row.location,row.siteAddress,row.manufacturer,row.model,gatewayCode(data.value!,lineFor(data.value!,row.busId)?.gatewayId),
    ...row.loops.flatMap(l=>[l.alias,l.location])]:[]
  return [row.code,row.name,binding(data.value!,row),...extra].join(' ').toLowerCase().includes(search.value.trim().toLowerCase())
}))
const pages=computed(()=>Math.max(1,Math.ceil(filtered.value.length/size.value)))
const visible=computed(()=>filtered.value.slice((page.value-1)*size.value,page.value*size.value))
const stale=computed(()=>data.value && Math.max(props.station.networkRevision,latest.value?.revision??0)>data.value.revision)
const remote=computed(()=>latest.value?.[kind].find(item=>item.id===selected.value &&
  (!('createdRevision' in item) || (current.value && 'createdRevision' in current.value &&
    current.value.createdRevision===item.createdRevision))))
const labels:Record<string,string>={code:'编号',name:'名称',key:'网关标识',gatewayId:'网关',port:'串口号',timeoutMs:'超时',
  guardMs:'隔离时间',busId:'通信线路',slave:'从站地址',enabled:'采集状态',sort:'排序号',...details}
function display(value:unknown) { return typeof value==='boolean'?(value?'启用':'停用'):String(value??'')||'—' }
const differences=computed(()=>{
  if(!current.value || !remote.value) return []
  const previous:Record<string,unknown>={...current.value}
  return Object.entries(remote.value).filter(([key,value])=>labels[key] && previous[key]!==value)
    .map(([key,value])=>labels[key]+' · 原值 '+display(previous[key])+'，最新值 '+display(value))
})
async function compare() {
  try {
    const result=await inventory(props.station.stationId,controller.signal)
    if(data.value && result.stationId===data.value.stationId && result.revision>data.value.revision &&
        result.revision>(latest.value?.revision??0)) latest.value=result
  } catch(e) { error.value=message(e) }
}
watch(()=>props.station.networkRevision,()=>{ if(stale.value && editing.value) compare() })
function resume() {
  if(!latest.value || (current.value && !remote.value)) return
  restore.value=editor.value?.changes()
  data.value=latest.value
  latest.value=undefined
  clear()
}
const missing=computed(()=>kind==='devices'&&!data.value?.buses.length?'buses':kind==='buses'&&!data.value?.gateways.length?'gateways':undefined)
function clear() { error.value=notice.value='' }
function reset() { search.value=bus.value=state.value='';page.value=1 }
watch([search,bus,state,size],()=>{page.value=1;selected.value=''}, {flush:'sync'})
watch(page,()=>{selected.value=''}, {flush:'sync'})
function canLeave() {
  return !busy.value && (!editor.value?.dirty || window.confirm('尚有未保存的修改，确定放弃草稿吗？'))
}
defineExpose({canLeave})
function edit(id='') {
  clear()
  restore.value=undefined
  selected.value=id
  editing.value=true
}
function cancel() { editing.value=false;clear() }
async function load() {
  if(!canLeave()) return
  busy.value=true
  clear()
  try {
    const result=await inventory(props.station.stationId,controller.signal)
    const id=data.value?selected.value:props.initialId
    data.value=result
    uplinks.value={}
    latest.value=undefined
    editing.value=false
    selected.value=''
    history.value=false
    reset()
    const index=items.value.findIndex(item=>item.id===id)
    if(id && index>=0) { page.value=Math.floor(index/size.value)+1;selected.value=id }
  } catch(e) { error.value=message(e) }
  finally { busy.value=false }
}
async function save(fields:object,remove=false) {
  if(!data.value||busy.value||stale.value) return
  const row=current.value
  const method=remove?'DELETE':row?'PUT':'POST'
  const {stationId,revision}=data.value
  busy.value=true
  clear()
  try {
    const next=await inventory(stationId,controller.signal,{path:kind+(row?'/'+row.id:''),method,revision,fields})
    data.value=next
    uplinks.value={}
    latest.value=undefined
    editing.value=false
    const code='code' in fields?String(fields.code):row?.code
    const id=row?.id ?? next[kind].find(item=>item.code===code)?.id ?? ''
    reset()
    const index=items.value.findIndex(item=>item.id===id)
    page.value=Math.max(1,Math.floor(index/size.value)+1)
    selected.value=index<0?'':id
    notice.value=code+(remove?(index<0?' 已删除':' 已停用，历史已保留'):' 已保存')
    emit('changed')
  } catch(e) {
    error.value=message(e)
    if(e instanceof RequestError && e.status===409) await compare()
  }
  finally { busy.value=false }
}
function remove() {
  const row=current.value
  if(!row) return
  const question='history' in row && row.history?'该设备已有历史，将停用并保留档案和历史记录。':'未被引用的档案将删除，有历史的设备将停用。'
  if(window.confirm('确认删除 '+row.name+'（'+row.code+'）？'+question)) save({},true)
}
function exportList() {
  const rows=filtered.value.flatMap(row=>'busId' in row?[[row.code,row.name,gatewayCode(data.value!,lineFor(data.value!,row.busId)?.gatewayId),
    busCode(data.value,row.busId),row.slave,row.enabled?'启用':'停用',row.profile,row.location,row.manufacturer,row.model,row.owner,row.phone,row.siteAddress,row.remarks,row.sort]]:[])
  downloadCsv(title+'清单.csv',[['编号','名称','网关','线路','从站','状态','协议','位置','厂家','型号','负责人','电话','地址','备注','排序号'],...rows])
}
async function copy(topic:string) {
  clear()
  try { await navigator.clipboard.writeText(topic);notice.value='已复制 '+topic }
  catch { error.value='复制失败，请选中主题手动复制' }
}
load()
</script>

<template>
<div class="network">
  <div v-if="error || stale" class="bar" role="alert">
    {{error || '其他窗口已更新配置，请核对改动。'}}
    <button :disabled="busy" @click="load">重新读取</button>
    <template v-if="editing && latest && latest.revision>=station.networkRevision && stale">
      <span>版本 {{latest.revision}} {{current?.code}}</span>
      <span v-if="current && !remote">原档案已删除或重建，请重新读取。</span>
      <button v-else :disabled="busy" @click="resume">保留修改并继续编辑</button>
      <div v-for="diff in differences" :key="diff" class="diff">{{diff}}</div>
    </template>
  </div>
  <p v-if="!data && busy">正在读取通信档案…</p>
  <template v-if="data">
    <p v-if="!station.simulation" class="blue">{{locked?'正在只读采集。修改网关、线路或设备计划前，请切回建档模式。':'建档模式只订阅上行主题，不轮询。请核对串口、型号、固件、点表与隔离时间。'}}</p>
    <NetworkEdit :simulation="station.simulation" v-if="editing && !locked" ref="editor" :key="data.revision" :restore="restore" :kind="kind" :module="module" :data="data" :original="current" :busy="busy" :stale="!!stale"
      @save="save" @cancel="cancel" @clear="clear"/>
    <template v-else-if="history && current">
      <div class="bar"><button @click="history=false">返回档案</button><h3>{{current.name}} · {{current.code}}</h3></div>
      <Records :key="current.id" :device="current.id" :server-offset="station.serverTime-now()"
        :target="{block:isMeter?'C72':'S01',point:{metric:isMeter?'totalLeakage':'smokeline',scopeNo:isMeter?1:0}}"/>
    </template>
    <template v-else>
      <div class="bar heading"><h3>{{title}}</h3><small>配置版本 {{data.revision}}</small>
        <span class="spacer"></span>
        <button v-if="kind==='devices'" :disabled="busy" @click="emit('ledger')">查看设备台账</button>
        <button v-if="kind==='gateways'" @click="emit('navigate','buses')">管理线路</button>
        <button v-if="kind==='gateways' && !station.simulation" :disabled="busy" @click="checkUplinks">核对上行</button>
        <button v-if="kind==='buses'" @click="emit('navigate','gateways')">查看网关</button>
        <button @click="load" :disabled="busy">刷新</button>
        <button class="active" v-if="!missing && !locked" @click="edit()" :disabled="busy || !!stale">新增{{kinds[kind]}}</button>
        <button v-else-if="missing && !locked" class="active" @click="emit('navigate',missing)">先添加{{kinds[missing]}}</button>
      </div>
      <div class="bar filters">
        <input type="search" aria-label="查询档案" placeholder="搜索名称、编号或通信信息" v-model="search">
        <template v-if="kind==='devices'">
          <select aria-label="筛选线路" v-model="bus"><option value="">全部线路</option>
            <option v-for="b in data.buses" :key="b.id" :value="b.id">{{b.code}} · {{b.name}}</option></select>
          <select v-model="state" aria-label="筛选状态"><option value="">全部状态</option><option value="true">启用</option><option value="false">停用</option></select>
        </template>
        <button @click="reset">重置</button><span class="spacer"></span>
        <button v-if="kind==='devices'" @click="exportList" :disabled="!filtered.length">导出 CSV</button>
      </div>
      <div v-if="notice" class="FRESH" role="status">{{notice}}</div>
      <div class="net-scroll">
        <table><thead><tr><th>{{kinds[kind]}}名称 / 编号</th>
          <template v-if="kind==='gateways'"><th>网关标识</th><th>MQTT 主题</th><th>线路</th></template>
          <template v-else-if="kind==='buses'"><th>网关 / 串口</th><th>超时 / 隔离</th><th>任务 / 存储</th><th>设备数</th></template>
          <template v-else><th>网关 / 线路</th><th>从站</th><th>安装位置</th><th>采集状态</th></template>
        </tr></thead>
        <tbody><tr v-for="row in visible" :key="row.id" :data-object="row.id" :class="{picked:selected===row.id}" @click="selected=row.id;clear()">
          <td><label><input type="radio" name="selected" :value="row.id" v-model="selected">{{row.name}}</label><small>{{row.code}}</small></td>
          <template v-if="'key' in row">
            <td>{{row.key}}</td>
            <td><div v-for="(topic,dir) in {上行:row.up,下行:row.down}" :key="dir" class="topic">{{dir}} <code>{{topic}}</code>
              <button class="link" @click.stop="copy(topic)">复制</button></div></td>
            <td>{{data.buses.filter(b=>b.gatewayId===row.id).map(b=>b.code+' / 串口 '+b.port).join('、')||'未绑定'}}</td>
          </template>
          <template v-else-if="'gatewayId' in row">
            <td>{{gatewayCode(data,row.gatewayId)}} / {{row.port}}</td><td>{{row.timeoutMs}} / {{row.guardMs}} ms</td>
            <td>{{tasks[station.lines[row.id]?.task] || '等待更新'}}<small>{{storage[station.lines[row.id]?.storage]}}</small></td>
            <td>{{data.devices.filter(d=>d.busId===row.id).length}}</td>
          </template>
          <template v-else>
            <td>{{gatewayCode(data,lineFor(data,row.busId)?.gatewayId)}} / {{busCode(data,row.busId)}}</td><td>{{row.slave}}</td><td>{{row.location || '未定位'}}<small v-if="isMeter">{{row.loops.filter(l=>l.enabled).length}} / 6 路启用</small></td>
            <td :class="row.enabled?'blue':'warning'">{{row.enabled?'启用':'停用'}}<small v-if="row.activeAlarm" class="hot">活动告警</small></td>
          </template>
        </tr>
        <tr v-if="!visible.length"><td class="empty" :colspan="kind==='gateways'?4:5">{{items.length?'没有符合条件的记录':'尚未添加'+kinds[kind]}}</td></tr>
        </tbody></table>
      </div>
      <div class="bar">
        <button v-if="!locked" @click="edit(selected)" :disabled="busy || !current || !!stale">修改</button>
        <button v-if="!locked" class="hot" @click="remove" :disabled="busy || !current || !!stale || ('history' in current && current.history && !current.enabled)">删除</button>
        <template v-if="current && 'busId' in current">
          <button v-if="current.enabled" :disabled="busy || !!stale" @click="emit('detail',current.id)">设备详情</button>
          <button v-if="isMeter" :disabled="busy || !!stale" @click="emit('maintain','loops',current.id)">六回路管理</button>
          <button :disabled="busy || !!stale" @click="emit('maintain','locations',current.id)">安装位置</button>
          <button :disabled="busy || !!stale" @click="emit('maintain','map',current.id)">设备定位</button>
          <button :disabled="busy || !!stale" @click="history=true">历史数据</button>
        </template>
        <span class="spacer"></span><small>共 {{filtered.length}} 条</small>
        <select v-model.number="size" aria-label="每页档案数"><option v-for="n in [6,10,20,50]" :key="n" :value="n">{{n}} 条/页</option></select>
        <button :disabled="page===1" @click="page--">上一页</button>{{page}} / {{pages}}<button :disabled="page>=pages" @click="page++">下一页</button>
      </div>
      <div v-if="current" class="net-detail">
        <strong>{{current.name}}</strong>　{{binding(data,current)}}
        <template v-if="'busId' in current">
          <dl><template v-for="(label,key) in details" :key="key"><dt>{{label}}</dt><dd>{{current[key]||'—'}}</dd></template></dl>
        </template>
        <div v-else-if="'gatewayId' in current">最近进度　{{time(station.lines[current.id]?.progressAt??null)}} (UTC+8)</div>
        <div v-else-if="station.simulation">模拟网关向上行主题发布数据，订阅下行主题接收采集请求。</div>
        <div v-else>{{station.brokerState==='SUBSCRIBED'?'站端已订阅线路':'站端未订阅'}} · {{describeUplink(current.up)}}
          <small>仅检查消息边界和校验码。设备在线状态以当前采集请求的有效回包为准。</small>
        </div>
      </div>
      <small v-else>选择一条记录查看详情或修改。{{kind==='gateways'?'每组上下行主题对应一条可独立识别的线路。':''}}</small>
    </template>
  </template>
</div>
</template>
<style scoped>
.network{min-width:0;overflow-wrap:anywhere}
.network .heading{padding-top:0}
.network .filters{padding-top:4px;margin-bottom:6px}
.network :deep(input:not([type=radio])),.network select{background:#0a1c30;border:1px solid #345879;border-radius:5px;padding:8px 10px;color:#e1f0ff;min-width:0;max-width:100%}
.network .filters input{width:235px}
.network .filters select{max-width:170px}
.network .net-scroll{overflow:auto}
.network th,.network td{text-align:left;padding:10px 12px}
.network td{white-space:normal;max-width:260px;line-height:1.5}
.network td small{display:block}
.network td:first-child small{padding-left:23px}
.network label,.network tr[data-object]{cursor:pointer}
.network tr[data-object]:hover{background:#173759}
.network tr.picked{background:#153f6a;box-shadow:inset 3px 0 #36baff}
.network td label{display:flex;align-items:center}
.network td input[type=radio]{width:14px;height:14px;flex:none;accent-color:#269df2;margin:0 9px 0 0}
.network .diff{flex-basis:100%;white-space:normal}
.network [role=alert]{flex-wrap:wrap}
.network .topic{color:#8eb2d5;display:flex;align-items:center;gap:8px;white-space:nowrap}
.network .topic code{color:#ddedff;white-space:normal;user-select:text;flex:1}
.network .topic button{border:none;background:none;color:#61bcff;padding:3px}
.network .net-detail{padding:12px 16px;background:#0d2036;border:1px solid #274462;border-radius:7px;line-height:1.8;color:#c2d8ec}
.network .net-detail dl{grid-template-columns:auto 1fr auto 1fr;gap:4px 12px;margin:6px 0 0}
</style>
