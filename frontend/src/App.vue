<script setup lang="ts">
import {ref,watch,onUnmounted,computed} from 'vue'
import {ElMessage} from 'element-plus'
import {RecordTab,useStation} from './store'
import {levels,simulationDate} from './station'
import Detail from './Detail.vue'
import Admin from './Admin.vue'
import RolePanel from './RolePanel.vue'
import Records from './Records.vue'
const s=useStation()
const per=computed(()=>s.current?6:16)
const pages=computed(()=>Math.max(1,Math.ceil((s.data?.devices.length??0)/per.value)))
const group=computed(()=>s.data.devices.slice(s.page*per.value,(s.page+1)*per.value))
const size=computed(()=>[2,4,8,16].find(n=>n>=group.value.length))
const timer=setInterval(s.tick,1000)
window.addEventListener('hashchange',s.navigate)
onUnmounted(()=>{
 clearInterval(timer)
 window.removeEventListener('hashchange',s.navigate)
})
s.navigate()
watch(pages,n=>s.page=Math.min(s.page,n-1))
watch(()=>s.title,t=>document.title=t+' · 模拟数据',{immediate:true})
const dialog=ref<HTMLDialogElement>(),user=ref(''),pass=ref(''),reveal=ref(false),error=ref('')
watch(()=>s.login,open=>{
 if(!open)return dialog.value?.close()
 user.value=pass.value=error.value='';reveal.value=false;dialog.value?.showModal()
})
function submit(){
 if(!s.authorize(user.value.trim(),pass.value)){error.value='演示账号 admin / audit / oper，密码 demo';return}
 pass.value=''
}
const full=ref(false)
document.onfullscreenchange=()=>full.value=!!document.fullscreenElement
async function expand(){
 try{if(full.value)await document.exitFullscreen();else await document.documentElement.requestFullscreen()}
 catch{ElMessage.info('请使用 F11 全屏')}
}
</script>
<template>
<main v-if="!s.data" class="station"><section role="alert" style="margin:auto;text-align:center">
 <p>{{s.loadError||'正在加载站点…'}}</p>
 <button v-if="s.loadError" @click="s.navigate()">重新加载</button>
</section></main>
<main v-else-if="s.view==='home'" class="station" :class="s.mode" :inert="s.records!==RecordTab.closed">
<header><h1>{{s.title}}</h1><nav><button id="data-nav" @click="s.adminEntry(()=>s.records=RecordTab.history)">数据管理</button><button id="admin-nav" @click="s.admin()">{{s.current?'参数设置':'后台管理'}}</button></nav>
<template v-if="!s.current"><div class="ac">交流电源：当前电压 <b>{{(220+Math.sin(s.sample/3)).toFixed(1)}}</b> V　告警状态：<em>正常</em></div><div class="dc">直流电源：当前电压 24.2 V　告警状态：<em>正常</em></div></template></header>
<section class="station-body">
<div :class="s.current?'loop-grid':'station-devices size'+size">
<button v-if="!group.length" id="empty" @click="s.admin('devices')">暂无设备，进入设备管理</button>
<template v-for="(d,i) in group" :key="d.id">
<button v-if="!s.current" class="station-device" :class="{warn:!['正常','离线'].includes(d.status),offline:d.status==='离线'}" @click="s.detail(d)">
<strong><img src="../assets/765.png" alt=""><span>{{d.name}}</span></strong>
<div class="ion">热释离子数：<b>{{d.status==='离线'?'--':d.smoke}}</b><small>万颗/CC</small></div>
<div>告警状态：<em :class="{bad:d.status==='预警'}">{{['故障','离线'].includes(d.status)?'正常':d.status}}</em></div>
<div>设备状态：<em :class="{bad:d.status==='故障'}">{{d.status==='故障'?'异常':'正常'}}</em></div>
<div>通讯状态：<em :class="{bad:d.status==='离线'}">{{d.status==='离线'?'异常':'正常'}}</em></div>
<span class="go-detail">详情</span></button>
<template v-else>
  <button v-for="l in d.loops" :key="l.no" class="loop-tile"
    :class="{off:d.status==='离线',warn:l.status!=='正常',fault:l.status==='故障'}"
    :title="d.name+' · 第'+l.no+'路'" @click="s.detail(d,l.no)">
    <b>{{String((s.page*6+i)*6+l.no).padStart(2,'0')}}</b>
    <span>{{d.status==='离线'?'离线':l.status==='正常'?'正常':l.status==='故障'?'故障':'告警'}}</span>
    <div class="reading">{{d.status==='离线'?'--':l.io.toFixed(1)}} <small>mA</small></div>
  </button>
</template>
</template></div>
<aside v-if="!s.current"><h3>告警阈值参考</h3><div v-for="i in [4,3,2,1,0]" :key="i" class="ref"><b>{{s.data.thresholds[i]}}</b><small>（万颗/cc）</small><span>{{levels[i]}}</span></div></aside>
</section>
<footer><span class="demo-label">●　模拟数据</span><button id="switch-mode" @click="s.switchMode">切换至{{s.current?'极早期':'剩余电流'}}</button>
<button v-if="s.authenticated" @click="s.logout">退出登录</button><button id="alarm-nav" @click="s.records=RecordTab.alarms">告警记录</button><button id="device-nav" @click="s.admin('devices')">设备管理</button>
<button v-if="pages>1" id="more" @click="s.page=(s.page+1)%pages">下一页　{{s.page+1}}/{{pages}}</button>
<button id="expand" @click="expand">{{full?'退出全屏':'全屏'}}</button><time>{{simulationDate(s.now)}}</time></footer></main>
<Detail v-else-if="s.view==='detail' && s.device" :key="s.device.id" :device="s.device" :inert="s.records!==RecordTab.closed"/>
<RolePanel v-else-if="!s.canWrite"/>
<Admin v-else/>
<Records v-if="s.records!==RecordTab.closed" :key="s.records"/>
<dialog ref="dialog" @cancel.prevent="s.cancelLogin" id="login"><form id="login-form" @submit.prevent="submit">
  <button type="button" aria-label="关闭" id="cancel-login" @click="s.cancelLogin">×</button>
  <h2>系统登录</h2>
  <label><svg viewBox="0 0 24 24"><circle cx="12" cy="7" r="5"/><path d="M3 22a9 9 0 0 1 18 0Z"/></svg><input id="user" v-model="user" autofocus aria-label="用户名" autocomplete="off" placeholder="请输入用户名" required></label>
  <label><svg viewBox="0 0 24 24"><path d="M5 10V8a7 7 0 0 1 14 0v2h2v12H3V10zm3 0h8V8a4 4 0 0 0-8 0z" fill-rule="evenodd"/></svg><input id="pass" v-model="pass" aria-label="密码" :type="reveal?'text':'password'" autocomplete="off" placeholder="请输入密码" required><button id="reveal" type="button" aria-label="显示密码" :aria-pressed="reveal" @click="reveal=!reveal"><svg viewBox="0 0 24 24" style="fill:none;stroke:currentColor;stroke-width:2"><path d="M2 12Q12 2 22 12Q12 22 2 12Z"/><circle cx="12" cy="12" r="3"/></svg></button></label>
  <div id="login-error" role="alert">{{error}}</div>
  <button class="enter">登录</button>
</form></dialog>
</template>
