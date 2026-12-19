<script setup lang="ts">
import {ref,reactive,computed} from 'vue'
import {ElMessage} from 'element-plus'
import {useStation} from './store'
import {simulationDate,type Alarm,type Device} from './station'
import Trend from './Trend.vue'
const props=defineProps<{embeddedTab?:number}>()
const embedded=props.embeddedTab!=null
const s=useStation(),tab=props.embeddedTab??s.records,current=s.current
const {devices,alarms}=s.data
const tabs=['历史数据查询','设备告警统计','设备统计','告警记录']
const stamp=(d:Date)=>simulationDate(d).slice(0,10)
const to=stamp(new Date()),from=stamp(new Date(Date.now()-6*86400000))
const defaults={device:String(s.device?.id??''),loop:s.loop,metric:'剩余电流',begin:from,end:to,ack:'',status:''}
const p=reactive({...defaults})
const title=ref(''),chart=ref(true),page=ref(0)
type Row={cells:(number|string)[],event?:Alarm,device?:Device}
const rows=ref<Row[]>([]),columns=ref<string[]>([])
const plot=computed(()=>rows.value.map(r=>r.cells))
function range(days:string){
 if(!days)return
 const start=new Date()
 start.setDate(start.getDate()-Number(days)+1)
 p.begin=stamp(start);p.end=to;query()
}
const summary=ref<number[]>([]),card=ref(0)
const hasAlarm=(d:Device)=>!['正常','离线','故障'].includes(d.status)
function query(){
 if(p.begin>p.end||!p.begin||!p.end||p.end>to){ElMessage.warning('请检查日期范围');return}
 page.value=0;chart.value=tab===0;rows.value=[];columns.value=[]
 if(!tab&&!p.device)return
 if(s.authenticated)s.log(tabs[tab],p.device?'设备 '+p.device:'全部设备')
 let heads:string[]=[],items:Row[]=[]
    const selection=devices.filter(d=>(!p.device||String(d.id)===p.device)&&(!p.status||d.status===p.status))
    const events=alarms.filter(a=>a.time.slice(0,10)>=p.begin&&a.time.slice(0,10)<=p.end&&(!p.ack||p.ack===(a.confirmed?'已确认':'未确认')))

    if(tab===0){
      const d=selection[0]
      if(!d)return
      const harmonic=p.metric==='谐波', l=d.loops?.[Number(p.loop)-1]
      title.value=current?p.metric+'历史数据曲线 第'+p.loop+'路':'热释离子值历史数据曲线'
      const values=current?(harmonic?l.waves:[l.io,l.ir,l.pf]):[d.smoke]
      const labels=current?(harmonic?['基波','I150','I250','I350','I450']:['总剩余电流','阻性剩余电流','功率因数']):['热释离子值']
      heads=['数据时间',...labels]
      // 固定时间和设备生成可复查的演示趋势，曲线和 CSV 使用同一份样本。
      const begin=new Date(p.begin+'T00:00:00').getTime()
      const end=Math.min(Date.now(),new Date(p.end+'T23:59:59').getTime())
      const count=Math.max(2,Math.min(240,1+Math.ceil((end-begin)/900000)))
      items=Array.from({length:count},(_,i)=>{
        const date=new Date(begin+(end-begin)*i/(count-1))
        const x=date.getTime()/2700000+Number(d.id)+Number(p.loop||0)
        const data=values.map((v,j)=>{
          const scale=1+.11*Math.sin(x*.1+j)+.05*Math.sin(x*.53-j)+.025*Math.cos(x*3)
          const y=Number(v)*scale
          return (current&&!harmonic&&j===2?Math.min(y,1):y).toFixed(2)
        })
        return {cells:[stamp(date)+' '+date.toTimeString().slice(0,8),...data]}
      })
    }else if(tab===1){
      // 回路总电流与阻性分量独立统计，电压告警不参与回路计数。
      const categories=current?['欠压','过压',...Array.from({length:6},(_,i)=>'第'+(i+1)+'路剩余电流告警'),...Array.from({length:6},(_,i)=>'第'+(i+1)+'路剩余电流分量告警')]:['示警','预警','巡警','火警1','火警2','故障']
      heads=['设备名称','通讯状态','安装位置',...categories.map(v=>v+'次数'),'其他次数','总次数']
      items=selection.map(d=>{
        const list=events.filter(a=>a.deviceId===d.id)
        const numbers=categories.map((t,i)=>list.filter(a=>{
          if(!current||i<2)return a.type===t
          return a.loop===(i-2)%6+1&&a.type===(i<8?'剩余电流告警':'阻性剩余电流告警')
        }).length)
        return {cells:[d.name,d.status==='离线'?'异常':'正常',d.location,...numbers,list.length-numbers.reduce((x,y)=>x+y,0),list.length]}
      })
    }else if(tab===2){
      const offline=selection.filter(d=>d.status==='离线').length
      summary.value=[selection.length,selection.length-offline,offline,selection.filter(hasAlarm).length]
      heads=['序号','设备名称','设备类型','安装位置','通讯状态','设备状态',...(current?['回路数']:['实时含量（万颗/cc）']),'温度（℃）','湿度（%）']
      items=selection.filter(d=>[true,d.status!=='离线',d.status==='离线',hasAlarm(d)][card.value]).map((d,i)=>({device:d,cells:[i+1,d.name,current?'剩余电流':'极早期',d.location,d.status==='离线'?'异常':'正常',d.status,current?d.loops.length:d.smoke,d.temp,d.humidity]}))
    }else{
      heads=['报警时间','设备名称',...(current?['回路']:[]),'类型','报警信息','是否已确认']
      items=events.map(a=>({a,d:selection.find(d=>d.id===a.deviceId)})).filter(o=>o.d)
        .sort((a,b)=>b.a.time.localeCompare(a.a.time))
        .map(({a,d})=>({event:a,cells:[a.time,d!.name,...(current?[a.loop]:[]),a.type,a.text,a.confirmed?'已确认':'未确认']}))
    }

 if(embedded&&tab===2){
   heads=['设备名称','通讯状态','故障状态']
   items=items.map(({device:d})=>({cells:[d!.name,d!.status==='离线'?'异常':'正常',d!.status==='故障'?'异常':'正常']}))
 }
 if(embedded&&tab===1&&!current){
   heads=['设备名称','通讯状态','实时含量','火警状态',...heads.slice(3,-2)]
   items=items.map(({cells},i)=>({cells:[...cells.slice(0,2),selection[i].smoke,selection[i].status,...cells.slice(3,-2)]}))
 }
 rows.value=items;columns.value=heads
}
function download(){
 const items=rows.value,heads=columns.value
    if(!items.length){ElMessage.info('暂无可导出的数据');return}
    const quote=(x:unknown)=>'"'+String(x??'').replace(/^[=+@-]/,"'$&").replace(/"/g,'""')+'"'
    const csv=[heads,...items.map(it=>it.cells)].map(r=>r.map(quote).join(',')).join('\r\n')
    const link=document.createElement('a')
    link.href=URL.createObjectURL(new Blob(['\uFEFF',csv],{type:'text/csv;charset=utf-8'}))
    link.download=tabs[tab]+'-模拟数据-'+to+'.csv'
    link.click();setTimeout(()=>URL.revokeObjectURL(link.href),1000)

}
query()
</script>
<template>
<section class="rec-wrap" :class="{overview:!embedded&&!s.device&&tab!==3,embedded,split:embedded&&tab===2}"><div class="rec-panel">
<h2 v-if="!embedded">数据管理<button class="rec-close" @click="s.records=-1">×</button></h2>
<nav v-if="!embedded"><button v-for="(name,i) in tabs.slice(0,s.device||tab===3?4:3)" :key="i" :class="{active:i===tab}" @click="s.records=i">{{name}}</button></nav>
<form v-if="!embedded||tab!==2" @submit.prevent="query">
<label v-if="embedded&&tab===1">设备类型<select><option>请选择设备类型</option><option>{{current?'剩余电流':'极早期'}}</option></select></label>
<label v-else>选择设备<select name="device" v-model="p.device" @change="query"><option value="">{{tab?'全部设备':'请选择设备'}}</option><option v-for="d in devices" :key="d.id" :value="String(d.id)">{{d.name}}</option></select></label>
<template v-if="!tab&&current"><select v-model="p.loop" @change="query"><option v-for="n in 6" :key="n" :value="n">第{{n}}路</option></select><select name="metric" v-model="p.metric" @change="query"><option>剩余电流</option><option>谐波</option></select></template>
<select v-if="tab===2" v-model="p.status" @change="query"><option value="">全部状态</option><option v-for="x in ['正常','预警','火警','故障','离线']" :key="x">{{x}}</option></select>
<select v-if="tab===3" v-model="p.ack" @change="query"><option value="">全部记录</option><option>已确认</option><option>未确认</option></select>
<template v-if="tab!==2"><select aria-label="快捷日期" @change="range(($event.target as HTMLSelectElement).value)"><option value="">快捷日期</option><option value="7">最近一周</option><option value="30">最近一个月</option><option value="90">最近三个月</option></select>数据时间<input type="date" v-model="p.begin" :max="to">至<input type="date" v-model="p.end" :max="to"></template>
<button>查询</button><button type="button" class="rec-reset" @click="card=0;Object.assign(p,defaults);query()">重置</button><button v-if="rows.length" class="rec-export" type="button" @click="download">导出 CSV</button>
</form>
<div v-if="tab===2" class="device-summary"><button v-for="(l,i) in ['设备总数','在线数量','通讯异常数量','存在告警数量']" :key="i" :class="{active:card===i}" @click="card=i;query()">{{l}} <b>{{summary[i]}}</b></button></div>
<div class="rec-body"><Trend v-if="chart&&rows.length" :rows="plot" :labels="columns.slice(1)" :title="title" :unit="current?'mA':'万颗/cc'"/>
<table v-else-if="columns.length" :class="{statistics:tab===1}"><thead><tr><th v-for="h in columns" :key="h">{{h}}</th><th v-if="tab>=2&&!embedded">操作</th></tr></thead>
<tbody><tr v-for="(r,i) in rows.slice(page*10,page*10+10)" :key="i"><td v-for="(v,j) in r.cells" :key="j">{{v}}</td>
<td v-if="r.event"><button :disabled="r.event.confirmed" @click="r.event.confirmed=true;s.save();query()">确认</button></td><td v-if="r.device"><button @click="s.detail(r.device)">详情</button></td></tr></tbody></table>
</div>
<footer v-if="rows.length"><span>共 {{rows.length}} 条</span><button v-if="!tab" @click="chart=!chart">{{chart?'数据明细':'返回曲线'}}</button>
<template v-if="!chart"><button :disabled="!page" @click="page--">上一页</button>{{page+1}} / {{Math.ceil(rows.length/10)}}<button :disabled="(page+1)*10>=rows.length" @click="page++">下一页</button></template></footer>
</div></section>
</template>

