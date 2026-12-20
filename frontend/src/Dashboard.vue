<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {ElDialog,ElMessage} from 'element-plus'
import {RecordTab,useStation} from './store'
import {levels,simulationDate,type Device,type Alarm} from './station'
import Brand from './Brand.vue'
import Substation from './Substation.vue'

const s=useStation()
const q=ref(''),filter=ref('全部状态'),count=ref(8),interval=ref(30)
const focus=ref<Alarm>(),active=ref(''),showMap=ref(false),plan=ref(0)
const tab=ref<'cards'|'table'>('cards')
const pad=(n:number)=>String(n).padStart(2,'0')
const tone=(state:string)=>state==='正常'?'green':state==='离线'?'gray':state==='预警'||state==='示警'?'gold':'red'
const id=(d:Device)=>(s.current?'C-':'S-')+pad(d.id)
const time=computed(()=>simulationDate(s.now))
const stamp=ref(Date.now())
watch(()=>s.sample,n=>{if(n%2===0)stamp.value=s.now.getTime()})
const clock=computed(()=>simulationDate(new Date(stamp.value)).slice(11))
const pending=computed(()=>s.data.alarms.filter(e=>!e.confirmed).length)
const summary=computed(()=>[
 {icon:'server',color:'blue',title:'监测设备',n:s.data.devices.length,unit:'台'},
 {icon:'online',color:'green',title:'在线设备',n:s.data.devices.filter(d=>d.status!=='离线').length,unit:'/ '+s.data.devices.length+' 台'},
 {icon:'warning',color:'red',title:'活动事件',n:s.data.alarms.filter(e=>e.active).length,unit:'条'},
 {icon:'bell',color:'gold',title:'待确认事件',n:pending.value,unit:'条'}])
