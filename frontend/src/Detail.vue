<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {ElMessage,ElDialog,ElInput,ElButton} from 'element-plus'
import {RecordTab,useStation} from './store'
import {levels,simulationDate,type Device,type Loop} from './station'
import {defineAsyncComponent} from 'vue'
const Trend=defineAsyncComponent(()=>import('./Trend.vue'))
import Parameters from './Parameters.vue'
const settingsOpen=ref(false)
const {device:d}=defineProps<{device:Device}>()
const s=useStation(),line=computed(()=>d.loops[s.loop-1]),off=computed(()=>d.status==='离线')
const fields={name:'回路名称',start:'起点',end:'终点',model:'型号',spec:'规格'}
const editing=ref(false),draft=ref<Partial<Loop>>({})
function edit(){
 draft.value=Object.fromEntries(Object.keys(fields).map(k=>[k,line.value[k as keyof Loop]]))
 editing.value=true
}
const loopTarget=computed(()=>d.name+' · 第'+s.loop+'路')
function cancelEdit(){
 if(editing.value)s.log('回路设置',loopTarget.value,'取消')
 editing.value=false
}
async function commit(){
 const number=s.loop
 const ok=await s.save('回路设置',loopTarget.value,station=>{
  const device=station.devices.find(item=>item.id===d.id)!
  Object.assign(device.loops[number-1],draft.value)
 })
 if(ok){editing.value=false;ElMessage.success('回路设置已保存')}
}
const labels=s.current?['I0','Ir','I150','I250','I350','I450']:['热释离子']
const values=computed(()=>s.current?[line.value.io,line.value.ir,...line.value.waves.slice(-4)]:[d.smoke])
const night=computed(()=>{
 const cfg=d.settings
 if(!cfg?.enableNight)return false
 const t=simulationDate(s.now).slice(11,16)
 return !cfg.enableDay||(cfg.day<cfg.night?t<cfg.day||t>=cfg.night:t>=cfg.night&&t<cfg.day)
})
const events=computed(()=>s.data.alarms.filter(a=>a.deviceId===d.id))
const rows=ref<(string|number)[][]>([])
const stamp=(date:number)=>simulationDate(new Date(date)).slice(11)
// 更换回路时重新生成该回路的模拟窗口，暂停采集时停止追加。
function reset(){
 rows.value=off.value?[]:Array.from({length:60},(_,i)=>[stamp(Date.now()-(59-i)*2000),...values.value.map((v,j)=>+(v*(1+.06*Math.sin((59-i)*(.4+j/20)))).toFixed(2))])
}
watch(()=>s.loop,reset,{immediate:true})
watch(()=>s.sample,n=>{if(!off.value&&n%2===0)rows.value=[...rows.value.slice(-59),[stamp(Date.now()),...values.value]]})
async function control(action:string){
 if(off.value){s.log(action,d.name+' · 离线','失败');return ElMessage.warning('模拟设备已离线')}
 if(!await s.confirmAction('确定模拟'+action+'吗？',action,d.name))return
 const ok=await s.save(action,d.name,station=>{
  const device=station.devices.find(item=>item.id===d.id)!
  if(action.includes('消音'))device.muted=!device.muted
  if(action==='复位'){for(const e of station.alarms)if(e.deviceId===device.id)e.active=false;device.status='正常';device.smoke=Math.min(30,device.smoke);device.muted=false}
 })
 if(!ok)return
 if(action==='复位')reset()
 ElMessage.success('模拟'+action+'完成')
}
</script>
<template>
<div class="dd-page"><header class="dd-head"><time>{{simulationDate(s.now)}}</time><b>{{d.name}}详情</b><div><button @click="s.home">返回首页</button><button @click="s.admin()">{{s.current?'参数设置':'后台管理'}}</button></div></header>
<div class="dd-body" :class="{'dd-rc':s.current}">
<div v-if="!s.current" class="dd-col" style="grid-template-rows:20fr 53fr 27fr">
<section class="dd-box"><div class="dd-metrics"><div><img src="../assets/water--bs1.png"><div>温度</div><strong>{{off?'--':d.temp.toFixed(1)+' ℃'}}</strong></div><div><img src="../assets/electr--bs1.png"><div>湿度</div><strong>{{off?'--':d.humidity.toFixed(1)+' %'}}</strong></div></div></section>
<section class="dd-box"><div class="dd-title">报警阈值 <small v-if="d.settings">{{night?'晚上':'白天'}}</small><button class="dd-btn" @click="s.guard('设备参数',d.name,()=>settingsOpen=true)">设备参数</button></div><div class="dd-range"><div v-for="i in [4,3,2,1,0]" :key="i"><span><i :style="{color:['cyan','yellow','orange','coral','red'][i]}"></i>{{levels[i]}}</span><strong>{{d.settings?.[night?'evening':'limits'][i]??s.data.thresholds[i]}}</strong>万颗/cc</div></div></section>
<section class="dd-box"><div class="dd-title">输出端口信息</div><div class="dd-ports"><div v-for="n in [1,3,2,4]" :key="n">管道{{n}}状态　<span class="dd-data">{{off?'--':d.settings?.ports[n-1]===false?'关':'开'}}</span></div></div></section>
</div>
<div class="dd-col" :style="{gridTemplateRows:s.current?'7fr 16fr 77fr':'20fr 80fr'}">
<template v-if="s.current">
<div class="dd-loop"><button v-for="n in 6" :key="n" :class="{active:n===s.loop}" @click="s.loop=n">{{n}}</button></div>
<div class="dd-meta"><div>回路名称　{{line.name||'回路 '+s.loop}}</div><div>起点　{{line.start||d.location}}</div><div>型号　{{line.model||'—'}}</div><div>终点　{{line.end||'回路 '+s.loop}}</div><div>规格　{{line.spec||'—'}}</div><button class="dd-btn" @click="s.guard('回路设置',loopTarget,edit)">回路设置</button></div>
</template>
<section v-else class="dd-box"><div class="dd-over"><div>设备总览<strong>{{off?'--':d.smoke}}</strong>万颗/cc</div><div>设备状态<b>{{off?'未知':d.status==='故障'?'故障':'正常'}}</b></div><div>报警状态<b :style="{color:d.status==='正常'?'#00e296':'#ff7785'}">{{off?'未知':d.status==='故障'?'—':d.status}}</b></div><div>通讯状态<b>{{off?'异常':'正常'}}</b></div><div>消音状态<b>{{d.muted?'开启':'关闭'}}</b></div></div></section>
<div :class="s.current?'dd-live':'chart-slot'">
<section v-if="s.current" class="dd-box"><div class="dd-title">实时数据</div><div class="dd-meter"><div v-for="(v,i) in values" :key="i"><label><b>I</b><sub>{{['0','R',150,250,350,450][i]}}</sub></label><span :style="{color:i<2&&line.status!=='正常'?'#ff7785':'var(--dd-good)'}">{{off?'--':v.toFixed(2)+' mA'}}</span></div></div><div class="loop-indicators"><strong>六回路状态</strong><div><button v-for="l in d.loops" :title="l.name||'第 '+l.no+' 路'" @click="s.loop=l.no" :class="{lit:l.no===s.loop}"><i :class="off?'lost':l.status==='正常'?'ok':l.status==='故障'?'bad':'warn'"></i>{{l.no}}</button></div><small>{{off?'离线':'本路 · '+line.status}}　功率因数 {{off?'—':line.pf.toFixed(2)}}</small><small>基波 {{off?'—':line.waves[0].toFixed(2)+' mA'}}</small></div></section>
<section class="dd-box"><div class="dd-title">{{s.current?'剩余电流检测曲线图':'热释离子曲线'}}<button class="dd-btn" @click="s.records=RecordTab.history">历史数据</button></div>
<Trend v-if="!off" :key="s.loop" :rows="rows" :labels="labels" :unit="s.current?'mA':'万颗/cc'"/><div v-else class="dd-blank">设备离线</div></section>
</div></div>
<div class="dd-col" :style="{gridTemplateRows:s.current?'36fr 56fr 8fr':'20fr 48fr 32fr'}">
<section v-if="s.current" class="dd-box"><div class="dd-title">终端设备信息</div><div class="dd-info">
<div class="dd-wide">设备名称　{{d.name}}</div><div class="dd-wide">安装位置　{{d.location}}</div>
<template v-for="(v,i) in d.voltage" :key="i"><div>{{'ABC'[i]}}相电压　<span class="dd-data">{{off?'--':v.toFixed(1)+' V'}}</span></div><div>{{['通讯状态','环境温度','环境湿度'][i]}}　{{off?'--':['正常',d.temp+' ℃',d.humidity+' %'][i]}}</div></template>
<div v-for="n in 2" :key="'out'+n">干接点输出{{n}}　<span class="dd-data">{{off?'--':d.outputs?.[n-1]?'开':'关'}}</span></div></div></section>
<section v-else class="dd-box"><div class="dd-actions" title="仅模拟操作，不发送设备指令"><button v-for="action in [d.muted?'取消消音':'消音','复位','自检']" :key="action" @click="s.guard(action,d.name,()=>control(action))">{{action}}</button></div></section>
<section class="dd-box"><div class="dd-title">报警信息<button @click="s.records=RecordTab.alarms">全部 ›</button></div><div class="dd-events"><article v-for="a in events" :key="a.time"><span class="dd-alert">{{a.type}}　{{a.text}}</span><div>{{a.time}}<span v-if="a.confirmed">已确认</span><button v-else @click="s.confirmAlarm(a)">确认</button></div></article><div v-if="!events.length" class="dd-blank">无报警</div></div></section>
<button v-if="s.current" class="dd-btn" @click="s.guard('设备参数',d.name,()=>settingsOpen=true)">设备设置</button>
<section v-else class="dd-box"><div class="dd-title">设备故障</div><div class="dd-blank">{{off?'极早期预警装置通讯异常':d.status==='故障'?'设备故障':'无故障'}}</div></section>
</div></div></div>
<ElDialog v-model="settingsOpen" class="device-settings" title="设备设置" draggable destroy-on-close :close-on-click-modal="false" :show-close="false" :width="s.current?'min(760px,94vw)':'min(1080px,94vw)'" align-center>
<div class="adm"><Parameters embedded @close="settingsOpen=false"/></div></ElDialog>
<ElDialog :model-value="editing" @update:model-value="cancelEdit" title="回路设置" width="440px"><label class="edit-row" v-for="(label,k) in fields" :key="k">{{label}}<ElInput v-model="draft[k]" maxlength="32" :name="k"/></label><template #footer><ElButton @click="cancelEdit">取消</ElButton><ElButton type="primary" @click="commit">确定</ElButton></template></ElDialog>
</template>
