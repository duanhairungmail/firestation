<script setup lang="ts">
import {useCodes} from './displayCodes'
const {deviceCode}=useCodes()
import {computed,onUnmounted,ref} from 'vue'
import {labels,message,request,time,type Module,type Station} from './api'
import {inventory,type Inventory} from './network'
import PeripheralRef from './PeripheralRef.vue'
import {coil,objectName,signalName,status,type Peripheral,type Link,type Bindings} from './peripherals'

const props=defineProps<{item?:Peripheral,module:Module,links:Link[],station:Station}>()
const emit=defineEmits<{refresh:[]}>()
const editing=ref(0)
const signal=ref<Link['signal']>('alarm')
const selected=ref<string[]>([])
const config=ref<Bindings>()
const network=ref<Inventory>()
const preview=ref<Bindings>()
const busy=ref(false)
const note=ref('')
const error=ref('')
const controller=new AbortController()
onUnmounted(()=>controller.abort())
const key=(l:{deviceId:string,loop:number})=>l.deviceId+'/'+l.loop
const scoped=(links:Link[])=>links.filter(l=>l.channel===editing.value&&l.signal===signal.value)
const choices=computed(()=>network.value?.devices.flatMap(d=>[0,...d.loops.map(l=>l.loopNo)].map(n=>{
  const circuit=d.loops.find(l=>l.loopNo===n)
  return {deviceId:d.id,loop:n,enabled:d.enabled&&(!circuit||circuit.enabled),
    name:labels[d.module]+' · '+d.name+' · '+(n?n+' 路 '+(circuit?.alias||''):'整机')}
}))||[])
function restore() {
  selected.value=scoped(config.value?.links||[]).map(key)
  preview.value=undefined
  error.value=''
}
async function edit(n:number) {
  busy.value=true
  note.value=error.value=''
  try {
    const [devices,data]=await Promise.all([inventory(props.station.stationId,controller.signal),
      request<Bindings>('io/bindings',controller.signal)])
    network.value=devices
    config.value=data
    editing.value=n
    signal.value='alarm'
    restore()
  } catch(e){error.value=message(e)}
  finally{busy.value=false}
}
async function submit(save:boolean) {
  if(!config.value||!network.value||busy.value) return
  const body={revision:config.value.revision,networkRevision:network.value.revision,channel:editing.value,
    signal:signal.value,targets:choices.value.filter(c=>selected.value.includes(key(c))).map(({deviceId,loop})=>({deviceId,loop}))}
  busy.value=true
  error.value=''
  try {
    if(!save) {
      preview.value=await request<Bindings>('io/bindings/preview',controller.signal,'POST',body)
      return
    }
    const result=await request<Bindings>('io/bindings',controller.signal,'PUT',body)
    const check=await request<Bindings>('io/bindings',controller.signal)
    if(check.revision!==result.revision||JSON.stringify(check.links)!==JSON.stringify(result.links))
      throw new Error('保存后关系已变化，请重新读取核对')
    note.value='通道 '+editing.value+' 已保存并重读核对 · 版本 '+check.revision
    editing.value=0
    emit('refresh')
  } catch(e){error.value=message(e);preview.value=undefined}
  finally{busy.value=false}
}
const list=(links:Link[])=>scoped(links).map(objectName).join('、')||'未绑定'
const mapping=ref('申弘')
const points=computed(()=>mapping.value==='申弘'
  ? ['03 / 0x10','03 / 0x11','03 / 0x12','03 / 0x13','03 / 0x14']
  : ['04 / 0x03','04 / 0x02','04 / 0x04','03 / 0xEE','04 / 0x01'])
</script>

