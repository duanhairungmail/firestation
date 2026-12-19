<script setup lang="ts">
import {ref,computed,onBeforeUnmount} from 'vue'
import {ElMessage,ElDialog} from 'element-plus'
import {useStation} from './store'
import IoPanel from './IoPanel.vue'
const props=defineProps<{tab:'site'|'io'}>()
const s=useStation()
const draft=ref({...s.data.site??{name:'示范变电站',code:'DEMO-01',server:'',mqtt:'',user:''}})

const picture=ref(''),name=ref(''),images=computed(()=>s.data.images??[])
let mounted=true
onBeforeUnmount(()=>{mounted=false})
async function save(){
 if(await s.save('站点信息',draft.value.name,station=>{station.site={...draft.value}}))
  ElMessage.success('已保存，仅作用于本地模拟数据')
}
async function rename(i:number,event:Event){
 const input=event.target as HTMLInputElement,value=input.value
 if(!await s.save('平面图改名',value,station=>{station.images![i].name=value}))
  input.value=images.value[i].name
}
function remove(i:number){
 return s.save('删除平面图',images.value[i].name,station=>{station.images!.splice(i,1)})
}
function upload(event:Event){
 const el=event.target as HTMLInputElement,file=el.files?.[0]
 if(!file)return
 el.value=''
 if(!['image/jpeg','image/png'].includes(file.type)||file.size>512000)return ElMessage.warning('请选择 500 KB 以内的 PNG 或 JPG')
 const reader=new FileReader()
 reader.onerror=()=>ElMessage.error('图片读取失败')
 reader.onload=async()=>{
  if(!mounted)return
  const image={id:crypto.randomUUID(),name:name.value.trim()||file.name,url:String(reader.result)}
  if(await s.save('新增平面图',image.name,station=>{(station.images??=[]).push(image)}))name.value=''
 }
 reader.readAsDataURL(file)
}
</script>
<template>
<div class="extra">
<template v-if="tab==='site'">
<section><form @submit.prevent="save"><div class="bar"><h2>站点信息管理</h2><small>仅保存模拟地址，不连接平台</small><button class="gold push">保存</button></div>
<div class="fields"><label v-for="(l,k) in {name:'站点名称',code:'站点标识',server:'平台服务器地址',mqtt:'平台MQTT地址',user:'用户名'}" :key="k"><span>{{l}}</span><input v-model.trim="draft[k]" :required="k==='name'||k==='code'" maxlength="100"></label><label><span>密码</span><input placeholder="模拟模式，不保存真实凭据" disabled></label></div></form></section>
<section><div class="bar"><h2>平面图列表</h2><input placeholder="图片名称" v-model="name"><label class="upload">＋ 新增<input type="file" accept="image/png,image/jpeg" hidden @change="upload"></label><small>PNG / JPG ≤ 500 KB</small></div>
<table><thead><tr><th>图片名称</th><th>图片文件</th><th>操作</th></tr></thead><tbody><tr v-for="(img,i) in images" :key="i"><td><input :value="img.name" @change="rename(i,$event)"></td><td><img :src="img.url" height="60" @click="picture=img.url"></td><td><button @click="picture=img.url">查看图片</button><button class="red" :disabled="!!img.id&&s.data.devices.some(d=>d.mark?.plan===img.id)" @click="remove(i)">删除</button></td></tr></tbody></table><p v-if="!images.length">暂无数据</p></section>
<ElDialog title="图片查看" :model-value="!!picture" @close="picture=''"><img :src="picture" style="width:100%"></ElDialog>
</template>
<IoPanel v-else/>
</div></template>
