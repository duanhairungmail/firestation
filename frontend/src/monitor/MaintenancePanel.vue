<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { message, pageOptions, refreshOptions, request, time, type Display, type Station } from './api'

const props=defineProps<{station:Station,mode:'settings'|'maintenance'}>()
const emit=defineEmits<{display:[Display], navigate:['maintenance'|'audit'|'users']}>()
const categories={measurements:'测量批次',alarms:'告警事件',logs:'运行与操作日志'}
type Key=keyof typeof categories
type Policy=Record<Key,number>
type Settings={stationId:string,version:number,display:Display,policy:Policy,updatedAt:number,periodMs:number,expiryMs:number}
type Impact={key:Key,oldDate:string,newDate:string,total:number,affected:number,earliest:number|null}
type Preview={day:string,items:Impact[],proof:string}
const maintenance=props.mode==='maintenance'
const path=maintenance?'retention':'settings'
const saved=ref<Settings>()
const display=ref<Display>()
const policy=ref<Policy>()
const preview=ref<Preview>()
const busy=ref(false),saving=ref(false)
const error=ref(''),notice=ref('')
const controller=new AbortController()
onUnmounted(()=>controller.abort())
const keys=Object.keys(categories) as Key[]
function sameDisplay(a:Display,b:Display) {
  return a.view===b.view && a.refreshSeconds===b.refreshSeconds && a.smokeSize===b.smokeSize && a.currentSize===b.currentSize
}
const dirty=computed(()=>!!saved.value && (maintenance
  ? keys.some(k=>policy.value?.[k]!==saved.value!.policy[k])
  : !sameDisplay(display.value!,saved.value.display)))
function canLeave() {
  return !saving.value && (!dirty.value || window.confirm('放弃尚未保存的修改？'))
}
defineExpose({canLeave})
watch([policy,display],()=>{
  preview.value=undefined
  error.value=notice.value=''
},{deep:true,flush:'sync'})

function accept(value:Settings) {
  if(value.stationId!==props.station.stationId) throw new Error('站点已变化，请重新登录')
  saved.value=value
  display.value={...value.display}
  policy.value={...value.policy}
}
async function run(action:'read'|'preview'|'save') {
  if(busy.value || (action==='read' && !canLeave())) return
  busy.value=true
  saving.value=action==='save'
  error.value=notice.value=''
  const signal=controller.signal
  let submitted=false
  try {
    if(action==='read') {
      accept(await request<Settings>(path,signal))
      return
    }
    if(!saved.value || !policy.value || !display.value) return
    const {stationId,version}=saved.value
    const body={stationId,version,...(maintenance?policy.value:display.value)}
    if(action==='preview') {
      preview.value=await request<Preview>('retention/preview',signal,'POST',body)
      return
    }
    if(maintenance && !preview.value) throw new Error('请先预览影响')
    const result=await request<Settings>(path,signal,'PUT',maintenance?{...body,proof:preview.value!.proof}:body)
    submitted=true
    // 必须重读同一版本；别人随后提交的值不能当作本次保存成功的凭据。
    const check=await request<Settings>(path,signal)
    if(check.version!==version+1 || check.version!==result.version ||
       (maintenance ? keys.some(k=>check.policy[k]!==policy.value![k])
        : !sameDisplay(check.display,display.value))) throw new Error('版本或设置值已变化，请重新读取')
    accept(check)
    if(!maintenance) emit('display',check.display)
    notice.value=maintenance?'保留策略已保存并核对，未删除数据。':'首页设置已保存并应用到本窗口。'
  } catch(e) {
    preview.value=undefined
    error.value=(submitted?'已提交，重读未核实。':'')+message(e)
  } finally { busy.value=saving.value=false }
}
run('read')
</script>