// 回路固定绑定设备 ID 和机内号。连续显示编号只用于检索，不参与关联。
const rows=computed(()=>s.data.devices.flatMap((d,index)=>(s.current?d.loops:[undefined]).map(loop=>{
 const no=loop?.no??1,off=d.status==='离线',state=off?'离线':loop?.status??d.status
 return {d,loop,no,key:d.id+'-'+no,index:index*6+no,off,state,color:tone(state),
  label:d.name+(loop?' · '+no+' 路':''),v:loop?.io??d.smoke}
})))
type Row=typeof rows.value[number]
const filtered=computed(()=>rows.value.filter(r=>{
 const haystack=[r.d.name,r.d.location,id(r.d),r.loop?.name,s.current?pad(r.index):''].join(' ').toLowerCase()
 return (filter.value==='全部状态'||r.state===filter.value)&&haystack.includes(q.value.toLowerCase())
}))
const per=computed(()=>s.current?36:count.value)
const pages=computed(()=>Math.max(1,Math.ceil(filtered.value.length/per.value)))
const visible=computed(()=>filtered.value.slice(s.page*per.value,(s.page+1)*per.value))
watch([q,filter,count],()=>{s.page=0})
watch(pages,n=>s.page=Math.min(s.page,n-1))
const groups=computed(()=>s.data.devices.map(d=>({d,items:visible.value.filter(r=>r.d.id===d.id)})).filter(g=>g.items.length))
const chosen=computed(()=>visible.value.find(r=>r.key===active.value)??visible.value.find(r=>r.state==='预警')??visible.value[0])
const show=(r:Row)=>{active.value=r.key;s.detail(r.d,r.no)}
function clear(){q.value='';filter.value='全部状态';s.page=0}
function switchModule(i:number){if(Boolean(i)!==s.current)s.switchMode();else clear()}
function alerts(pending=false,active=false){
 s.reportDevice=undefined;s.onlyPending=pending;s.onlyActive=active;s.records=RecordTab.alarms
}
function stats(i:number){
 if(i>=2)return alerts(i===3,i===2)
 s.adminEntry(()=>{s.reportDevice=undefined;s.records=RecordTab.deviceStats;s.statsCard=i})
}
function history(){
 const r=chosen.value
 if(!r)return
 s.adminEntry(()=>{s.reportDevice=r.d.id;s.loop=r.no;s.records=RecordTab.history})
}
function openEvent(){
 const e=focus.value,d=s.data.devices.find(d=>d.id===e?.deviceId)
 if(!e||!d)return ElMessage.info('设备已移除，事件记录仍可查阅')
 focus.value=undefined;s.detail(d,s.current?e.loop:1)
}
function confirmEvent(){
 const e=focus.value
 focus.value=undefined
 if(e)s.confirmAlarm(e)
}
const plans=computed(()=>s.data.images??[])
const map=computed(()=>plans.value[plan.value]??plans.value[0])
const marked=computed(()=>s.data.devices.filter(d=>d.mark&&d.mark.plan===map.value?.id))
function locate(d:Device){showMap.value=false;s.detail(d)}
async function full(){
 try{if(document.fullscreenElement)await document.exitFullscreen();else await document.documentElement.requestFullscreen()}
 catch{ElMessage.info('请使用 F11 切换全屏')}
}
// 页面曲线取模拟时间窗，末点与当前读数一致。离线区间不生成有效数值。
function series(r:Row,minutes:number,n=61){
 return Array.from({length:n},(_,i)=>{
  const delta=(n-1-i)*minutes/(n-1),x=stamp.value/60000,seed=r.d.id*7+r.no
  const f=(t:number)=>Math.sin(t*.8+seed)+.52*Math.sin(t*3+seed*2)+.3*Math.sin(t*6+seed)
  const scale=r.state==='预警'?1-.68*Math.min(1,Math.max(0,(delta-5)/10)):1
  return {t:stamp.value-delta*60000,v:+Math.max(0,r.v*scale*(1+.042*(f(x-delta)-f(x)))).toFixed(s.current?2:0)}
 })
}
const limit=computed(()=>chosen.value?(s.current?chosen.value.d.settings?.channels?.[chosen.value.no-1]?.limit??300:s.data.thresholds[1]):null)
const eventTitle=(e:Alarm)=>(e.deviceName??'设备 '+e.deviceId)+(s.current?' · '+e.loop+' 路':'')
</script>
<template>
<div class="lt">
<header><Brand/>
<nav>
<button class="on" @click="clear();tab='cards'"><ico n="grid"/>实时监测</button>
<button id="alarm-nav" @click="alerts()"><ico n="bell"/>告警中心<sup v-if="pending">{{pending}}</sup></button>
<button id="data-nav" @click="history" :disabled="!chosen"><ico n="chart"/>历史报表</button>
<button id="device-nav" @click="s.admin('devices')"><ico n="server"/>设备管理</button>
<button id="admin-nav" @click="s.admin()"><ico n="settings"/>系统管理</button>
</nav>
<div class="headright"><span class="demo">模拟演示</span><time>{{time.slice(11)}}</time>
<button v-if="s.authenticated" @click="s.logout">退出登录</button><button v-else @click="s.admin()">登录</button>
<button class="icon" @click="full" title="切换全屏" aria-label="切换全屏"><ico n="full"/></button></div></header>
<main>
<section class="summary"><Substation/>
<div class="site"><strong :title="s.data.site?.name">{{s.data.site?.name||'云湖 110 kV 变电站'}}</strong>
<div><i class="dot" :class="s.data.paused?'gold':'green'"></i>{{s.data.paused?'模拟采集暂停':'模拟采集运行中'}} · {{time.slice(0,10)}}</div></div>
<button v-for="(m,i) in summary" class="stat" @click="stats(i)"><span :class="'badge '+m.color"><ico :n="m.icon"/></span><div><small>{{m.title}}</small><b :class="m.color">{{m.n}}</b> <small>{{m.unit}}</small></div></button>
</section>
<div class="work"><section class="matrix">
<div class="tools"><div class="seg"><button :id="!!i!==s.current?'switch-mode':undefined" v-for="(t,i) in ['极早期','剩余电流']" :class="{active:s.current===!!i}" @click="switchModule(i)"><ico :n="i?'bolt':'wind'"/>{{t}}</button></div>
<button class="link" @click="plan=0;showMap=true"><ico n="pin"/>平面图</button>
<div class="fill"></div>
<select v-if="!s.current" aria-label="每页台数" v-model.number="count"><option v-for="n in [2,4,8,16]" :value="n">{{n}} 台/页</option></select>
<select v-model="filter" aria-label="状态筛选"><option v-for="v in ['全部状态','正常',...levels,'故障','离线']">{{v}}</option></select>
<label class="search"><ico n="search"/><input type="search" aria-label="搜索设备" v-model.trim="q" :placeholder="s.current?'设备 / 回路号':'名称或编号'"></label>
<button class="secondary" @click="tab=tab==='cards'?'table':'cards'">{{tab==='cards'?'列表':'卡片'}}</button></div>
<div v-if="!visible.length" class="empty box">{{s.data.devices.length?'没有匹配的设备或回路':'本站暂无设备'}}　<button class="link" @click="s.data.devices.length?clear():s.admin('devices')">{{s.data.devices.length?'清除筛选':'新增设备'}}</button></div>
<div v-else-if="tab==='table'" class="box ledger"><table><thead><tr><th>编号</th><th>设备 / 回路</th><th>位置</th><th>通信</th><th>状态</th><th>{{s.current?'总泄漏电流 (mA)':'热释离子 (万颗/cc)'}}</th><th>操作</th></tr></thead>
<tbody><tr v-for="r in visible" :class="{picked:r===chosen}" @click="active=r.key"><td>{{s.current?pad(r.index):id(r.d)}}</td><td>{{r.label}}</td><td>{{r.d.location}}</td><td>{{r.off?'离线':'在线'}}</td><td :class="r.color">{{r.state}}</td><td>{{r.off?'—':r.v}}</td><td><button class="link" @click="show(r)">详情</button></td></tr></tbody></table></div>
<div v-else-if="!s.current" class="smokes" :class="'size'+count">
<article v-for="r in visible" :key="r.key" class="sensor" :class="[r.color,{selected:chosen===r}]" tabindex="0" @keydown.enter.self="show(r)" @click="active=r.key" @dblclick="show(r)">
<div class="row"><strong :title="r.d.name">{{r.d.name}}</strong><div class="fill"></div><span class="state"><i class="dot"></i>{{r.state}}</span></div>
<div class="code">{{id(r.d)}}　·　{{r.d.location}}</div>
<div class="readout"><div><small>热释离子数</small><div><b>{{r.off?'—':r.v}}</b> <small>万颗/cc</small></div></div>
<spark v-if="!r.off" :values="series(r,30,34).map(p=>p.v)"/><span class="lost" v-else><ico n="offline"/>离线</span></div>
<div class="env"><span><ico n="temp"/>{{r.off?'—':r.d.temp}} °C</span><span><ico n="water"/>{{r.off?'—':r.d.humidity}} %</span><span><ico n="bolt"/>{{r.off?'—':'24'}} V</span></div>
<div class="foot"><small>{{r.off?'通信中断':'采集于 '+clock}}</small><button class="link" @click.stop="show(r)">详情 <ico n="right"/></button></div>
</article></div>
<div v-else class="cgroups">
<section class="bank box" v-for="g in groups" :key="g.d.id">
<button class="bankname" @click="show(g.items[0])"><b :title="g.d.name">{{g.d.name}}</b><small>{{id(g.d)}} · mA</small></button>
<div class="loops"><button v-for="r in g.items" :key="r.key" class="circuit" :class="[r.color,{selected:chosen===r}]" :title="r.label+' · '+(r.loop?.name||r.d.location)" @click="active=r.key" @dblclick="show(r)" @keydown.enter.prevent="show(r)">
<span>{{pad(r.index)}}</span><b>{{r.off?'—':r.v.toFixed(1)}}</b><span class="status"><i class="dot"></i>{{r.state}}</span></button></div>
</section></div>
<div class="refrow">
<template v-if="!s.current">五级参考值 <span v-for="(t,i) in levels" class="ref" :class="'level'+i">{{t}} {{s.data.thresholds[i]}}</span><div class="fill"></div><button class="link" @click="s.admin('power')">交流 {{(220+Math.sin(s.sample/8)*.2).toFixed(1)}} V · 正常　直流 24.2 V · 正常 <ico n="right"/></button></template>
<template v-else>共 {{s.data.devices.length}} 台 · {{rows.length}} 路　单击查看趋势，双击进入回路详情</template>
<div class="fill" v-if="pages>1"></div><template v-if="pages>1"><button :disabled="!s.page" @click="s.page--">上一页</button>{{s.page+1}} / {{pages}}<button :disabled="s.page+1===pages" @click="s.page++">下一页</button></template>
</div>
</section>
<aside>
<section class="box live"><div class="row"><h2>实时趋势</h2><div class="fill"></div><button v-if="chosen" class="link" @click="history">查历史 <ico n="right"/></button></div>
<template v-if="chosen"><div class="row charttitle"><b :title="chosen.label">{{chosen.label}}</b><div class="fill"></div><select v-model.number="interval" aria-label="趋势时段"><option v-for="m in [15,30,60]" :value="m">近 {{m}} 分钟</option></select></div>
<div class="muted">{{s.current?'总泄漏电流（mA）':'热释离子数（万颗/cc）'}}</div>
<plot v-if="!chosen.off" :points="series(chosen,interval)" :tone="chosen.color" :limit="limit"/><div class="plot empty" v-else>设备离线，暂无实时曲线</div>
<div class="row chartfoot"><span>当前值 <b :class="chosen.color">{{chosen.off?'—':chosen.v}}</b> {{s.current?'mA':'万颗/cc'}}</span><div class="fill"></div><button class="link" @click="show(chosen)">设备详情 <ico n="right"/></button></div></template>
<p v-else>没有匹配的设备</p>
</section>
<section class="box alarms"><div class="row"><h2>最新事件</h2><div class="fill"></div><button class="link" @click="alerts()">全部事件 <ico n="right"/></button></div>
<button v-for="e in s.data.alarms.slice(0,3)" class="event" @click="focus=e"><span class="badge" :class="!e.active?'green':e.type==='预警'?'gold':'red'"><ico :n="e.type==='通讯异常'?'offline':'warning'"/></span><div><b>{{eventTitle(e)}}</b><small>{{e.text}}</small></div><div class="fill"></div><div class="right"><time>{{e.time.slice(11)}}</time><small :class="e.confirmed?'green':'gold'">{{e.confirmed?'已确认':'待确认'}}</small></div></button>
<p v-if="!s.data.alarms.length">暂无事件</p>
</section></aside></div>
<footer><span>消防监测站　/　{{s.title}}　·　当前模块统计</span><span>本地模拟数据　·　未连接现场设备</span></footer>
</main>
</div>
<ElDialog :model-value="!!focus" @update:model-value="focus=undefined" title="事件详情" width="480px" align-center>
<div v-if="focus" class="eventdetail"><h3>{{eventTitle(focus)}}</h3><p>{{focus.text}}　·　{{focus.location}}</p><p>{{focus.time}}　{{focus.active?'活动中':'已恢复'}}　{{focus.confirmed?'已确认':'待确认'}}</p>
<button @click="openEvent">查看设备</button><button v-if="!focus.confirmed" @click="confirmEvent">模拟确认</button></div>
</ElDialog>
<ElDialog v-model="showMap" title="站点平面图" width="min(920px,92vw)" align-center>
<div class="maptools"><select v-if="map" v-model.number="plan"><option v-for="(img,i) in plans" :value="i">{{img.name}}</option></select><span v-else>尚未上传平面图，可在站点信息中添加。</span><button @click="showMap=false;s.admin('site')">站点信息</button><button @click="showMap=false;s.admin('devices')">设备定位</button></div>
<div v-if="map" class="mapcanvas"><img :src="map.url" alt="平面图"><button v-for="d in marked" :class="tone(d.status)" :style="{left:d.mark!.x+'%',top:d.mark!.y+'%'}" :title="d.name" @click="locate(d)">{{id(d)}}</button></div>
<div class="maptools"><button v-for="d in marked" @click="locate(d)">{{d.name}}</button></div>
</ElDialog>
</template>
