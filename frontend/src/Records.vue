<script setup lang="ts">
import {ref,reactive,computed,defineAsyncComponent} from 'vue'
import {ElMessage} from 'element-plus'
import {RecordTab,useStation} from './store'
import {levels,makeDevice,simulationDate,type Alarm,type Device} from './station'
const Trend=defineAsyncComponent(()=>import('./Trend.vue'))
const props=defineProps<{embeddedTab?:number}>()
const embedded=props.embeddedTab!=null
const s=useStation(),tab=props.embeddedTab??s.records,current=s.current
const devices=computed(()=>s.data.devices)
const tabs=['历史数据查询','设备告警统计','设备统计','告警记录']
const stamp=(d:Date)=>simulationDate(d).slice(0,10)
const to=stamp(new Date()),from=stamp(new Date(Date.now()-6*86400000))
// 首页的设备选择只预填历史页，告警快捷筛选不应改变统计结果。
const initialDevice=embedded?undefined:(s.device?.id??(tab===RecordTab.history?s.reportDevice:undefined))
const defaults={device:String(initialDevice??''),loop:initialDevice?s.loop:1,metric:current?'剩余电流':'热释离子数',hours:0,begin:from,end:to,ack:tab===RecordTab.alarms&&s.onlyPending?'未确认':'',status:'',active:tab===RecordTab.alarms&&s.onlyActive?'活动中':''}
const p=reactive({...defaults})
// 导出保留上次查询的设备、回路与单位，便于在表格中追溯来源。
let exportPrefix:string[]=[],exportHeaders:string[]=[]
const title=ref(''),chart=ref(true),page=ref(0)
type Row={cells:(number|string)[],event?:Alarm,device?:Device}
const rows=ref<Row[]>([]),columns=ref<string[]>([])
const plot=computed(()=>rows.value.map(r=>r.cells))
function range(days:string){
 if(!days)return
 p.hours=0
 const start=new Date()
 start.setDate(start.getDate()-Number(days)+1)
 p.begin=stamp(start);p.end=to;query()
}
const summary=ref<number[]>([]),card=ref(tab===RecordTab.deviceStats?s.statsCard:0)
s.statsCard=0
type Report={columns:string[];rows:Row[];title?:string;summary?:number[]}
const communication=(d:Device)=>d.status==='离线'?'异常':'正常'
const confirmed=(a:Alarm)=>a.confirmed?'已确认':'未确认'
const cards=[
 {label:'设备总数',matches:()=>true},
 {label:'在线数量',matches:(d:Device)=>d.status!=='离线'},
 {label:'通讯异常数量',matches:(d:Device)=>d.status==='离线'},
 {label:'存在告警数量',matches:(d:Device)=>!['正常','离线','故障'].includes(d.status)}
]

function historySeries(device:Device,loop:number,harmonic:boolean){
 if(!current){
  const value:Record<string,number>={'热释离子数':device.smoke,'温度':device.temp,'湿度':device.humidity,'电压':24}
  return {labels:[p.metric],values:[value[p.metric]]}
 }
 if(p.metric==='环境温湿度')return {labels:['温度 (℃)','湿度 (%)'],values:[device.temp,device.humidity]}
 const line=device.loops[loop-1]
 if(harmonic)return {labels:['基波','I150','I250','I350','I450'],values:line.waves}
 return {labels:['总剩余电流','阻性剩余电流','功率因数'],values:[line.io,line.ir,line.pf]}
}