<template>
<div class="contacts" v-if="item">
  <div class="bar">
    <strong>{{item.deviceId}} · {{item.model}}</strong>
    <span :class="item.quality==='FRESH'?'green':'warning'">{{status(item)}}</span>
    <span>{{item.bus}} / 从站 {{item.slave}}</span>
    <span class="spacer"></span>
    <PeripheralRef v-if="!editing" :module="module" :item="item" @refresh="emit('refresh')"/>
  </div>
  <p v-if="error" role="alert">{{error}}</p><p v-if="note" class="green">{{note}}</p>
  <p v-if="item.view!=='bound'" class="warning">本模块尚未引用干接点，请在上方选择共享设备。</p>
  <template v-else>
    <p class="hint">四路模拟线圈 · D/A 型号与接线待核。开、关仅表示线圈读回，触点动作和下游反馈未知。</p>
    <div class="scroll" v-if="!editing">
      <table class="coils"><thead><tr><th>通道</th><th>线圈</th><th>绑定对象</th><th>最后有效时间</th><th>独立输入</th><th>下游反馈</th><th>站内关系</th></tr></thead>
        <tbody><tr v-for="n in 4" :key="n">
          <td>DO {{n}}</td><td data-label="线圈" :class="item.quality==='FRESH'?'blue':'warning'">{{coil(item,n)}}</td>
          <td data-label="绑定对象"><div v-for="l in links.filter(l=>l.channel===n)" :key="key(l)+l.signal">{{objectName(l)}} · {{signalName[l.signal]}}</div>
            <span v-if="!links.some(l=>l.channel===n)" class="muted">未绑定</span></td>
          <td data-label="最后有效">{{time(item.batch?.channels?.[n-1]?.coilAt??null)}}</td>
          <td data-label="独立输入">未采</td><td data-label="下游反馈">未知</td>
          <td><button :disabled="busy" @click="edit(n)">绑定通道 {{n}}</button></td>
        </tr></tbody>
      </table>
      <p class="muted">最近请求 {{time(item.lastAttemptAt)}}　公共读回批次 {{item.batch?.sampleId||'未采'}}</p>
    </div>
    <section v-else-if="config" class="panel">
      <div class="bar">
        <strong>通道 {{editing}} · 绑定对象</strong>
        <select aria-label="事件类型" v-model="signal" :disabled="busy||!!preview" @change="restore">
          <option value="alarm">告警</option><option value="fault">故障</option>
        </select>
        <span class="spacer"></span>
        <button :disabled="busy" @click="editing=0;error=''">取消</button>
        <button v-if="!preview" :disabled="busy" @click="submit(false)">预览绑定</button>
        <template v-else>
          <button :disabled="busy" @click="preview=undefined">继续编辑</button>
          <button class="active" :disabled="busy" @click="submit(true)">保存绑定</button>
        </template>
      </div>
      <p>仅替换通道 {{editing}} 的{{signalName[signal]}}关联。清空选择可解除关联，保存不会写线圈。</p>
      <div v-if="!preview" class="choices">
        <label v-for="c in choices" :key="key(c)">
          <input type="checkbox" v-model="selected" :value="key(c)" :disabled="busy||(!c.enabled&&!selected.includes(key(c)))">
          {{deviceCode(c.deviceId)}} · {{c.name}}{{c.enabled?'':'（停用）'}}
        </label>
      </div>
      <div v-else class="review"><p>当前　{{list(config.links)}}</p><strong>保存后　{{list(preview.links)}}</strong></div>
    </section>
    <details v-if="!editing">
      <summary>站端对外点位 · 离线预览</summary>
      <div class="bar"><button v-for="vendor in ['申弘','南瑞怡和']" :key="vendor" :class="{active:mapping===vendor}" @click="mapping=vendor">{{vendor}}</button></div>
      <small>极早期协议对照 · 实际对接样本待补。无电表、干接点或剩余电流转发依据，不发送信号。</small>
      <table><thead><tr><th>业务项</th><th>功能码 / 地址</th><th>站内来源</th></tr></thead><tbody>
        <tr v-for="(name,i) in ['报警级别','故障类型','工作状态','通信状态','热释离子数']" :key="i">
          <td>{{name}}</td><td>{{points[i]}}</td><td>{{['极早期级别事件','极早期故障位 · 位义待核','极早期工作状态字','采集时效 · 下辖设备顺序待核','S01 原始值'][i]}}</td>
        </tr>
      </tbody></table>
    </details>
  </template>
</div>
</template>
<style scoped>
.scroll{overflow:auto}
.scroll td{white-space:nowrap}
.contacts .hint{background:#112d49;border-left:3px solid #428ed2;padding:10px 14px;color:#b7d5eb}
.choices{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(320px,100%),1fr));gap:6px;max-height:34vh;overflow:auto}
.choices label{display:flex;align-items:center;padding:8px;gap:8px;border-radius:5px;background:#0c1d31;overflow-wrap:anywhere}
.choices input{width:16px;height:16px;flex:none}
.review{padding:10px;background:#143250;overflow-wrap:anywhere}
summary{cursor:pointer;color:#7bd2ff}
@media(max-width:1100px){
  .coils,.coils tr,.coils td{display:block}
  .coils thead{display:none}
  .coils tbody{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(260px,100%),1fr));gap:8px}
  .coils tr{background:#0d2037;border:1px solid #2b4966;border-radius:8px;position:relative;padding:6px}
  .coils td{white-space:normal;overflow-wrap:anywhere;padding:4px 8px;border:0}
  .coils td:first-child{font-size:1.1em;font-weight:600;margin-bottom:6px}
  .coils td:last-child{position:absolute;top:2px;right:4px}
  .coils td[data-label]::before{content:attr(data-label);color:#99bad5;display:inline-block;min-width:5.5em}
  .coils td div{display:inline-block;padding-right:6px}
  .scroll p{overflow-wrap:anywhere}
}
details{border-top:1px solid #284767;padding:14px 0}
</style>
