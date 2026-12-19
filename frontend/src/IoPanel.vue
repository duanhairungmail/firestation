<script setup lang="ts">
import {computed,ref} from 'vue'
import {ElDrawer,ElMessage,ElMessageBox} from 'element-plus'
import {useStation} from './store'
const s=useStation()
const hz=ref(s.data.hz??true)
// 兼容旧版单选绑定，隐藏的输出口仍保存原配置。
const ports=ref(Array.from({length:4},(_,i)=>{
 const p=s.data.ports?.[i]
 return {name:p?.name??['声光报警器','消防报警反馈','备用 1','备用 2'][i],
   ids:p?.ids?.slice()??(p?.device?[p.device]:[]),threshold:p?.threshold??288,active:p?.active??false}
}))
const visible=computed(()=>ports.value.slice(0,s.current?2:hz.value?1:4))
const drawer=ref(false),chosen=ref<number[]>([]),port=ref(0)
const mode=s.current?'剩余电流':'极早期'
function choose(i:number){
 port.value=i
 chosen.value=[...ports.value[i].ids]
 drawer.value=true
}
async function save(){
 try{await ElMessageBox.confirm('确定要保存当前参数？仅保存模拟绑定。','提示',{confirmButtonText:'确定',cancelButtonText:'取消'})}
 catch(e){if(e==='cancel'||e==='close')return;throw e}
 s.data.ports=ports.value.map(p=>({...p,ids:[...p.ids],device:p.ids[0]??0}))
 s.data.hz=hz.value
 if(s.save())ElMessage.success('设置成功')
}
</script>
<template>
<section class="extra io-panel">
<form @submit.prevent="save">
<div class="bar"><h2>干接点设备输出控制中心</h2><small>模拟状态 · 不下发任何指令</small>
<label v-if="!s.current" class="push"><input type="checkbox" v-model="hz">杭州消防主机</label>
<button :class="{push:s.current}" class="gold">保存</button></div>
<div class="io-summary">干接点设备状态　<b>正常</b>　　干接点通讯状态　<b>正常</b></div>
<article v-for="(p,i) in visible" :key="i">
<div class="operations"><strong>输出口 0{{i+1}}</strong><input aria-label="输出口名称" v-model.trim="p.name" maxlength="32" placeholder="请设置名称" required>
<button type="button" @click="choose(i)">{{mode}}选型 ▾</button>
<label v-if="!s.current">报警阈值<input type="number" min="0" max="9999" required v-model.number="p.threshold"> 万颗/cc</label>
<span class="push">输出口 0{{i+1}} 状态　<b :class="{off:!p.active}">{{p.active?'开':'关'}}</b></span>
<button type="button" class="neutral" @click="p.active=!p.active">模拟切换</button></div>
<p v-if="!p.ids.length">未绑定设备</p>
<div v-else class="bound"><span v-for="d in s.data.devices.filter(d=>p.ids.includes(d.id))" :key="d.id">{{d.name}}</span></div>
</article>
</form>
<ElDrawer v-model="drawer" :title="mode+'设备列表 · 输出口 0'+(port+1)" size="400px">
<label class="bind-option" v-for="d in s.data.devices" :key="d.id"><input type="checkbox" v-model="chosen" :value="d.id">{{d.name}}<small class="push">{{d.location}}</small></label>
<template #footer>已选 {{chosen.length}} 台　<button class="neutral" @click="drawer=false">取消</button> <button @click="ports[port].ids=[...chosen];drawer=false">确认</button></template>
</ElDrawer>
</section></template>