function buildHistoryRows(device:Device):Report{
 // 取固定模拟基准，极早期读数与上一次的回路选择无关。
 const loop=current?Number(p.loop):0
 const harmonic=current&&p.metric==='谐波'
 const {labels,values}=historySeries(makeDevice(device.id,s.mode),loop,harmonic)
 const end=p.hours?Date.now():Math.min(Date.now(),new Date(p.end+'T23:59:59').getTime())
 const begin=p.hours?end-p.hours*3600000:new Date(p.begin+'T00:00:00').getTime()
 const count=p.hours?61:Math.max(2,Math.min(240,1+Math.ceil((end-begin)/900000)))
 const rows=Array.from({length:count},(_,i)=>{
  const date=new Date(begin+(end-begin)*i/(count-1))
  const x=Math.floor(date.getTime()/1000)/2700+device.id*7+loop+(harmonic?0.5:0)
  const readings=values.map((value,j)=>{
   const scale=1+.11*Math.sin(x*.1+j)+.05*Math.sin(x*.53-j)+.025*Math.cos(x*3)
   const reading=value*scale
   return (current&&!harmonic&&j===2?Math.min(reading,1):reading).toFixed(2)
  })
  return {cells:[simulationDate(date),...readings]}
 })
 return {title:current?p.metric+'历史数据曲线 第'+loop+'路':p.metric+'历史数据曲线',
  columns:['数据时间',...labels],rows}
}

function filteredEvents(){
 return s.data.alarms.filter(event=>{
  const date=event.time.slice(0,10)
  return date>=p.begin&&date<=p.end&&(!p.ack||p.ack===confirmed(event))&&(!p.active||p.active===(event.active?'活动中':'已恢复'))
 })
}

// 各列同时定义显示名称和匹配条件，电压告警按整机统计。
function alarmCategories(){
 const byType=(type:string)=>({label:type,matches:(a:Alarm)=>a.type===type})
 if(!current)return [...levels,'故障'].map(byType)
 const byLoop=(type:string,label=type)=>Array.from({length:6},(_,i)=>({
  label:'第'+(i+1)+'路'+label,
  matches:(a:Alarm)=>a.loop===i+1&&a.type===type
 }))
 return [byType('欠压'),byType('过压'),...byLoop('剩余电流告警'),
  ...byLoop('阻性剩余电流告警','剩余电流分量告警')]
}

function buildAlarmStats(selection:Device[],events:Alarm[]):Report{
 const categories=alarmCategories()
 const counts=categories.map(category=>category.label+'次数')
 const compact=embedded&&!current
 const columns=compact?['设备名称','通讯状态','实时含量','火警状态',...counts]
  :['设备名称','通讯状态','安装位置',...counts,'其他次数','总次数']
 const rows=selection.map(d=>{
  const alarms=events.filter(event=>event.deviceId===d.id)
  const numbers=categories.map(category=>alarms.filter(category.matches).length)
  const identity=[d.name,communication(d)]
  if(compact)return {cells:[...identity,d.smoke,d.status,...numbers]}
  const other=alarms.length-numbers.reduce((sum,n)=>sum+n,0)
  return {cells:[...identity,d.location,...numbers,other,alarms.length]}
 })
 return {columns,rows}
}

function buildDeviceStats(selection:Device[]):Report{
 const summary=cards.map(item=>selection.filter(item.matches).length)
 const visible=selection.filter(cards[card.value].matches)
 if(embedded)return {
  summary,columns:['设备名称','通讯状态','故障状态'],
  rows:visible.map(d=>({cells:[d.name,communication(d),d.status==='故障'?'异常':'正常']}))
 }
 const columns=['序号','设备名称','设备类型','安装位置','通讯状态','设备状态',
  current?'回路数':'实时含量（万颗/cc）','温度（℃）','湿度（%）']
 const rows=visible.map((d,i)=>({device:d,cells:[i+1,d.name,current?'剩余电流':'极早期',d.location,
  communication(d),d.status,current?d.loops.length:d.smoke,d.temp,d.humidity]}))
 return {summary,columns,rows}
}