<template>
<div class="maintenance-panel">
  <div class="bar toolbar">
    <h3>{{maintenance?'数据保留策略':'首页默认设置'}}</h3>
    <small v-if="saved">v{{saved.version}} · {{saved.updatedAt?time(saved.updatedAt).slice(0,19):'初始设置'}}</small>
    <span class="spacer"></span>
    <button :disabled="busy" @click="run('read')">重新读取</button>
  </div>
  <div v-if="busy" role="status" class="muted">{{saving?'正在保存并核对…':'正在读取站端数据…'}}</div>
  <p v-if="error" role="alert">{{error}}</p>
  <p v-if="notice" role="status" class="FRESH">{{notice}}</p>
  <template v-if="saved && display && policy">
    <template v-if="!maintenance">
      <form @submit.prevent="run('save')">
        <div class="defaults">
          <label>默认视图<select v-model="display.view" :disabled="busy"><option value="cards">监测卡片</option><option value="list">设备台账</option></select></label>
          <label>首页刷新间隔<select v-model.number="display.refreshSeconds" :disabled="busy">
            <option v-for="n in refreshOptions" :key="n" :value="n">{{n}} 秒</option></select></label>
          <label v-if="station.modules.includes('smoke')">极早期每页台数<select v-model.number="display.smokeSize" :disabled="busy">
            <option v-for="n in pageOptions" :key="n" :value="n">{{n}} 台</option></select></label>
          <label v-if="station.modules.includes('current')">剩余电流每页台数<select v-model.number="display.currentSize" :disabled="busy">
            <option v-for="n in pageOptions" :key="n" :value="n">{{n}} 台</option></select></label>
        </div>
        <div class="bar"><button class="active" :disabled="busy||!dirty">保存设置</button>
          <small>本窗口立即应用，其他窗口下次登录生效。1024×768 屏幕登录时每页最多 4 台，可在首页临时调整。</small>
        </div>
      </form>
      <div class="panel">
        <div class="bar"><strong>采集任务</strong><small>站端启动配置 · 只读</small></div>
        <div class="metrics">
          <div>采集周期<b>{{saved.periodMs}} ms</b></div>
          <div>样本有效期<b>{{saved.expiryMs}} ms</b></div>
          <div>探测器采集区块<b>{{station.plans.length}} 个</b></div>
        </div>
        <small>首页刷新间隔只控制数据展示，不改变设备采集周期。</small>
      </div>
      <div class="bar"><h3>数据保留</h3>
        <small v-for="k in keys" :key="k">{{categories[k]}} {{policy[k]}} 个月</small>
        <span class="spacer"></span>
        <button @click="emit('navigate','users')">用户管理</button>
        <button @click="emit('navigate','maintenance')">查看数据维护</button>
        <button @click="emit('navigate','audit')">查看日志</button>
      </div>
    </template>
    <form v-else @submit.prevent="run(preview?'save':'preview')">
      <p class="muted">按站端日期回推整月，含保留起始日。可填 1～1200 个月。保存策略不会清理或恢复历史数据。</p>
      <div class="metrics">
        <label v-for="k in keys" :key="k">{{categories[k]}}
          <span><input v-model.number="policy[k]" type="number" min="1" max="1200" step="1" required :aria-label="categories[k]+'保留月数'" :disabled="busy"> 个月</span>
          <small>已保存 {{saved.policy[k]}} 个月</small>
        </label>
      </div>
      <div class="bar">
        <button class="active" :disabled="busy || (!!preview && !dirty)">{{preview?'确认保存':'预览影响'}}</button>
        <button v-if="preview" type="button" :disabled="busy" @click="preview=undefined">取消预览</button>
        <button v-if="dirty" type="button" :disabled="busy" @click="policy={...saved.policy}">撤销修改</button>
        <span class="spacer"></span>
        <button type="button" @click="emit('navigate','audit')">查看日志</button>
      </div>
      <template v-if="preview">
        <div class="bar"><strong>影响预览</strong><small>基准日 {{preview.day}} · 区间不含结束日</small></div>
        <div class="wide"><table>
          <thead><tr><th>类别</th><th>现存数量</th><th>最早日期</th><th>新保留起始日</th><th>变化区间</th><th>区间内数量</th></tr></thead>
          <tbody><tr v-for="row in preview.items" :key="row.key">
            <td>{{categories[row.key]}}</td><td>{{row.total}}</td><td>{{time(row.earliest).slice(0,10)}}</td>
            <td>{{row.newDate}}</td>
            <td v-if="row.oldDate===row.newDate">不变</td>
            <td v-else-if="row.oldDate<row.newDate" class="warning">缩短 · {{row.oldDate}} 至 {{row.newDate}}</td>
            <td v-else class="blue">延长 · {{row.newDate}} 至 {{row.oldDate}}</td>
            <td>{{row.affected}}</td>
          </tr></tbody>
        </table></div>
        <p class="muted">测量按接收时间，告警按发生时间，日志按记录时间统计。数量包含外设数据，仅供核对。</p>
      </template>
      <p v-else class="muted">点击「预览影响」可核对各类数据的现存数量、最早日期和变化区间。</p>
    </form>
  </template>
</div>
</template>

<style scoped>
.maintenance-panel{margin-bottom:18px}
.metrics,.defaults{display:grid;gap:12px;margin:8px 0 16px;grid-template-columns:repeat(auto-fit,minmax(180px,1fr))}
.defaults{grid-template-columns:repeat(auto-fit,minmax(min(300px,100%),1fr))}
.metrics>*,.defaults label{display:grid;gap:10px;color:#abc7e3}
.metrics>*{padding:15px 16px;border:1px solid #254666;border-radius:8px;background:#0b1f36}
.metrics b{font-size:1.28em;color:#ecf7ff;font-variant-numeric:tabular-nums}
.metrics input,.defaults select{background:#081a2e;color:#eff8ff;border:1px solid #355e83;border-radius:5px;padding:9px 12px;height:auto}
.metrics input{width:7em;font-size:1.12em}
.panel{margin-top:14px}
@media(min-width:1100px) and (max-height:820px){
  .defaults{gap:10px;margin-bottom:6px}
  .panel{padding:4px 14px 10px;margin:6px 0}
  .panel .metrics{margin:2px 0 8px}
  .panel .metrics>div{padding:10px;gap:5px}
}
.wide{overflow:auto}
.wide td,.wide th{white-space:nowrap;font-size:.91em;padding:10px 7px}
.muted{line-height:1.7}
</style>
