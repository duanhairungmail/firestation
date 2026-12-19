<script setup lang="ts">
import {ref,computed} from 'vue'
import {ElMessage,ElDialog} from 'element-plus'
import {useStation} from './store'
import {simulationDate} from './station'
import IoPanel from './IoPanel.vue'
const props=defineProps<{tab:string}>()
const s=useStation()
const draft=ref({...s.data.site??{name:'示范变电站',code:'DEMO-01',server:'',mqtt:'',user:''}})

const picture=ref(''),name=ref(''),images=computed(()=>s.data.images??[])
const dc=ref(false),alarms=ref(false),days=ref(7)
const voltage=computed(()=>dc.value?24.2:220+Math.sin(s.sample/3))
const readings=computed(()=>Array.from({length:days.value},(_,i)=>{
 const v=voltage.value+Math.sin(i)*.2
 return [simulationDate(new Date(s.now.getTime()-i*86400000)),v.toFixed(2),(1+i%4/10).toFixed(2),(v*(1+i%4/10)).toFixed(1),(1280-i*2.1).toFixed(1)]
}))
function save(){
 if(props.tab==='site')s.data.site={...draft.value}

 if(s.save())ElMessage.success('已保存，仅作用于本地模拟数据')
}
function upload(event:Event){
 const el=event.target as HTMLInputElement,file=el.files?.[0]
 if(!file)return
 el.value=''
 if(!['image/jpeg','image/png'].includes(file.type)||file.size>512000)return ElMessage.warning('请选择 500 KB 以内的 PNG 或 JPG')
 const reader=new FileReader()
 reader.onerror=()=>ElMessage.error('图片读取失败')
 reader.onload=()=>{
  const list=s.data.images??=[]
  list.push({id:crypto.randomUUID(),name:name.value.trim()||file.name,url:String(reader.result)})
  if(!s.save())list.pop()
  else name.value=''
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
<table><thead><tr><th>图片名称</th><th>图片文件</th><th>操作</th></tr></thead><tbody><tr v-for="(img,i) in images" :key="i"><td><input v-model="img.name" @change="s.save()"></td><td><img :src="img.url" height="60" @click="picture=img.url"></td><td><button @click="picture=img.url">查看图片</button><button class="red" :disabled="!!img.id&&s.data.devices.some(d=>d.mark?.plan===img.id)" @click="images.splice(i,1);s.save()">删除</button></td></tr></tbody></table><p v-if="!images.length">暂无数据</p></section>
<ElDialog title="图片查看" :model-value="!!picture" @close="picture=''"><img :src="picture" style="width:100%"></ElDialog>
</template>
<IoPanel v-else-if="tab==='io'"/>
<section v-else><div class="bar"><h2>电源管理</h2><button :class="{neutral:dc}" @click="dc=false">交流电源</button><button :class="{neutral:!dc}" @click="dc=true">直流电源</button><strong>当前电压　{{voltage.toFixed(1)}} V　　告警状态　正常</strong></div>
<div class="operations"><button :class="{neutral:alarms}" @click="alarms=false">数据查询</button><button :class="{neutral:!alarms}" @click="alarms=true">告警查询</button><select v-model="days"><option :value="7">最近一周</option><option :value="30">最近一个月</option><option :value="90">最近三个月</option></select></div>
<table v-if="!alarms"><thead><tr><th v-for="t in ['数据时间','电压（V）','电流（A）','有功功率（W）','组合有功总（kWh）']" :key="t">{{t}}</th></tr></thead><tbody><tr v-for="row in readings" :key="row[0]"><td v-for="(v,j) in row" :key="j">{{v}}</td></tr></tbody></table>
<table v-else><thead><tr><th>报警时间</th><th>报警信息</th><th>是否已确认</th></tr></thead><tbody><tr><td>{{simulationDate(new Date(s.now.getTime()-86400000)).slice(0,10)}} 08:12:00</td><td>{{dc?'直流':'交流'}}电源电压异常（模拟，已恢复）</td><td>已确认</td></tr></tbody></table></section>
</div></template>
