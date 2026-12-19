<script setup lang="ts">
import {computed,ref,watch,nextTick,shallowRef} from 'vue'
import {ElMessage,ElMessageBox} from 'element-plus'
import {useStation} from './store'
import {defaults,levels} from './station'
import {detailTabs,currentTabs,smokeTabs,type ParameterTab,validateCurrent,validateSmoke} from './validation'
const s=useStation()
const props=defineProps<{embedded?:boolean}>()
defineEmits<{close:[]}>()
const switches={enableDay:'白天使能',enableNight:'晚上使能',silent:'静音',adapt:'适应环境',assist:'场景辅助系统',detect:'气流检测',sound:'设备声音'}
const factory=['手动校准','校准系数清零','恢复二级默认参数','恢复所有默认参数','系统清零','装置重启','告警参数恢复默认']
const lastAction=ref('')
const id=ref(s.device?.id??s.data.devices[0]?.id)
const device=computed(()=>s.data.devices.find(d=>d.id===id.value))
const tabs:readonly ParameterTab[]=s.current?(props.embedded?detailTabs:currentTabs):smokeTabs
const group=shallowRef<ParameterTab>(tabs[0])
const form=ref(defaults(s.now))
function read(){
 // 旧版没有 IR 和夜间延时。按回路合并，不覆盖用户已经保存的值。
 const cfg=device.value?.settings
 const fresh=defaults(s.now)
 if(!cfg){form.value=fresh;return}
 const saved=JSON.parse(JSON.stringify(cfg))
 form.value={...fresh,...saved,
  channels:fresh.channels.map((row,i)=>({...row,...saved.channels?.[i]})),
  phases:fresh.phases.map((row,i)=>({...row,...saved.phases?.[i]})),
  general:fresh.general.map((row,i)=>({...row,...saved.general?.[i]}))}
 for(const key of ['limits','evening','delays','nightDelays'] as const){
  const values=saved[key]??(key==='nightDelays'?saved.delays:undefined)
  form.value[key]=fresh[key].map((v,i)=>values?.[i]===undefined?v:values[i])
 }
}
watch(id,()=>{read();lastAction.value=''}, {immediate:true})
async function simulate(action:string){
 const target=device.value?.name??''
 if(!s.allowed(action,target))return
 try{
  await ElMessageBox.prompt('模拟操作：'+action+'。请输入演示密码','密码验证',{
   inputType:'password',inputValidator:v=>v==='demo'||'演示密码错误',confirmButtonText:'确认',cancelButtonText:'取消'})
 }catch(e){if(e==='cancel'||e==='close'){s.log(action,target,'取消');return}throw e}
 const fresh=defaults(s.now)
 if(action==='恢复所有默认参数')form.value=fresh
 if(action==='告警参数恢复默认')Object.assign(form.value,{limits:fresh.limits,evening:fresh.evening,delays:fresh.delays,nightDelays:fresh.nightDelays})
 s.log(action,target+' · 仅模拟')
 lastAction.value=action+' · 已模拟指令，未连接设备'
}
async function saveParameters(){
 const d=device.value
 if(!d)return
 const error=s.current?validateCurrent(form.value):validateSmoke(form.value)
 if(error){
  const label=error.tab.label+' · '+error.message
  if(!tabs.includes(error.tab))return ElMessage.warning('请前往后台「设备参数设置」修正'+label)
  group.value=error.tab
  ElMessage.warning(label)
  await nextTick()
  document.querySelector<HTMLInputElement>('#params [name="'+error.field+'"]')?.focus()
  return
 }
 const action='设备参数保存'
 if(!await s.confirmAction('确定将参数下发到模拟设备「'+d.name+'」？',action,d.name))return
 if(await s.save(action,d.name,station=>{
  station.devices.find(item=>item.id===d.id)!.settings=form.value
 }))ElMessage.success('模拟参数已保存')
}
async function confirmDeviceAlarms(){
 const d=device.value
 if(!d)return
 const action='整机告警确认',target=d.name+' (#'+d.id+')'
 if(!await s.confirmAction('仅确认「'+target+'」的全部模拟告警？',action,target))return
 if(await s.save(action,target,station=>{
  for(const alarm of station.alarms)if(alarm.deviceId===d.id)alarm.confirmed=true
 }))ElMessage.success('模拟告警已确认')
}
</script>
<template>
<section class="extra parameters">
<div class="bar"><h2>设备参数设置</h2><strong v-if="embedded">{{device?.name}}</strong><select v-else v-model="id"><option v-for="d in s.data.devices" :key="d.id" :value="d.id">{{d.name}}</option></select>
<small>模拟设备 · 参数仅本地保存</small><button class="push" @click="read">读取</button><button v-if="s.current" class="red" @click="confirmDeviceAlarms">告警清除</button><button class="gold" form="params">设置</button><button v-if="embedded" class="neutral" @click="$emit('close')">关闭</button></div>
<form v-if="device" id="params" novalidate @submit.prevent="saveParameters">
<div class="operations"><button type="button" v-for="tab in tabs" :key="tab.label" :class="{neutral:tab!==group}" @click="group=tab">{{tab.label}}</button></div>
<template v-if="s.current">
<table v-if="group.kind==='channel'">
 <thead><tr><th>回路名称</th><th>{{group.metric}}阈值（mA）</th><th>时间（秒）</th></tr></thead>
 <tbody><tr v-for="(channel,i) in form.channels" :key="i">
  <td>{{device.loops[i].name||channel.name}}</td>
  <td v-for="field in group.fields" :key="field">
   <input type="number" required min="0" :name="field+i" v-model.number="channel[field]">
  </td>
 </tr></tbody>
