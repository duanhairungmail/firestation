<script setup lang="ts">
import DeviceMedia from './DeviceMedia.vue'
import Parameters from './Parameters.vue'
import RolePanel from './RolePanel.vue'
import StationTools from './StationTools.vue'
import {ref,computed} from 'vue'
import {ElMessage,ElDialog,ElButton} from 'element-plus'
import {useStation} from './store'
import {makeDevice,levels,simulationDate,parseStation,type Station} from './station'
const s=useStation()
const tabs={site:'站点信息',gateways:'网关管理',devices:'设备管理',io:'报警信号IO管理',parameters:'设备参数设置',settings:'系统设置',locations:'位置管理'}
const reports={history:'历史数据查询',alarmStats:'设备告警统计',deviceStats:'设备统计',power:'电源管理',audit:'日志查询'}
const report=ref<keyof typeof reports>()
function openReport(key:keyof typeof reports){
 report.value=key
 menu.value=true
 media.value=''
}
type Tab=keyof typeof tabs
const tab=ref((s.adminTab in tabs?s.adminTab:"settings") as Tab),menu=ref(true),search=ref(''),filter=ref(''),selected=ref(-1)
if(s.adminTab in reports)report.value=s.adminTab as keyof typeof reports
const user=ref({...s.data.users[0]}),period=ref(s.data.period),limits=ref([...s.data.thresholds])
const upgrade=ref(false),packageName=ref('')
const icons={site:'⌂',gateways:'◉',devices:'▣',io:'◈',parameters:'⚙',settings:'⚙',locations:'◎',power:'ϟ',history:'◷',alarmStats:'△',deviceStats:'▥',audit:'▤'}
const ruleIndex=ref(0),rule=ref({...s.data.rules[0]}),rulesOpen=ref(false)
const snapshot='vue-snapshot:'+s.mode
const media=ref(''),page=ref(1),size=ref(10),type=ref(''),sort=ref(''),reverse=ref(false)
const model=s.current?'剩余电流':'极早期'
const labels={owner:'设备主人',phone:'设备主人电话',model:'型号规格',siteAddress:'安装详细地址',remarks:'备注'}
const extra={owner:'',phone:'',model:'',siteAddress:'',remarks:'',sort:0}
const topic=(code:string,direction:string)=>'firetopic/'+code+'/'+direction
async function copyTopic(value:string){
 try{await navigator.clipboard.writeText(value);ElMessage.success('主题已复制')}
 catch(error){console.warn(error);ElMessage.warning('请选中主题文字手动复制')}
}
const editing=ref(false),form=ref({...extra,name:'',manufacturer:'',code:'',address:1,location:'',gateway:''})
const list=computed(()=>tab.value==='devices'||tab.value==='locations'||tab.value==='gateways'?s.data[tab.value]:[])
// 筛选、排序和分页只改变显示顺序，编辑和删除始终使用原数组下标。
const filtered=computed(()=>{
 const result=list.value.map((item,index)=>({item,index})).filter(r=>r.item.name.includes(filter.value))
 const field=sort.value
 if(field)result.sort((a,b)=>{
  const value=(item:object)=>String(Reflect.get(item,field)??'')
  return value(a.item).localeCompare(value(b.item),'zh-CN',{numeric:true})*(reverse.value?-1:1)
 })
 return result
})
const pages=computed(()=>Math.max(1,Math.ceil(filtered.value.length/size.value)))
const rows=computed(()=>filtered.value.slice((page.value-1)*size.value,page.value*size.value))
function order(key:string){
 reverse.value=sort.value===key&&!reverse.value
 sort.value=key;page.value=1;selected.value=-1
}
function changePage(n:number){page.value=n;selected.value=-1}
function go(k:Tab){report.value=undefined;page.value=1;sort.value=type.value=media.value="";tab.value=k;menu.value=true;selected.value=-1;filter.value=search.value=''}
async function persist(action:string,target:string,change:(station:Station)=>void){
 const ok=await s.save(action,target,change)
 if(ok)ElMessage.success('已保存模拟数据')
 return ok
}
function saveUser(){
 const u=user.value
 if(!u.login.trim()||!u.name.trim())return ElMessage.warning('请填写登录名和姓名')
 return persist('保存用户',u.login,station=>{
  const i=station.users.findIndex(x=>x.login===u.login)
  if(i<0)station.users.push({...u})
  else station.users[i]={...u}
 })
}
async function removeUser(){
 const login=user.value.login
 if(login==='admin'||!await s.confirmAction('删除当前模拟用户？','删除用户',login))return
 if(await persist('删除用户',login,station=>{
  station.users=station.users.filter(u=>u.login!==login)
 }))user.value={...s.data.users[0]}
}
function backup(){
 if(!s.allowed('数据备份',snapshot))return
 try{
  const json=JSON.stringify(s.data)
  localStorage.setItem(snapshot,json)
  const link=document.createElement('a')
  link.href=URL.createObjectURL(new Blob([json],{type:'application/json'}));link.download=s.mode+'-demo.json';link.click()
  setTimeout(()=>URL.revokeObjectURL(link.href),1000)
  s.log('数据备份',snapshot)
 }catch(error){
  console.error(error);s.log('数据备份',snapshot,'失败');ElMessage.error('数据备份失败')
 }
}
async function restore(){
 let restored:Station
 try{
  const json=localStorage.getItem(snapshot)
  if(!json)return ElMessage.warning('请先执行数据备份')
  restored=parseStation(json,s.mode)
 }catch(error){
  console.error(error);s.log('数据还原',snapshot,'失败');return ElMessage.error('备份读取失败，请检查备份')
 }
 if(!await s.confirmAction('用当前模式最近的本地备份覆盖演示数据？','数据还原',snapshot))return
 if(await s.save('数据还原',snapshot,()=>restored)){ElMessage.success('数据已还原');s.home()}
}
function savePeriod(){return persist('采集周期',period.value+' 秒',station=>{station.period=period.value})}
function pause(){return persist(s.data.paused?'恢复采集':'暂停采集','站点',station=>{station.paused=!station.paused})}
function saveLimits(){if(limits.value.some((n,i)=>!Number.isInteger(n)||n<0||(i>0&&n<=limits.value[i-1])))return ElMessage.warning("五级参考值须为逐级递增的非负整数");return persist('告警阈值参考设置','站点',station=>{station.thresholds=[...limits.value]})}
async function saveRule(){
 if(await persist('修改报警设置',rule.value.name,station=>{
  station.rules[ruleIndex.value]={...rule.value,updated:simulationDate(s.now)}
 }))rulesOpen.value=false
}
function edit(index:number){
 if(tab.value==='devices'&&(!s.data.locations.length||!s.data.gateways.length))return ElMessage.warning('请先添加位置和网关')
 selected.value=index
 form.value=Object.assign({...extra,name:'',manufacturer:'',code:'',address:s.data.devices.length+1,location:s.data.locations[0]?.name,gateway:s.data.gateways[0]?.name},list.value[index])
 if(index<0&&tab.value==='gateways'){
  let n=1
  while(s.data.gateways.some(g=>g.code==='GW'+String(n).padStart(2,'0')))n++
  form.value.code='GW'+String(n).padStart(2,'0')
 }
 editing.value=true
}
function saveDevice(index:number,action:string):false|Promise<boolean>{
 const {name,manufacturer,address,gateway,location,owner,phone,siteAddress,remarks,model,sort}=form.value
 if(phone&&!/^1\d{10}$/.test(phone)){ElMessage.warning('请输入正确的手机号码');return false}
 const duplicate=s.data.devices.some((d,i)=>i!==index&&d.address===address&&d.gateway===gateway)
 if(duplicate){ElMessage.warning('同一网关下通讯地址重复');return false}

 return persist(action,name,station=>{
  const devices=station.devices
  let device=devices[index]
  if(index<0){
   // 历史记录占用的编号不能分给新设备。
   const lastId=Math.max(0,...devices.map(d=>d.id),...station.alarms.map(a=>a.deviceId))
   device=makeDevice(lastId+1,s.mode)
   devices.push(device)
  }
  // 只写可编辑字段，保留设备的回路、图片、参数与输出状态。
  Object.assign(device,{name,manufacturer,address,gateway,location,owner,phone,siteAddress,remarks,model,sort})
 })
}

