<script setup lang="ts">
import {useCodes} from './displayCodes'
const {deviceCode}=useCodes()
import {computed, onUnmounted, ref, watch} from 'vue'
import {labels, message, request, time, type Module, type Station} from './api'
import {inventory, type Inventory} from './network'
import {alarmName, smokeLevels} from './operations'
import type {Preview, ReferenceState, Rule, Template} from './alarmConfig'
import ReferenceBar from './ReferenceBar.vue'

const props=defineProps<{station:Station,module:Module,initial?:string,loop:number,references:ReferenceState}>()
defineEmits<{parameters:[device?:string]}>()
const smoke=props.module==='smoke'
const controller=new AbortController()
onUnmounted(()=>controller.abort())
const {signal}=controller
const data=ref<Inventory>()
const templates=ref<Template[]>([])
const rules=ref<Rule[]>([])
const view=ref<'rules'|'templates'>('rules')
const filter=ref('')
const deviceFilter=ref('')
const busy=ref(false)
const error=ref('')
const notice=ref('')
const rule=ref<Rule>()
const template=ref<Template>()
const sample=ref(1)
const preview=ref<Preview>()
const editing=computed(()=>rule.value||template.value)
const devices=computed(()=>data.value?.devices.filter(d=>d.module===props.module)??[])
const target=computed(()=>devices.value.find(d=>d.id===rule.value?.deviceId))
const types=[...(smoke?['SMOKE_LEVEL','WORK_ABNORMAL']:['CURRENT_LIMIT']),...Array.from({length:16},(_,i)=>'FAULT_'+i)]
function label(type:string) {
  if(type==='SMOKE_LEVEL') return '报警级别'
  const name=alarmName({type,module:props.module})
  return type.startsWith('FAULT_') && smoke ? name+' · 位 '+type.slice(6) : name
}
const shownRules=computed(()=>rules.value.filter(r=>(!filter.value||r.type===filter.value)&&
  (!deviceFilter.value||deviceFilter.value===r.deviceId)))
const shownTemplates=computed(()=>templates.value.filter(t=>!filter.value||t.type===filter.value))
const binding=computed(()=>templates.value.find(t=>t.id===rule.value?.templateId))
const linked=(id:string)=>rules.value.filter(r=>r.templateId===id)
const scope=(r:Rule)=>r.loopNo?r.loopNo+' 路':'整机'
function condition(r:Rule) {
  if(r.type==='SMOKE_LEVEL') return '≥ '+smokeLevels[r.threshold-1]
  if(r.type==='WORK_ABNORMAL') return '工作异常且无独立故障'
  return r.loopNo?'回路越限位为 1':'故障位为 1'
}
const available=computed(()=>target.value?.enabled && (!rule.value?.loopNo ||
  target.value.loops.some(l=>l.loopNo===rule.value?.loopNo&&l.enabled)))
const changed=computed(()=>data.value && data.value.revision!==props.station.networkRevision)

function reset() {
  rule.value=undefined
  template.value=undefined
  preview.value=undefined
  error.value=notice.value=''
}
function canLeave() {
  return !busy.value && (!editing.value || window.confirm('放弃当前告警配置草稿？'))
}
defineExpose({canLeave})
function select(next:'rules'|'templates') {
  if(!canLeave()) return
  reset()
  view.value=next
}
async function load() {
  const [list,rs,ts]=await Promise.all([inventory(props.station.stationId,signal),
    request<Rule[]>('alarm-rules?module='+props.module,signal),
    request<Template[]>('alarm-templates?module='+props.module,signal)])
  if(!Array.isArray(rs)||!Array.isArray(ts)||rs.some(r=>r.module!==props.module||!types.includes(r.type)||
      !list.devices.some(d=>d.id===r.deviceId && d.module===r.module)||
      (r.templateId && !ts.some(t=>t.id===r.templateId && t.revision===r.templateRevision && t.type===r.type))))
    throw new Error('配置与设备或模板版本不一致，请重新读取')
  data.value=list
  rules.value=rs
  templates.value=ts
}
async function run(work:()=>Promise<void>) {
  if(busy.value) return
  busy.value=true
  error.value=notice.value=''
  try { await work() }
  catch(e) { error.value=message(e) }
  finally { busy.value=false }
}
function reload() {
  if(canLeave()) {
    reset()
    void run(load)
  }
}
if(props.station.alarmConfigEnabled) reload()