function buildAlarmRecords(events:Alarm[]):Report{
 const columns=['报警时间','设备名称','安装位置',...(current?['回路']:[]),'类型','报警信息','活动状态','是否已确认']
 // 已删除设备的历史事件也参与查询，保留原事件供单条确认。
 const rows=events.filter(a=>!p.device||String(a.deviceId)===p.device)
  .sort((a,b)=>b.time.localeCompare(a.time))
  .map(a=>({event:a,cells:[a.time,a.deviceName||'设备 #'+a.deviceId,a.location||'—',
   ...(current?[a.loop]:[]),a.type,a.text,a.active?'活动中':'已恢复',confirmed(a)]}))
 return {columns,rows}
}

const unit=computed(()=>current?(p.metric==='环境温湿度'?'℃ / %':'mA'):({'温度':'℃','湿度':'%','电压':'V'} as Record<string,string>)[p.metric]||'万颗/cc')
function query(){
 if(!p.hours&&(!p.begin||!p.end||p.begin>p.end||p.end>to)){
  ElMessage.warning('请检查日期范围')
  return
 }
 page.value=0
 chart.value=tab===RecordTab.history
 rows.value=[]
 columns.value=[]
 if(tab===RecordTab.history&&!p.device)return
 if(s.authenticated)s.log(tabs[tab],p.device?'设备 '+p.device:'全部设备')

 const selection=devices.value.filter(d=>(!p.device||String(d.id)===p.device)&&(!p.status||d.status===p.status))
 let result:Report
 switch(tab){
  case RecordTab.history:
   if(!selection.length)return
   result=buildHistoryRows(selection[0])
   exportPrefix=[selection[0].name,...(current?['第'+p.loop+'路']:[])]
   exportHeaders=['设备名称',...(current?['回路']:[]),...result.columns.map((label,i)=>
     !i||label==='功率因数'||label.includes('(')?label:label+' ('+unit.value+')')]

   break
  case RecordTab.alarmStats: result=buildAlarmStats(selection,filteredEvents());break
  case RecordTab.deviceStats: result=buildDeviceStats(selection);break
  case RecordTab.alarms: result=buildAlarmRecords(filteredEvents());break
  default:return
 }
 title.value=result.title??''
 summary.value=result.summary??[]
 rows.value=result.rows
 columns.value=result.columns
}

