<script setup lang="ts">
import { computed, reactive } from 'vue'
import type {Module} from './api'
import { binding, gatewayCode, kinds, details, type Inventory, type Item, type Kind } from './network'

const props=defineProps<{simulation:boolean,data:Inventory,kind:Kind,module:Module,original?:Item,busy:boolean,stale:boolean,restore?:object}>()
const current=props.module==='current'
const emit=defineEmits<{save:[object],cancel:[],clear:[]}>()
const row=props.original
const kind=props.kind
const label=kinds[kind]
// 推荐第一个空闲地址，停用设备和剩余电流设备的地址也要避开。
const firstGateway=props.data.gateways.find(g=>g.busId)?.id||''
const occupied=new Set(props.data.devices.filter(d=>d.gatewayId===firstGateway).map(d=>d.slave))
const available=Array.from({length:247},(_,i)=>i+1).find(n=>!occupied.has(n))
const defaults={
  code:'',name:'',gatewayId:firstGateway,
  port:1,timeoutMs:props.data.timeoutMs,guardMs:props.data.guardMs,
  slave:available??1,enabled:props.simulation,location:'',manufacturer:'',model:'',owner:'',phone:'',
  siteAddress:'',remarks:'',sort:0
}
const draft=reactive({...defaults,...row})
const needsPort=row && 'key' in row && !row.busId
const locked=row && 'history' in row && row.history
function fields() {
  const {name,gatewayId,port,timeoutMs,guardMs,slave,enabled,location,manufacturer,model,owner,phone,siteAddress,remarks,sort}=draft
  if(kind==='gateways') return {name,port,timeoutMs,guardMs}
  return {module:props.module,name,gatewayId,slave,enabled,location,manufacturer,model,owner,phone,siteAddress,remarks,sort}
}
function values() { return {...fields(),code:draft.code} }
const before:Record<string,unknown>=values()
if(needsPort) Object.assign(draft,{port:1,timeoutMs:defaults.timeoutMs,guardMs:defaults.guardMs})
const dirty=computed(()=>JSON.stringify(before)!==JSON.stringify(values()))
// 冲突后只恢复本窗口改过的字段，其他值沿用刚读到的版本，仍需手动保存。
function changes() {
  const edited=Object.entries(values()).filter(([key,value])=>before[key]!==value)
  return Object.fromEntries(edited)
}
if(props.restore) Object.assign(draft,props.restore)
defineExpose({dirty,changes})
const warning=computed(()=>{
  if (props.data[kind].some(item=>item.id!==row?.id && item.code===draft.code)) return label+'编号已存在'
  if (!draft.name.trim() && draft.name) return '名称不能为空'
  if(kind==='devices') {
    if(!props.simulation && (!draft.model.trim() || /^sim-/i.test(draft.model.trim()))) return '请填写现场铭牌型号，禁止使用模拟型号'
    if(row && 'activeAlarm' in row && row.activeAlarm && !draft.enabled) return '设备有活动告警，恢复后请重新读取档案再停用'
    const used=props.data.devices.find(d=>d.id!==row?.id && d.gatewayId===draft.gatewayId && d.slave===draft.slave)
    if(used) return '从站地址已被 '+used.name+'（'+used.code+'）占用'
  }
  return ''
})
const preview=computed(()=>{
  if(kind==='gateways') return row && 'key' in row ? '网关 ID　'+row.id+'　·　修改编号或名称不会改变主题' : '保存后自动生成网关 ID 和 MQTT 订阅、发布主题'
  return draft.enabled ? '网关 '+gatewayCode(props.data,draft.gatewayId)+' / 从站 '+draft.slave+(current?' · C72、C00 · 六回路':' · S01、S14') : '停用后停止采集，保留原编号和历史'
})
function submit() {
  if (!props.busy && !props.stale && !warning.value && dirty.value) emit('save',values())
}
</script>
<template>
  <form @submit.prevent="submit" @input="emit('clear')" autocomplete="off">
    <div class="bar"><h3>{{row?'修改':'新增'}}{{label}}</h3><small v-if="kind==='devices'">{{current?'剩余电流 · 六回路 · CURRENT-RAW-R1':'极早期 · SMOKE-V15-R1'}}</small>
      <span class="spacer"></span>
      <button type="button" :disabled="busy" @click="emit('cancel')">取消</button>
      <button class="active" :disabled="busy || stale || !!warning || !dirty">{{busy?'保存中…':'保存'}}</button>
    </div>
    <fieldset :disabled="busy" class="net-fields">
      <label>{{label}}编号 *<input name="id" v-model.trim="draft.code" required maxlength="32" pattern="[A-Z0-9][A-Z0-9_\-]{0,31}" placeholder="大写字母、数字、短横线或下划线"></label>
      <label>{{label}}名称 *<input name="name" v-model.trim="draft.name" required maxlength="64"></label>
      <template v-if="kind==='gateways'">
        <label>串口号 *<input name="port" type="number" min="1" max="65535" required v-model.number="draft.port"></label>
        <label>响应超时（ms）<input name="timeoutMs" type="number" min="1" :max="data.expiryMs-1" required v-model.number="draft.timeoutMs"></label>
        <label>报文隔离时间（ms）<input name="guardMs" type="number" min="1" max="60000" required v-model.number="draft.guardMs"></label>
      </template>
      <template v-else>
        <label>所属网关 *<select name="gateway" required v-model="draft.gatewayId" :disabled="locked">
          <option value="" disabled>请选择已配置串口的网关</option>
          <option v-for="g in data.gateways" :key="g.id" :value="g.id" :disabled="!g.busId">{{g.code}} · {{g.name}} · {{g.busId?'串口 '+g.port:'待配置串口'}}</option>
        </select></label>
        <label>从站地址 *<input name="slave" type="number" min="1" max="247" required :disabled="locked" v-model.number="draft.slave"></label>
        <label>采集状态<select name="enabled" v-model="draft.enabled"><option :value="true">启用</option><option :value="false">停用</option></select></label>
        <label>排序号<input name="sort" type="number" min="0" max="999999" required v-model.number="draft.sort"></label>
        <label v-for="(title,key) in details" :key="key">{{title}}{{!simulation && key==='model'?' *':''}}<input :name="key" :required="!simulation && key==='model'" :maxlength="key==='phone'?32:key==='remarks'?256:100" v-model.trim="draft[key]"></label>
      </template>
    </fieldset>
    <p v-if="locked" class="warning">已有历史记录，所属网关和从站地址已锁定。</p>
    <p v-if="current && kind==='devices'" class="blue">{{row?'整机位置与每路位置分开维护，修改整机资料保留原六路。':'保存时自动建立 1～6 路，默认启用。随后可在「六回路管理」填写各路位置和别名。'}}</p>
    <p v-if="warning" role="alert">{{warning}}</p>
    <div class="net-preview"><small v-if="row">原配置　{{binding(data,row)}}</small>
      <div>{{kind==='gateways'?'主题预览':'计划预览'}}　{{preview}}</div>
    </div>
  </form>
</template>
<style scoped>
.net-fields{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(230px,100%),1fr));align-items:end;gap:10px 18px;border:0;margin:6px 0 14px;padding:0;min-width:0}
.net-fields label{color:#afcae6;font-size:.94em}
.net-fields input,.net-fields select{display:block;margin-top:5px;width:100%;height:38px;color:white}
.net-fields input:disabled,.net-fields select:disabled{color:#90a9c7;opacity:.85}
.net-preview{background:#0b2037;border-left:3px solid #41b6ff;padding:10px 14px;line-height:1.8;overflow-wrap:anywhere;color:#bfe3ff}
</style>
