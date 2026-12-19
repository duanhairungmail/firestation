<script setup lang="ts">
import {computed,ref} from 'vue'
import {ElMessage,ElMessageBox} from 'element-plus'
import {useStation} from './store'
import {simulationDate} from './station'
import Records from './Records.vue'

const props=defineProps<{adminPage?:'history'|'alarmStats'|'deviceStats'|'power'|'audit'}>()
const s=useStation()
const embedded=s.role==='admin'&&!!props.adminPage
const audit=s.role==='audit'||(embedded&&props.adminPage==='audit')
const tabs=audit?['日志查询']:['历史数据查询','设备告警统计','设备统计',...(!s.current?['电源管理']:[])]
const menu=ref(false),tab=ref(0),page=ref(0),size=ref(10)
const keyword=ref(''),start=ref(''),end=ref('')
const filters=ref({q:'',from:'',to:''})
const supply=ref('直流电源'),alarm=ref(false)
const today=simulationDate(new Date()).slice(0,10)
const week=simulationDate(new Date(Date.now()-6*86400000)).slice(0,10)
const headings=computed(()=>audit?['操作时间','操作员','操作内容','操作数据','结果']:alarm.value?
 ['报警时间','报警信息','是否已确认']:['数据时间','电压 (V)','电流 (A)','有功功率 (kW)','组合有功总 (kWh)','组合有功尖','组合有功峰','组合有功平','组合有功谷'])
const powerRows=ref<string[][]>([])
const records=computed(()=>{
 if(!audit)return powerRows.value
 const {q,from,to}=filters.value
 return s.logs.filter(l=>(!from||l.time.slice(0,10)>=from)&&(!to||l.time.slice(0,10)<=to)&&l.action.includes(q))
  .map(l=>[l.time,l.actor,l.action,l.data,l.result])
})
const maxPage=computed(()=>Math.max(1,Math.ceil(records.value.length/size.value)))
const resetKey=()=> 'demo:power-reset:'+s.mode+':'+supply.value
function query(showAlarm=false){
 if(start.value&&end.value&&start.value>end.value)return ElMessage.warning('开始日期不能晚于结束日期')
 page.value=0
 if(audit){
  s.log('日志查询')
  filters.value={q:keyword.value.trim(),from:start.value,to:end.value}
  return
 }
 if(!start.value||!end.value||end.value>today)return ElMessage.warning('请选择有效日期')
 const days=Math.round((Date.parse(end.value)-Date.parse(start.value))/86400000)+1
 if(days>366)return ElMessage.warning('演示最多查询 366 天')
 alarm.value=showAlarm
 s.log(showAlarm?'告警查询':'数据查询',supply.value)
 const date=simulationDate(new Date(Date.now()-86400000)).slice(0,10)
 if(showAlarm){
  powerRows.value=date>=start.value&&date<=end.value?[[date+' 08:12:00',supply.value+'电压异常（模拟）',localStorage.getItem(resetKey())===date?'已确认':'未确认']]:[]
  return
 }
 // 以日期为种子，切换电源或重复查询时保持模拟读数稳定。
 powerRows.value=Array.from({length:days},(_,i)=>{
  const time=Date.parse(end.value)-i*86400000
  const v=(supply.value==='直流电源'?24.2:220)+Math.sin(time/86400000)*.2
  const a=1+time/86400000%4/10,total=1280-(Date.parse(today)-time)/86400000*2.1
  return [new Date(time).toISOString().slice(0,10)+' 08:00:00',v.toFixed(2),a.toFixed(2),(v*a/1000).toFixed(3),total.toFixed(2),...[.1,.3,.4,.2].map(n=>(n*total).toFixed(2))]
 })
}
function clear(){
 keyword.value='';start.value=audit?'':week;end.value=audit?'':today;query()
}
function go(i:number){
 tab.value=i;menu.value=false
 if(audit||i===3)clear()
}
async function reset(){
 try{await ElMessageBox.confirm('确认复位当前电源的模拟告警？','提示',{confirmButtonText:'确定',cancelButtonText:'取消'})}
 catch(e){if(e==='cancel'||e==='close')return;throw e}
 localStorage.setItem(resetKey(),simulationDate(new Date(Date.now()-86400000)).slice(0,10))
 s.log('告警复位',supply.value);query(true)
}
// 管理员复用角色页面，日志保留实际登录身份。
const pageIndex={history:0,alarmStats:1,deviceStats:2,power:3,audit:0}
go(embedded&&props.adminPage?pageIndex[props.adminPage]:0)
</script>
<template>
<div class="role-screen" :class="{'admin-report':embedded}">
<header v-if="!embedded"><button data-op="menu" aria-label="菜单" @click="menu=!menu">☰</button><strong>{{s.title}}</strong>
<small>{{audit?'审计员':'操作员'}} · 模拟数据</small>
<button data-op="home" title="退出并返回首页" @click="s.logout">⌂</button><button title="退出登录" @click="s.logout">×</button></header>
<aside v-if="menu"><b>▤　数据管理　⌃</b><button v-for="(name,i) in tabs" :key="name" :class="{active:tab===i}" @click="go(i)">{{name}}</button></aside>
<main @click="menu=false">
<Records v-if="!audit&&tab<3" :key="tab" :embedded-tab="tab"/>
<section v-else class="rec-wrap embedded"><div class="rec-panel">
<form @submit.prevent="query()">
<div v-if="!audit" class="sources"><label v-for="name in ['直流电源','交流电源']" :key="name"><input type="radio" v-model="supply" :value="name" @change="query(alarm)">{{name}}</label></div>
<label v-if="audit">操作<input v-model="keyword" placeholder="操作内容"></label>
{{audit?'日志时间':'数据时间'}}<input type="date" v-model="start" :max="today">至<input type="date" v-model="end" :max="today">
<button>{{audit?'查询':'数据查询'}}</button><button v-if="audit" type="button" class="rec-reset" @click="clear">重置</button>
<template v-else><button type="button" class="alarm-query" @click="query(true)">告警查询</button><button type="button" class="alarm-reset" @click="reset">告警复位</button></template></form>
<div class="rec-body"><table :class="{audit}"><thead><tr><th v-for="h in headings" :key="h">{{h}}</th></tr></thead>
<tbody><tr v-for="(r,i) in records.slice(page*size,page*size+size)" :key="i"><td v-for="(v,j) in r" :key="j">{{v}}</td></tr></tbody></table><p v-if="!records.length">暂无数据</p></div>
<footer>共 {{records.length}} 条<select v-model="size" @change="page=0"><option v-for="n in [10,20,50,100]" :key="n" :value="n">{{n}} 条/页</option></select>
<button :disabled="!page" @click="page--">上一页</button>{{page+1}} / {{maxPage}}<button :disabled="page+1>=maxPage" @click="page++">下一页</button></footer>
</div></section>
</main></div>
</template>
