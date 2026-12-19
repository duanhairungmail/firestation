<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {ElMessage,ElMessageBox} from 'element-plus'
import {useStation} from './store'
import {defaults,levels} from './station'
const s=useStation()
const props=defineProps<{embedded?:boolean}>()
defineEmits<{close:[]}>()
const switches={enableDay:'白天使能',enableNight:'晚上使能',silent:'静音',adapt:'适应环境',assist:'场景辅助系统',detect:'气流检测',sound:'设备声音'}
const factory=['手动校准','校准系数清零','恢复二级默认参数','恢复所有默认参数','系统清零','装置重启','告警参数恢复默认']
const lastAction=ref('')
const currentTabs=['I0设置','IR设置','开路设置','过压设置','欠压设置','温湿度设置','设备时间']
const channelFields=[['limit','delay'],['irLimit','irDelay'],['open','seconds']] as const
const id=ref(s.device?.id??s.data.devices[0]?.id)
const device=computed(()=>s.data.devices.find(d=>d.id===id.value))
const group=ref(0)
const tabs=s.current?(props.embedded?currentTabs:[...currentTabs,'基础信息','设置参数','告警参数']):['基础信息','设置参数','告警参数','工厂参数']
const form=ref(defaults(s.now))
function read(){
 // 旧版没有 IR 和夜间延时。按回路合并，不覆盖用户已经保存的值。
 const cfg=device.value?.settings
 const fresh=defaults(s.now)
 if(!cfg){form.value=fresh;return}
 const saved=JSON.parse(JSON.stringify(cfg))
 form.value={...fresh,...saved,nightDelays:saved.nightDelays??[...saved.delays],
   channels:fresh.channels.map((row,i)=>({...row,...saved.channels[i]}))}
}
watch(id,()=>{read();lastAction.value=''}, {immediate:true})
async function simulate(action:string){
 try{
  await ElMessageBox.prompt('模拟操作：'+action+'。请输入演示密码','密码验证',{
   inputType:'password',inputValidator:v=>v==='demo'||'演示密码错误',confirmButtonText:'确认',cancelButtonText:'取消'})
 }catch(e){if(e==='cancel'||e==='close')return;throw e}
 const fresh=defaults(s.now)
 if(action==='恢复所有默认参数')form.value=fresh
 if(action==='告警参数恢复默认')Object.assign(form.value,{limits:fresh.limits,evening:fresh.evening,delays:fresh.delays,nightDelays:fresh.nightDelays})
 lastAction.value=action+' · 已模拟指令，未连接设备'
}
function validateSmoke(){
 const f=form.value
 for(const [i,values] of [f.limits,f.evening].entries()){
  if(values.some((v,j)=>!Number.isInteger(v)||v<1||v>255||(j>0&&v<=values[j-1]))){
   group.value=2
   return (i?'晚上':'白天')+'阈值须为 1–255，且示警 < 预警 < 巡警 < 火警1 < 火警2。请核对旧值或恢复告警默认值'
  }
 }
 if([...f.delays,...f.nightDelays].some(v=>!Number.isInteger(v)||v<0||v>60)){group.value=2;return '延时范围为 0–60 秒'}
 if(f.capacity<20||f.capacity>100){group.value=1;return '采样能力范围为 20–100'}
}
async function apply(clear=false){
 const d=device.value
 if(!d)return
 if(!s.current&&!clear){const error=validateSmoke();if(error)return ElMessage.warning(error)}
 try{await ElMessageBox.confirm(clear?'仅确认此设备的模拟告警？':'确定将参数下发到模拟设备？','提示',{confirmButtonText:'确定',cancelButtonText:'取消'})}
 catch(e){if(e==='cancel'||e==='close')return;throw e}
 if(clear){s.data.alarms.filter(a=>a.deviceId===d.id).forEach(a=>a.confirmed=true)}
 else d.settings=JSON.parse(JSON.stringify(form.value))
 if(s.save())ElMessage.success(clear?'模拟告警已确认':'模拟参数已保存')
}
</script>
<template>
<section class="extra parameters">
<div class="bar"><h2>设备参数设置</h2><strong v-if="embedded">{{device?.name}}</strong><select v-else v-model="id"><option v-for="d in s.data.devices" :key="d.id" :value="d.id">{{d.name}}</option></select>
<small>模拟设备 · 参数仅本地保存</small><button class="push" @click="read">读取</button><button v-if="s.current" class="red" @click="apply(true)">告警清除</button><button class="gold" form="params">设置</button><button v-if="embedded" class="neutral" @click="$emit('close')">关闭</button></div>
<form v-if="device" id="params" @submit.prevent="apply()">
<div class="operations"><button type="button" v-for="(label,i) in tabs" :key="i" :class="{neutral:i!==group}" @click="group=i">{{label}}</button></div>
<template v-if="s.current">
<table v-if="group<3"><thead><tr><th>回路名称</th><th>{{['I0','IR','开路'][group]}}阈值（mA）</th><th>时间（秒）</th></tr></thead>
<tbody><tr v-for="(c,i) in form.channels" :key="i"><td>{{device.loops[i].name||c.name}}</td><td><input type="number" required min="0" v-model.number="c[channelFields[group][0]]"></td><td><input type="number" required min="0" v-model.number="c[channelFields[group][1]]"></td></tr></tbody></table>
<div v-else-if="group<5" class="fields"><template v-for="p in form.phases" :key="p.name"><label><span>{{p.name}}相{{group===3?'过压':'欠压'}}（V）</span><input type="number" min="0" required v-model.number="p[group===3?'high':'low']"></label><label><span>时间（秒）</span><input type="number" min="0" required v-model.number="p[group===3?'highDelay':'lowDelay']"></label></template></div>
<div class="fields" v-else-if="group===5"><label><span>温度上限（℃）</span><input type="number" required v-model.number="form.temperature"></label><label><span>湿度上限（%）</span><input type="number" min="0" max="100" required v-model.number="form.humidity"></label></div>
<div v-else-if="group===7" class="fields">
<label v-for="(value,k) in {MODBUS通讯地址:device.address,通讯波特率:form.baud,装置DI数量:4,装置DO数量:4,系统错误字:'0x0000',程序CRC版本:'模拟版'}" :key="k"><span>{{k}}</span>{{value}}</label></div>
<div v-else-if="group===8" class="fields"><label>485串口1波特率设置<select v-model="form.baud"><option v-for="b in [4800,9600,19200,38400]" :key="b" :value="b">{{b}}</option></select></label><label>485串口1校验方式设置<select v-model="form.parity"><option>无校验</option><option>奇校验</option><option>偶校验</option></select></label><label>液晶轮显间隔（秒）<input v-model.number="form.rotation" type="number" min="1" max="999" required></label></div>
<table v-else-if="group===9"><thead><tr><th>判定项目</th><th>阈值</th><th>延时（秒）</th></tr></thead><tbody><tr v-for="g in form.general" :key="g.name"><td>{{g.name}}（{{g.unit}}）</td><td><input type="number" min="0" max="999" required v-model.number="g.value"></td><td><input type="number" min="0" max="999" required v-model.number="g.delay"></td></tr></tbody></table>
<div class="fields" v-else><label><span>设备时间</span><input type="datetime-local" required step="1" v-model="form.clock"></label></div>
</template>
<template v-else>
<div v-if="!group" class="fields"><label v-for="(v,k) in {产品型号:'模拟设备',出厂日期:'—',程序CRC版本:'—',型号名称:'吸气式感烟火灾探测器',通讯地址:device.address,通讯波特率:form.baud,温度:device.temp+' ℃',湿度:device.humidity+' %',电压:'24 V',设备版本:'模拟版',安装位置:device.location}" :key="k"><span>{{k}}</span>{{v}}</label></div>
<div v-if="group===1" class="fields">
<label v-for="(_,i) in form.ports" :key="i"><span>管道 {{i+1}} 开关</span><input type="checkbox" v-model="form.ports[i]"></label>
<label v-for="(name,key) in switches" :key="key"><span>{{name}}</span><input type="checkbox" v-model="form[key]"></label>
<label><span>应用场景设定</span><select v-model="form.scene"><option v-for="x in ['洁净环境','普通环境','复杂环境','严苛环境']" :key="x">{{x}}</option></select></label>
<label><span>气流级别</span><select v-model="form.flow"><option v-for="(x,i) in ['极灵敏','灵敏','普通']" :key="i" :value="i+1">{{x}}</option></select></label>
<label><span>采样能力</span><input type="number" min="20" max="100" required v-model.number="form.capacity"></label>
<label><span>当前时间</span><input type="datetime-local" step="1" v-model="form.clock" required></label>
<label><span>气流级别</span><input type="number" min="1" required v-model.number="form.flow"></label>
<label><span>白天时间</span><input type="time" required v-model="form.day"></label><label><span>晚上时间</span><input type="time" required v-model="form.night"></label></div>
<table v-if="group===2"><thead><tr><th>报警级别</th><th>白天阈值（万颗/cc）</th><th>晚上阈值（万颗/cc）</th><th>白天延时（秒）</th><th>晚上延时（秒）</th></tr></thead>
<tbody><tr v-for="i in [4,3,2,1,0]" :key="i"><td>{{levels[i]}}</td><td v-for="(a,j) in [form.limits,form.evening,form.delays,form.nightDelays]" :key="j"><input type="number" required min="0" v-model.number="a[i]"></td></tr></tbody></table>
<div v-if="group===3" class="fields"><label v-for="action in factory" :key="action">{{action}}<button type="button" class="neutral push" @click="simulate(action)">模拟操作</button></label><small>仅模拟指令。恢复全部或告警默认值后点击设置保存。</small><small>{{lastAction}}</small></div>
</template></form><p v-else>请先添加设备</p>
</section></template>