function openTab(i:number){
 if(i===RecordTab.alarms||s.role==='admin'||s.role==='oper'){s.records=i;return}
 s.adminEntry(()=>{s.records=i})
}
function download(){
 const items=rows.value,heads=columns.value
 if(!items.length){ElMessage.info('暂无可导出的数据');return}
 const quote=(x:unknown)=>'"'+String(x??'').replace(/^[=+@-]/,"'$&").replace(/"/g,'""')+'"'
 const history=tab===RecordTab.history
 const csv=[history?exportHeaders:heads,...items.map(it=>history?[...exportPrefix,...it.cells]:it.cells)].map(r=>r.map(quote).join(',')).join('\r\n')
 const link=document.createElement('a')
 link.href=URL.createObjectURL(new Blob(['\uFEFF',csv],{type:'text/csv;charset=utf-8'}))
 link.download=tabs[tab]+'-模拟数据-'+to+'.csv'
 link.click();setTimeout(()=>URL.revokeObjectURL(link.href),1000)
}
query()
</script>
<template>
<section class="rec-wrap" :class="{overview:!embedded&&!s.device&&tab!==RecordTab.alarms,embedded,split:embedded&&tab===RecordTab.deviceStats}"><div class="rec-panel">
<h2 v-if="!embedded">数据管理<button class="rec-close" @click="s.records=RecordTab.closed">×</button></h2>
<nav v-if="!embedded"><button v-for="(name,i) in (s.device||tab===RecordTab.alarms?tabs:tabs.slice(0,RecordTab.alarms))" :key="i" :class="{active:i===tab}" @click="openTab(i)">{{name}}</button></nav>
<form v-if="!embedded||tab!==RecordTab.deviceStats" @submit.prevent="query">
<label v-if="embedded&&tab===RecordTab.alarmStats">设备类型<select><option>请选择设备类型</option><option>{{current?'剩余电流':'极早期'}}</option></select></label>
<label v-else>选择设备<select name="device" v-model="p.device" @change="query"><option value="">{{tab!==RecordTab.history?'全部设备':'请选择设备'}}</option><option v-for="d in devices" :key="d.id" :value="String(d.id)">{{d.name}}</option></select></label>
<template v-if="tab===RecordTab.history">
<select v-model.number="p.hours" aria-label="时段" @change="query"><option :value="0">按日期</option><option v-for="n in [1,6,12,24]" :value="n">近 {{n}} 小时</option></select>
<select v-if="!current" v-model="p.metric" name="metric" @change="query"><option v-for="n in ['热释离子数','温度','湿度','电压']">{{n}}</option></select>
</template>
<template v-if="tab===RecordTab.history&&current"><select v-model="p.loop" @change="query"><option v-for="n in 6" :key="n" :value="n">第{{n}}路</option></select><select name="metric" v-model="p.metric" @change="query"><option>剩余电流</option><option>谐波</option><option>环境温湿度</option></select></template>
<select v-if="tab===RecordTab.deviceStats" v-model="p.status" @change="query"><option value="">全部状态</option><option v-for="x in ['正常','预警','火警','故障','离线']" :key="x">{{x}}</option></select>
<select v-if="tab===RecordTab.alarms" v-model="p.ack" @change="query"><option value="">全部记录</option><option>已确认</option><option>未确认</option></select>
<select v-if="tab===RecordTab.alarms" v-model="p.active" @change="query"><option value="">全部状态</option><option>活动中</option><option>已恢复</option></select>
<template v-if="tab!==RecordTab.deviceStats&&!p.hours"><select aria-label="快捷日期" @change="range(($event.target as HTMLSelectElement).value)"><option value="">快捷日期</option><option value="7">最近一周</option><option value="30">最近一个月</option><option value="90">最近三个月</option></select>数据时间<input type="date" v-model="p.begin" :max="to">至<input type="date" v-model="p.end" :max="to"></template>
<button>查询</button><button type="button" class="rec-reset" @click="card=0;Object.assign(p,defaults,{active:'',ack:''});query()">重置</button><button v-if="rows.length" class="rec-export" type="button" @click="download">导出 CSV</button>
</form>
<div v-if="tab===RecordTab.deviceStats" class="device-summary"><button v-for="(item,i) in cards" :key="i" :class="{active:card===i}" @click="card=i;query()">{{item.label}} <b>{{summary[i]}}</b></button></div>
<div class="rec-body"><Trend v-if="chart&&rows.length" :rows="plot" :labels="columns.slice(1)" :title="title" :unit="unit"/>
<table v-else-if="columns.length" :class="{statistics:tab===RecordTab.alarmStats}"><thead><tr><th v-for="h in columns" :key="h">{{h}}</th><th v-if="!embedded&&(tab===RecordTab.deviceStats||tab===RecordTab.alarms)">操作</th></tr></thead>
<tbody><tr v-for="(r,i) in rows.slice(page*10,page*10+10)" :key="i"><td v-for="(v,j) in r.cells" :key="j">{{v}}</td>
<td v-if="r.event"><button :disabled="r.event.confirmed" @click="s.confirmAlarm(r.event,query)">确认</button></td><td v-if="r.device"><button @click="s.detail(r.device)">详情</button></td></tr></tbody></table>
<p v-if="!rows.length" class="blank">{{tab===0&&!p.device?"请先选择设备":"该条件下暂无记录"}}</p>
</div>
<footer v-if="rows.length"><span>共 {{rows.length}} 条</span><button v-if="tab===RecordTab.history" @click="chart=!chart">{{chart?'数据明细':'返回曲线'}}</button>
<template v-if="!chart"><button :disabled="!page" @click="page--">上一页</button>{{page+1}} / {{Math.ceil(rows.length/10)}}<button :disabled="(page+1)*10>=rows.length" @click="page++">下一页</button></template></footer>
</div></section>
</template>