function editTemplate(row?:Template) {
  reset()
  const type=filter.value||types[0]
  template.value=row?{...row}:{module:props.module,type,id:'',revision:0,updatedAt:0,content:''}
}
function editRule(row?:Rule) {
  reset()
  const type=filter.value||types[0]
  const deviceId=deviceFilter.value||devices.value.find(d=>d.id===props.initial)?.id||devices.value[0]?.id||''
  rule.value=row?{...row}:{module:props.module,type,id:'',revision:0,updatedAt:0,deviceId,
    loopNo:type==='CURRENT_LIMIT'?props.loop:0,threshold:1,sound:true,enabled:true,templateId:null,templateRevision:0}
  sample.value=rule.value.threshold
}
function changeType() {
  if(!rule.value) return
  rule.value.loopNo=rule.value.type==='CURRENT_LIMIT'?props.loop:0
  rule.value.templateId=null
  rule.value.threshold=sample.value=1
}

// 样本按联调状态响应原字顺序生成。只上传到预览接口，正式告警仍由后端完整采样触发。
const words=computed(()=>{
  const raw=Array(smoke?4:6).fill(0) as number[]
  const r=rule.value
  if(!r || !sample.value) return raw
  if(r.type==='SMOKE_LEVEL') raw[2]=sample.value
  else if(r.type==='WORK_ABNORMAL') raw[3]=1
  else if(r.type==='CURRENT_LIMIT') raw[5]=1<<(r.loopNo-1)
  else raw[smoke?1:4]=1<<Number(r.type.slice(6))
  return raw
})
const payload=computed(()=>{
  const r=rule.value
  if(!r) return
  const {deviceId,module,type,revision,loopNo,threshold,sound,enabled,templateId}=r
  return {deviceId,module,type,revision,loopNo,threshold,sound,enabled,templateId,
    templateRevision:binding.value?.revision??0,networkRevision:data.value?.revision}
})
watch([payload,words],()=>{ preview.value=undefined },{flush:'sync'})
function simulate() {
  void run(async()=>{
    preview.value=undefined
    const result=await request<Preview>('alarm-rules/preview',signal,'POST',{...payload.value,words:words.value})
    if(typeof result.signal!=='string' || (result.signal && !result.policy)) throw new Error('预览结果无效，请重试')
    preview.value=result
  })
}
function save() {
  const row=editing.value
  if(!row || (rule.value&&(!preview.value||changed.value))) return
  const path=rule.value?'alarm-rules':'alarm-templates'
  const body=payload.value??{module:row.module,type:row.type,revision:row.revision,content:template.value?.content}
  void run(async()=>{
    const next=await request<Rule|Template>(path+(row.id?'/'+row.id:''),signal,row.id?'PUT':'POST',body)
    if(next.revision!==row.revision+1 || !next.id || (row.id && row.id!==next.id))
      throw new Error('保存结果待核对，请重新读取')
    reset()
    filter.value=deviceFilter.value=''
    notice.value='已保存 v'+next.revision+' · '+time(next.updatedAt).slice(0,19)
    await load()
  })
}
function remove(row:Rule|Template) {
  const isRule='deviceId' in row
  const title=isRule?deviceCode(row.deviceId)+' '+scope(row)+' '+label(row.type):row.content
  if(!window.confirm('确认删除「'+title+'」？')) return
  void run(async()=>{
    const path=(isRule?'alarm-rules/':'alarm-templates/')+row.id
    const result=await request<{removed:string}>(path,signal,'DELETE',{revision:row.revision})
    if(result.removed!==row.id) throw new Error('删除结果待核对，请重新读取')
    notice.value='已删除'
    await load()
  })
}
</script>
<template>
<div class="alarm-config">
  <p v-if="!station.alarmConfigEnabled" class="warning">站库尚未启用告警配置。请核对 08-alarm-config.sql 和运行账号权限后重启站端。</p>
  <template v-else>
    <div class="bar toolbar">
      <button :class="{active:view==='rules'}" @click="select('rules')">告警规则</button>
      <button :class="{active:view==='templates'}" @click="select('templates')">文案模板</button>
      <span class="spacer"></span>
      <button v-if="station.operationsEnabled" :disabled="busy" @click="$emit('parameters',rule?.deviceId||deviceFilter||initial)">设备阈值与延时</button>
      <button :disabled="busy" @click="reload">重新读取</button>
    </div>
    <p v-if="!station.operationsEnabled" class="warning">采集只读站可保存和预览配置。事件判定需启用模拟联调。</p>
    <p v-if="changed" class="warning">设备档案已变化，请重新读取后核对。</p>
    <p v-if="error" role="alert">{{error}}</p>
    <p v-if="notice" role="status" class="FRESH">{{notice}}</p>
    <p v-if="!data && busy">正在读取告警配置…</p>
    <fieldset v-if="data" :disabled="busy">
      <template v-if="!editing">
        <div v-if="view==='rules'" class="policy-box">
          <h3>{{labels[module]}} · 提示策略</h3>
          <p>有效设备告警始终记录。启用的规则决定新事件的文案和声音，停用或未配置时使用内置提示。已有事件沿用发生时的设置。</p>
          <ReferenceBar v-if="smoke" :references="references"/>
        </div>
        <p v-else>按模块和信号维护文案。修改后仅影响关联规则后续产生的事件。</p>
        <div class="bar">
          <select v-if="view==='rules'" aria-label="筛选规则设备" v-model="deviceFilter">
            <option value="">全部设备</option>
            <option v-for="d in devices" :key="d.id" :value="d.id">{{d.code}} · {{d.name}}</option>
          </select>
          <select aria-label="筛选信号类型" v-model="filter">
            <option value="">全部信号</option><option v-for="t in types" :key="t" :value="t">{{label(t)}}</option>
          </select>
          <span class="spacer"></span>
          <button v-if="view==='rules'" class="active" :disabled="!devices.length||changed" @click="editRule()">新增规则</button>
          <button v-else class="active" @click="editTemplate()">新增模板</button>
        </div>
        <div class="config-list" v-if="view==='rules'">
          <article v-for="r in shownRules" :key="r.id">
            <div><b>{{deviceCode(r.deviceId)}} · {{scope(r)}}</b><small>{{label(r.type)}} · {{condition(r)}}</small></div>
            <div><span :class="r.enabled?'FRESH':'warning'">{{r.enabled?'已启用':'已停用'}}</span> · v{{r.revision}}
              <small>{{r.enabled?(r.sound?'允许声音':'仅文字'):'内置提示'}}</small></div>
            <div>{{templates.find(t=>t.id===r.templateId)?.content||'内置文案'}}<small>{{time(r.updatedAt).slice(0,19)}}</small></div>
            <div class="bar"><button @click="editRule(r)">编辑</button><button :disabled="r.enabled" :title="r.enabled?'请先停用规则':''" @click="remove(r)">删除</button></div>
          </article>
          <p v-if="!shownRules.length" class="empty">{{devices.length?'没有匹配的自定义规则，未配置的设备使用内置提示。':'请先在设备管理中添加设备。'}}</p>
        </div>
        <div v-else class="config-list">
          <article v-for="t in shownTemplates" :key="t.id">
            <div><b>{{label(t.type)}}</b><small>版本 v{{t.revision}}</small></div>
            <div>关联 {{linked(t.id).length}} 条<small>{{[...new Set(linked(t.id).map(r=>deviceCode(r.deviceId)))].join('、')}}</small></div>
            <div>{{t.content}}<small>{{time(t.updatedAt).slice(0,19)}}</small></div>
            <div class="bar"><button @click="editTemplate(t)">编辑</button><button :disabled="!!linked(t.id).length" title="被规则或历史事件引用时不能删除" @click="remove(t)">删除</button></div>
          </article>
          <p class="empty" v-if="!shownTemplates.length">没有匹配的文案模板</p>
        </div>
      </template>

      <template v-else>
        <div class="bar"><h3>{{editing.id?'编辑':'新增'}}{{rule?'规则':'模板'}}</h3>
          <small>{{labels[module]}} · {{editing.id?'当前 v'+editing.revision:'待保存'}}</small>
        </div>
        <div v-if="template" class="policy-box">
          <label>信号类型 <select v-model="template.type" :disabled="!!template.id">
            <option v-for="t in types" :key="t" :value="t">{{label(t)}}</option>
          </select></label>
          <label>告警文案 <input aria-label="告警文案" v-model="template.content" maxlength="200" placeholder="例如 {设备} {范围} 发生 {信号}"></label>
          <small>最多 200 字，可使用 4 次占位符　{设备}　{范围}　{信号}　{{template.type==='SMOKE_LEVEL'?'{级别}':''}}</small>
          <p v-if="template.id">保存后影响 {{linked(template.id).length}} 条规则的新事件。</p>
        </div>
        <template v-if="rule">
          <div class="rule-grid">
            <label>作用设备<select aria-label="作用设备" :disabled="!!rule.id" v-model="rule.deviceId">
              <option v-for="d in devices" :key="d.id" :value="d.id">{{d.code}} · {{d.name}}{{d.enabled?'':'（停用）'}}</option>
            </select></label>
            <label>信号类型<select aria-label="规则信号" :disabled="!!rule.id" v-model="rule.type" @change="changeType">
              <option v-for="t in types" :key="t" :value="t">{{label(t)}}</option>
            </select></label>
            <label v-if="rule.type==='CURRENT_LIMIT'">本机回路<select aria-label="规则回路" :disabled="!!rule.id" v-model="rule.loopNo">
              <option v-for="l in target?.loops" :key="l.loopNo" :value="l.loopNo">{{l.loopNo}} 路 {{l.alias||l.location}}{{l.enabled?'':'（停用）'}}</option>
            </select></label>
            <label v-else-if="rule.type==='SMOKE_LEVEL'">提示门槛<select aria-label="提示门槛" v-model="rule.threshold">
              <option v-for="(name,i) in smokeLevels" :key="name" :value="i+1">{{name}}及以上</option>
            </select></label>
            <label v-else>作用范围<span>整机 · {{condition(rule)}}</span></label>
            <label>关联文案<select aria-label="关联文案" v-model="rule.templateId">
              <option :value="null">内置文案</option>
              <option v-for="t in templates.filter(x=>x.type===rule?.type)" :key="t.id" :value="t.id">v{{t.revision}} · {{t.content}}</option>
            </select></label>
          </div>
          <div class="bar rule-flags">
            <label><input type="checkbox" v-model="rule.enabled"> 启用规则</label>
            <label><input type="checkbox" v-model="rule.sound" :disabled="!rule.enabled"> 允许声音提示</label>
          </div>
          <p v-if="!available&&rule.enabled" class="warning">设备或回路已停用，请核对档案或停用规则。</p>
          <p v-else-if="!rule.enabled" class="warning">停用后恢复内置文案和声音策略。如需仅关闭声音，请保留启用并取消声音提示。</p>
          <p v-else>仅影响新事件。{{rule.type==='SMOKE_LEVEL'?'低于门槛仍记录设备告警，使用内置文案且不发声。':''}}声音还需在本机开启。</p>
          <div class="policy-box">
            <div class="bar toolbar"><h3>模拟样本</h3>
              <select v-model="sample" aria-label="预览样本">
                <option :value="0">正常</option>
                <template v-if="rule.type==='SMOKE_LEVEL'">
                  <option v-for="(name,i) in smokeLevels" :key="name" :value="i+1">{{name}}</option>
                </template>
                <option v-else :value="1">{{label(rule.type)}}</option>
              </select>
              <button :disabled="changed||(!available&&rule.enabled)" @click="simulate">预览规则</button>
              <small>仅预览，不记录或发声</small>
            </div>
            <small>{{deviceCode(rule.deviceId)}} · {{scope(rule)}} · 状态原字（十六进制）　<code>{{words.map(w=>w.toString(16).padStart(4,'0')).join(' ')}}</code></small>
            <p v-if="preview?.policy" class="preview-result">{{alarmName({module,type:preview.signal})}} · {{preview.policy.version}} · {{preview.policy.sound?'允许声音':'仅文字'}}　{{preview.policy.content||'内置文案'}}</p>
            <p v-else-if="preview" class="preview-result">样本未触发该信号，无告警提示。</p>
          </div>
        </template>
        <div class="bar"><span class="spacer"></span><button @click="reset">取消</button>
          <button class="active" :disabled="rule?(!preview||changed):!template?.content.trim()" @click="save">{{rule?'保存规则':'保存模板'}}</button>
        </div>
      </template>
    </fieldset>
  </template>
