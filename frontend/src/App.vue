<script setup lang="ts">
import {ref,watch,onUnmounted} from 'vue'
import {ElDialog} from 'element-plus'
import {RecordTab,useStation} from './store'
import Dashboard from './Dashboard.vue'
import Detail from './Detail.vue'
import Admin from './Admin.vue'
import RolePanel from './RolePanel.vue'
import Records from './Records.vue'
const s=useStation()
const user=ref('admin'),password=ref(''),reveal=ref(false),error=ref('')
const roles=[['admin','管理员','配置与报表'],['oper','操作员','报表与电源'],['audit','审计员','日志查询']]
const timer=setInterval(s.tick,1000)
window.addEventListener('hashchange',s.navigate)
onUnmounted(()=>{clearInterval(timer);window.removeEventListener('hashchange',s.navigate)})
s.navigate()
watch(()=>s.title,t=>document.title='消防监测站 · '+t+' · 本地演示',{immediate:true})
watch(()=>s.login,()=>{password.value=error.value='';reveal.value=false;user.value='admin'})
function submit(){
 if(!s.authorize(user.value.trim(),password.value))error.value='演示账号或密码有误，请重新输入'
}
</script>
<template>
<div v-if="!s.data" class="loading">{{s.loadError||'正在加载模拟站点…'}}<button v-if="s.loadError" @click="s.navigate">重新加载</button></div>
<template v-else>
  <div v-show="s.view==='home'" :inert="s.records!==RecordTab.closed"><Dashboard :key="s.mode"/></div>
  <Detail v-if="s.view==='detail' && s.device" :key="s.mode+s.device.id" :device="s.device" :inert="s.records!==RecordTab.closed"/>
  <template v-if="s.view==='admin'"><Admin v-if="s.canWrite"/><RolePanel v-else/></template>
  <Records v-if="s.records!==RecordTab.closed" :key="s.records"/>
</template>
<ElDialog id="login" :model-value="s.login" @update:model-value="s.cancelLogin" width="476px" align-center title="登录模拟站点" destroy-on-close>
<form @submit.prevent="submit" class="credentials">
  <div class="roles"><button type="button" v-for="r in roles" :class="{on:user===r[0]}" @click="user=r[0];error=''">{{r[1]}}<small>{{r[0]==='oper'&&s.current?'报表查询':r[2]}}</small></button></div>
  <label>演示账号<input id="user" required v-model="user" autocomplete="off"></label>
  <label>演示密码<input id="pass" :type="reveal?'text':'password'" required v-model="password" autocomplete="off" placeholder="三种角色的密码均为 demo"><button type="button" @click="reveal=!reveal">{{reveal?'隐藏':'显示'}}</button></label>
  <div role="alert">{{error}}</div><button class="enter">登录</button>
  <p><button type="button" id="cancel-login" @click="s.cancelLogin">取消登录</button>　仅供离线体验，请勿输入真实凭据。</p>
</form>
</ElDialog>
</template>