function saveReference(key:'locations'|'gateways',index:number,action:string):false|Promise<boolean>{
 const {name,code}=form.value
 if(key==='gateways'){
  const duplicate=s.data.gateways.some((gateway,i)=>i!==index&&gateway.code===code)
  if(!code.trim()||/[+#/]/.test(code)||duplicate){
   ElMessage.warning('请使用唯一网关编号，不能含 +、#、/')
   return false
  }
 }
 return persist(action,name,station=>{
  const entries=station[key]
  const old=entries[index]
  const field=key==='locations'?'location':'gateway'
  if(old){
   for(const device of station.devices){
    if(device[field]===old.name)device[field]=name
   }
  }
  entries[index<0?entries.length:index]={name,code}
 })
}

async function saveItem(){
 const index=selected.value,key=tab.value,name=form.value.name
 if(key!=='devices'&&key!=='locations'&&key!=='gateways')return
 if(!name.trim()||list.value.some((item,i)=>i!==index&&item.name===name)){
  return ElMessage.warning('名称为空或重复')
 }
 const action=(index<0?'新增':'修改')+tabs[key]
 const saved=key==='devices'?await saveDevice(index,action):await saveReference(key,index,action)
 if(saved){editing.value=false;selected.value=-1}
}
async function remove(){
 const i=selected.value,item=list.value[i],key=tab.value
 if(!item||(key!=='devices'&&key!=='locations'&&key!=='gateways'))return
 if(key==='devices'){
  const id=s.data.devices[i].id
  if(s.data.ports?.some(port=>port.device===id||port.ids?.includes(id))){
   return ElMessage.warning('请先解除输出口绑定')
  }
 }else{
  const field=key==='locations'?'location':'gateway'
  if(s.data.devices.some(d=>d[field]===item.name))return ElMessage.warning('有设备正在使用')
 }
 const action='删除'+tabs[key]
 if(!await s.confirmAction('删除模拟记录 '+item.name+'？',action,item.name))return
 if(await persist(action,item.name,station=>{station[key].splice(i,1)})){
  page.value=Math.min(page.value,pages.value);selected.value=-1
 }
}
</script>
<template>
<div class="adm" :class="{'admin-toolbar':report,expanded:menu}">
<header><button class="icon neutral" data-op="menu" @click="menu=!menu">☰</button><strong>{{s.current?'剩余电流':'极早期'}}　/　{{report?reports[report]:tabs[tab]}}</strong><small class="push">{{report?reports[report]:'本地演示'}} · 管理员</small><button class="icon" data-op="home" @click="s.home">返回首页</button><button class="icon neutral" @click="s.logout()">退出登录</button></header>
<nav v-if="menu"><b>▤　参数设置　⌃</b><button v-for="(t,k) in tabs" :key="k" :class="{neutral:!!report||k!==tab}" :data-op="k" @click="go(k)"><span aria-hidden="true">{{icons[k]}}</span>{{t}}</button>
<b>▤　数据管理　⌃</b>
<button v-for="(name,key) in reports" :key="key" :class="{neutral:report!==key}" :data-op="key" @click="openReport(key)">
<span aria-hidden="true">{{icons[key]}}</span>{{name}}</button></nav>
<div v-if="!report" class="pane">
<Parameters v-if="tab==='parameters'"/>
<StationTools v-else-if="tab==='site'||tab==='io'" :tab="tab" :key="tab"/>
<template v-else-if="tab==='settings'">
<section><div class="bar"><h2>用户管理</h2><div class="push"></div><button @click="user={login:'',name:'',role:'操作员'}">新增用户</button><button class="red" :disabled="user.login==='admin'" @click="removeUser">删除用户</button><button class="gold" @click="saveUser">保存用户</button></div>
<div class="fields"><label><span>登录名</span><select v-if="s.data.users.some(u=>u.login===user.login)" :value="user.login" @change="user={...s.data.users[($event.target as HTMLSelectElement).selectedIndex]}"><option v-for="u in s.data.users" :key="u.login">{{u.login}}</option></select><input v-else v-model.trim="user.login"></label>
<label><span>姓名</span><input v-model.trim="user.name"></label><label v-for="l in ['密码','确认密码','复位验证码']" :key="l"><span>{{l}}</span><input disabled placeholder="演示模式"></label>
<label><span>所属角色</span><select v-model="user.role"><option>系统管理员</option><option>操作员</option><option>审计员</option></select></label></div></section>
<section><div class="bar"><h2>参数设置</h2><div class="push"></div><button @click="backup">数据备份</button><button class="red" @click="restore">数据还原</button><button class="gold" @click="upgrade=true;packageName=''">软件升级</button><small>版本号：独立演示 1.0</small></div>
<form class="operations" @submit.prevent="savePeriod"><label>采集任务周期　<input v-model.number="period" type="number" min="1" max="60" required> 秒</label><button class="gold">保存</button><button type="button" class="red" @click="pause">{{s.data.paused?'恢复':'暂停'}}</button></form></section>
<section v-if="!s.current"><form @submit.prevent="saveLimits"><div class="bar"><h2>告警阈值参考设置</h2><button class="push gold">保存</button></div><div class="refs"><label v-for="(l,i) in levels" :key="i"><span>{{l}}</span><input v-model.number="limits[i]" type="number" min="0" required></label></div></form></section>
<section><div class="bar"><h2>报警设置</h2><button class="push" @click="rule={...s.data.rules[ruleIndex]};rulesOpen=true">修改报警设置</button></div>
<table><thead><tr><th></th><th>参数名</th><th>判定方式</th><th>设定值</th><th>报警内容模板</th><th>修改时间</th></tr></thead>
<tbody><tr v-for="(r,i) in s.data.rules" :key="i" @click="ruleIndex=i"><td><input v-model="ruleIndex" type="radio" :value="i"></td><td>{{r.name}}</td><td>{{r.op}}</td><td>{{r.value}}</td><td>{{r.text}}</td><td>{{r.updated}}</td></tr></tbody></table></section>
</template>
<template v-else>
<section><form class="operations" @submit.prevent="filter=search;changePage(1)"><input v-model="search" :placeholder="tabs[tab].slice(0,2)+'名称'"><select v-if="tab==='devices'" v-model="type" aria-label="设备类型"><option value="">请选择设备类型</option><option>{{model}}</option></select><button>查询</button><button type="button" class="neutral" @click="go(tab)">重置</button></form></section>
<section><div class="bar"><button data-op="add" @click="edit(-1)">＋ 新增</button><button class="gold" :disabled="selected<0" @click="edit(selected)">修改</button><button class="red" :disabled="selected<0" @click="remove">删除</button><small v-if="tab==='gateways'">模拟 MQTT 主题 · 网关订阅下行，发布上行</small>
<template v-if="tab==='devices'">
<button :disabled="selected<0" @click="media='photos'">安装图片</button>
<button :disabled="selected<0" @click="media='map'">位置</button>
<button v-if="s.current" :disabled="selected<0" @click="media='terminals'">终端</button>
<button :disabled="selected<0" @click="s.detail(s.data.devices[selected])">详情</button></template></div>
<div class="grid-list"><table><thead><tr><th></th><th class="sortable" @click="order('name')">{{tabs[tab].slice(0,2)}}名称 {{sort==='name'?(reverse?'↓':'↑'):'↕'}}</th><template v-if="tab==='devices'"><th>设备类型</th><th class="sortable" @click="order('address')">通讯地址 ↕</th><th>所属网关</th><th>生产厂家</th><th>安装位置</th><th class="sortable" @click="order('sort')">排序号 ↕</th></template><template v-if="tab==='gateways'"><th>网关编号</th><th>MQTT订阅主题</th><th>MQTT发布主题</th></template></tr></thead>
<tbody><tr v-for="{item,index} in rows" :key="index" :class="{selected:selected===index}" @click="selected=index" @dblclick="edit(index)"><td><input type="radio" v-model="selected" :value="index"></td><td>{{item.name}}</td><template v-if="tab==='devices'"><td>{{s.current?'剩余电流监测仪':'极早期预警装置'}}</td><td>{{s.data.devices[index].address}}</td><td>{{s.data.devices[index].gateway}}</td><td>{{s.data.devices[index].manufacturer||'—'}}</td><td>{{s.data.devices[index].location}}</td><td>{{s.data.devices[index].sort??index+1}}</td></template><template v-else-if="tab==='gateways'"><td>{{s.data.gateways[index].code}}</td>
<td v-for="dir in ['down','up']" :key="dir"><code>{{topic(s.data.gateways[index].code,dir)}}</code> <button class="copy-topic" @dblclick.stop @click.stop="copyTopic(topic(s.data.gateways[index].code,dir))">复制</button></td></template></tr></tbody></table></div>
<div class="operations pager">共 {{filtered.length}} 条<select v-model="size" @change="changePage(1)"><option v-for="n in [10,20,50,100]" :key="n" :value="n">{{n}} 条/页</option></select>
<button :disabled="page<=1" @click="changePage(page-1)">上一页</button>{{page}} / {{pages}}<button :disabled="page>=pages" @click="changePage(page+1)">下一页</button></div>
<DeviceMedia v-if="media&&selected>=0" :device="s.data.devices[selected]" :kind="media" @close="media=''"/>
</section></template></div>
<ElDialog v-model="upgrade" title="软件升级" width="460px">
<p>当前版本　独立演示 1.0</p><p>离线演示仅预览文件名，不读取或执行升级包。</p>
<input type="file" @change="packageName=($event.target as HTMLInputElement).files?.[0]?.name||''">
<template #footer><ElButton @click="upgrade=false">关闭</ElButton><ElButton type="primary" :disabled="!packageName" @click="ElMessage.info('已模拟选择 '+packageName+'，版本未变更');upgrade=false">模拟升级</ElButton></template>
</ElDialog>
<ElDialog v-model="editing" :title="(selected<0?'新建':'修改')+tabs[tab].slice(0,2)" :width="tab==='devices'?'min(860px,92vw)':'470px'"><form @submit.prevent="saveItem">
<div :class="{fields:tab==='devices'}"><label class="edit-row"><span>{{tabs[tab].slice(0,2)}}名称</span><input name="name" v-model.trim="form.name" maxlength="32" required></label>
<template v-if="tab==='devices'"><label class="edit-row">设备类型<input disabled :value="model"></label><label class="edit-row">生产厂家<input v-model.trim="form.manufacturer"></label><label class="edit-row">通讯地址<input type="number" min="1" max="247" v-model.number="form.address" required></label><label class="edit-row">所属网关<select v-model="form.gateway"><option v-for="g in s.data.gateways" :key="g.name">{{g.name}}</option></select></label><label class="edit-row">安装位置<select v-model="form.location"><option v-for="l in s.data.locations" :key="l.name">{{l.name}}</option></select></label>
<label v-for="(label,k) in labels" :key="k" class="edit-row"><span>{{label}}</span><input :name="k" v-model.trim="form[k]" maxlength="100"></label><label class="edit-row">排序号<input v-model.number="form.sort" type="number" min="0" required></label></template>
<label class="edit-row" v-if="tab==='gateways'">网关编号<input v-model="form.code" required></label>
</div><button type="button" class="neutral" @click="editing=false">关闭</button> <button type="submit">确定</button></form></ElDialog>
<ElDialog v-model="rulesOpen" title="修改报警设置" width="500px"><form @submit.prevent="saveRule">
<label class="edit-row">判定方式<select v-model="rule.op"><option>上限</option><option>下限</option></select></label><label class="edit-row">设定值<input type="number" v-model.number="rule.value" required></label><label class="edit-row">模板<input v-model="rule.text" required></label><ElButton native-type="submit" type="primary">确定</ElButton></form></ElDialog>
</div>
<RolePanel v-if="report" :key="report" :admin-page="report"/>
</template>