</table>
<div v-else-if="group.kind==='phase'" class="fields">
 <template v-for="(phase,i) in form.phases" :key="phase.name">
  <label v-for="(field,j) in group.fields" :key="field">
   <span>{{j===0?phase.name+'相'+group.metric+'（V）':'时间（秒）'}}</span>
   <input type="number" min="0" required :name="field+i" v-model.number="phase[field]">
  </label>
 </template>
</div>
<div class="fields" v-else-if="group.kind==='environment'"><label><span>温度上限（℃）</span><input type="number" required name="temperature" v-model.number="form.temperature"></label><label><span>湿度上限（%）</span><input type="number" min="0" max="100" required name="humidity" v-model.number="form.humidity"></label></div>
<div v-else-if="group.kind==='info'" class="fields">
<label v-for="(value,k) in {MODBUS通讯地址:device.address,通讯波特率:form.baud,装置DI数量:4,装置DO数量:4,系统错误字:'0x0000',程序CRC版本:'模拟版'}" :key="k"><span>{{k}}</span>{{value}}</label></div>
<div v-else-if="group.kind==='settings'" class="fields"><label>485串口1波特率设置<select name="baud" v-model="form.baud"><option v-for="b in [4800,9600,19200,38400]" :key="b" :value="b">{{b}}</option></select></label><label>485串口1校验方式设置<select name="parity" v-model="form.parity"><option>无校验</option><option>奇校验</option><option>偶校验</option></select></label><label>液晶轮显间隔（秒）<input name="rotation" v-model.number="form.rotation" type="number" min="1" max="999" required></label></div>
<table v-else-if="group.kind==='alarms'"><thead><tr><th>判定项目</th><th>阈值</th><th>延时（秒）</th></tr></thead><tbody><tr v-for="(g,i) in form.general" :key="g.name"><td>{{g.name}}（{{g.unit}}）</td><td><input type="number" min="0" max="999" required :name="'value'+i" v-model.number="g.value"></td><td><input type="number" min="0" max="999" required :name="'delay'+i" v-model.number="g.delay"></td></tr></tbody></table>
<div class="fields" v-else-if="group.kind==='clock'"><label><span>设备时间</span><input type="datetime-local" required step="1" name="clock" v-model="form.clock"></label></div>
</template>
<template v-else>
<div v-if="group.kind==='info'" class="fields"><label v-for="(v,k) in {产品型号:'模拟设备',出厂日期:'—',程序CRC版本:'—',型号名称:'吸气式感烟火灾探测器',通讯地址:device.address,通讯波特率:form.baud,温度:device.temp+' ℃',湿度:device.humidity+' %',电压:'24 V',设备版本:'模拟版',安装位置:device.location}" :key="k"><span>{{k}}</span>{{v}}</label></div>
<div v-if="group.kind==='settings'" class="fields">
<label v-for="(_,i) in form.ports" :key="i"><span>管道 {{i+1}} 开关</span><input type="checkbox" v-model="form.ports[i]"></label>
<label v-for="(name,key) in switches" :key="key"><span>{{name}}</span><input type="checkbox" v-model="form[key]"></label>
<label><span>应用场景设定</span><select v-model="form.scene"><option v-for="x in ['洁净环境','普通环境','复杂环境','严苛环境']" :key="x">{{x}}</option></select></label>
<label><span>气流级别</span><select name="flow" v-model="form.flow"><option v-for="(x,i) in ['极灵敏','灵敏','普通']" :key="i" :value="i+1">{{x}}</option></select></label>
<label><span>采样能力</span><input type="number" min="20" max="100" required name="capacity" v-model.number="form.capacity"></label>
<label><span>当前时间</span><input type="datetime-local" step="1" name="clock" v-model="form.clock" required></label>
<label><span>白天时间</span><input type="time" required name="day" v-model="form.day"></label><label><span>晚上时间</span><input type="time" required name="night" v-model="form.night"></label></div>
<table v-if="group.kind==='alarms'"><thead><tr><th>报警级别</th><th>白天阈值（万颗/cc）</th><th>晚上阈值（万颗/cc）</th><th>白天延时（秒）</th><th>晚上延时（秒）</th></tr></thead>
<tbody><tr v-for="i in [4,3,2,1,0]" :key="i"><td>{{levels[i]}}</td><td v-for="(a,j) in [form.limits,form.evening,form.delays,form.nightDelays]" :key="j"><input type="number" required min="0" :name="'alarm'+j+'-'+i" v-model.number="a[i]"></td></tr></tbody></table>
<div v-if="group.kind==='factory'" class="fields"><label v-for="action in factory" :key="action">{{action}}<button type="button" class="neutral push" @click="simulate(action)">模拟操作</button></label><small>仅模拟指令。恢复全部或告警默认值后点击设置保存。</small><small>{{lastAction}}</small></div>
</template></form><p v-else>请先添加设备</p>
</section></template>
