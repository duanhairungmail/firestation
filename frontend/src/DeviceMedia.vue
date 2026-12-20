<script setup lang="ts">
import {computed,ref} from 'vue'
import {ElDialog,ElMessage} from 'element-plus'
import {useStation} from './store'
import type {Device} from './station'
const props=defineProps<{device:Device,kind:string}>()
const s=useStation(),d=props.device
const emit=defineEmits<{close:[]}>()
const plans=computed(()=>s.data.images??[])
const current=ref(Math.max(0,plans.value.findIndex(p=>p.id===d.mark?.plan)))
const point=ref(d.mark?{x:d.mark.x,y:d.mark.y}:undefined)
const terminals=ref(d.terminals?.map(t=>({...t}))??[])
function addTerminal(){
 const no=Array.from({length:99},(_,i)=>i+1).find(i=>!terminals.value.some(t=>t.no===i))
 if(no)terminals.value.push({no,name:'终端 '+no,loop:1})
}
const name=ref(''),preview=ref('')
const pictures=ref(d.photos?.map(x=>({...x}))??[])
function mark(event:MouseEvent){
 const box=(event.currentTarget as HTMLElement).getBoundingClientRect()
 point.value={x:100*(event.clientX-box.left)/box.width,y:100*(event.clientY-box.top)/box.height}
}
function upload(e:Event){
 const el=e.target as HTMLInputElement,file=el.files?.[0]
 el.value=''
 if(!file)return
 if(!['image/png','image/jpeg'].includes(file.type)||file.size>512000)return ElMessage.warning('请选择 500 KB 以内的 PNG 或 JPG')
 const reader=new FileReader()
 reader.onload=()=>{pictures.value.push({name:name.value.trim()||file.name,url:String(reader.result)});name.value=''}
 reader.onerror=()=>ElMessage.error('图片读取失败')
 reader.readAsDataURL(file)
}
async function save(){
 if(props.kind==='terminals'){
  const numbers=new Set(terminals.value.map(t=>t.no))
  if(numbers.size!==terminals.value.length||terminals.value.some(t=>!t.name.trim()||t.loop>6||![t.no,t.loop].every(n=>Number.isInteger(n)&&n>=1&&n<=99)))return ElMessage.warning('名称必填，编号须为 1–99，回路须为 1–6 且终端编号不可重复')
 }else if(props.kind==='photos'&&pictures.value.some(p=>!p.name.trim()))return ElMessage.warning('图片名称不能为空')
 if(props.kind==='map'&&!plans.value[current.value])return
 const action=props.kind==='map'?'设备定位':props.kind==='terminals'?'终端设置':'安装图片'
 const ok=await s.save(action,d.name,station=>{
  const device=station.devices.find(item=>item.id===d.id)!
  if(props.kind==='terminals')device.terminals=terminals.value
  else if(props.kind==='map'){
   const plan=station.images![current.value]
   plan.id??=crypto.randomUUID()
   device.mark=point.value?{plan:plan.id,...point.value}:undefined
  }else device.photos=pictures.value
 })
 if(!ok)return
 ElMessage.success('保存成功');emit('close')
}
</script>
<template>
<ElDialog :model-value="true" @close="emit('close')" :title="(kind==='map'?'在平面图上定位':kind==='terminals'?'设备终端列表':'安装图片列表')+' · '+d.name" width="min(860px,90vw)" :close-on-click-modal="false">
<template v-if="kind==='terminals'">
<button @click="addTerminal" :disabled="terminals.length>=99">新增终端</button>
<table><thead><tr><th>终端编号</th><th>终端名称</th><th>回路编号</th><th>操作</th></tr></thead>
<tbody><tr v-for="(row,i) in terminals" :key="i"><td><input type="number" min="1" max="99" v-model.number="row.no"></td><td><input v-model.trim="row.name" maxlength="50"></td><td><input type="number" min="1" max="99" v-model.number="row.loop"></td><td><button class="red" @click="terminals.splice(i,1)">删除</button></td></tr></tbody></table>
</template>
<template v-else-if="kind==='map'">
<p v-if="!plans.length">请先在站点信息中新增平面图。</p>
<template v-else><div class="operations"><select v-model="current" @change="point=undefined"><option v-for="(img,i) in plans" :key="i" :value="i">{{img.name}}</option></select>点击图片添加或移动位置标记<button class="neutral" @click="point=undefined">清除标记</button></div>
<div class="plan" @click="mark"><img :src="plans[current].url" :alt="plans[current].name"><span v-if="point" :style="{left:point.x+'%',top:point.y+'%'}" :title="d.name"></span></div></template>
</template>
<template v-else><div class="operations"><input v-model="name" placeholder="图片名称"><label class="upload">新增安装图片<input hidden type="file" accept="image/jpeg,image/png" @change="upload"></label><small>PNG / JPG ≤ 500 KB</small></div>
<div class="operations photo" v-for="(pic,i) in pictures" :key="i"><img height="54" :src="pic.url" :alt="pic.name"><input v-model="pic.name"><button @click="preview=pic.url">查看图片</button><button class="red" @click="pictures.splice(i,1)">删除</button></div>
<ElDialog title="图片查看" :model-value="!!preview" @close="preview=''"><img :src="preview" style="width:100%"></ElDialog>
</template>
<template #footer><button class="neutral" @click="emit('close')">取消</button> <button :disabled="kind==='map'&&!plans.length" @click="save">保存</button></template>
</ElDialog>
</template>