</div>
</template>
<style scoped>
.alarm-config .rule-flags{padding:2px 0;gap:24px}
.alarm-config .rule-flags label{display:flex;align-items:center;white-space:nowrap;gap:6px}
.alarm-config .rule-flags input{width:1.1em;height:1.1em;flex:none;margin:0;accent-color:#2099ed}
.alarm-config .toolbar{padding-top:0}
.alarm-config fieldset{margin:0;padding:0;border:0;min-width:0}
.alarm-config p{line-height:1.6;margin:.65em 0;overflow-wrap:anywhere}
.alarm-config select,.alarm-config input:not([type=checkbox]){max-width:100%;min-width:0;background:#0a1d33;border:1px solid #325578;border-radius:5px;padding:.43em .65em;color:#e6f5ff}
.alarm-config select:disabled{opacity:.75}
.policy-box{border:1px solid #2a4e71;border-radius:8px;padding:15px;background:#0e233c;color:#bcd1e8}
.policy-box .refrow{display:flex;align-items:center;flex-wrap:wrap;gap:12px}
.policy-box label,.rule-grid label{display:grid;gap:7px;margin-bottom:12px}
.rule-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:0 18px;color:#aec9e3}
.config-list article{display:grid;grid-template-columns:1.1fr .85fr 1.5fr auto;gap:12px;align-items:center;border-bottom:1px solid #264664;padding:8px 0;overflow-wrap:anywhere}
.config-list small{display:block;margin-top:5px;color:#a1bad3}
.preview-result{color:#89dfff}
@media(max-width:800px){
  .rule-grid{grid-template-columns:minmax(0,1fr)}
  .config-list article{grid-template-columns:1fr 1fr}
  .config-list .bar{justify-content:end}
}
</style>
