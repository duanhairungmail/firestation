<script setup lang="ts">
import {computed,onUnmounted,ref,shallowRef} from 'vue'
import {message,request,time,type Page} from './api'
import {downloadCsv} from './csv'

interface Entry {
  id:string,at:number,type:string,action:string,target:string,actor:string,status:number,requestId:string
}
const props=defineProps<{stationId:string}>()
const type=ref(''),start=ref(''),end=ref(''),keyword=ref('')
const busy=ref(false),error=ref(''),index=ref(0)
const page=shallowRef<Page<Entry>>()
const controller=new AbortController()
onUnmounted(()=>controller.abort())
const params=computed(()=>{
  const q=new URLSearchParams({limit:'10'})
  if(type.value) q.set('type',type.value)
  if(start.value) q.set('from',String(Date.parse(start.value+'T00:00:00+08:00')))
  if(end.value) q.set('to',String(Date.parse(end.value+'T00:00:00+08:00')+86400000))
  if(keyword.value.trim()) q.set('keyword',keyword.value.trim())
  return q.toString()
})
const applied=ref('')
const changed=computed(()=>params.value!==applied.value)
// 已看过的页只在当前对话框内保留，新增日志不会挤掉上一页末尾的行。
const pages:Page<Entry>[]=[]
let retryPage:number|undefined
async function query(target?:number) {
  if(busy.value) return
  error.value=''
  retryPage=target
  if(target===undefined) {
    pages.length=0
    index.value=0
    page.value=undefined
    if(start.value && end.value && start.value>end.value) {
      error.value='起始日期不能晚于结束日期'
      return
    }
    applied.value=params.value
    target=0
  }
  busy.value=true
  try {
    const cursor=pages[target-1]?.nextCursor
    const url='logs?'+applied.value+(cursor?'&cursor='+encodeURIComponent(cursor):'')
    const result=pages[target]??await request<Page<Entry>>(url,controller.signal)
    pages[target]=result
    index.value=target
    page.value=result
  } catch(e) {
    error.value=message(e)
  } finally {busy.value=false}
}
function reset() {
  type.value=start.value=end.value=keyword.value=''
  query()
}
function exportPage() {
  if(!page.value) return
  downloadCsv(props.stationId+'-站端日志-第'+(index.value+1)+'页.csv',[
    ['记录时间 (UTC+8)','类别','账号','操作或事件','目标','HTTP 状态','请求号或事件号'],
    ...page.value.items.map(e=>[time(e.at),e.type,e.actor,e.action,e.target,e.status||'—',e.requestId])
  ])
}
query()
</script>
<template>
<div class="station-logs">
  <div class="bar toolbar">
    <h3>运行与操作日志</h3><span class="spacer"></span>
    <button :disabled="busy||!page?.items.length||changed" @click="exportPage">导出本页 CSV</button>
  </div>
  <form class="bar filters" @submit.prevent="query()">
    <label>日志类别<select v-model="type" :disabled="busy"><option value="">全部类别</option><option>运行</option><option>操作</option></select></label>
    <label>起始日期<input v-model="start" type="date" min="1970-01-01" :disabled="busy"></label>
    <label>结束日期<input v-model="end" type="date" min="1970-01-01" :disabled="busy"></label>
    <label class="keyword">关键字<input v-model="keyword" :disabled="busy" maxlength="80" placeholder="操作、目标、状态码或请求号"></label>
    <button class="active" :disabled="busy">查询</button>
    <button type="button" :disabled="busy" @click="reset">重置</button>
  </form>
  <div v-if="error" class="bar" role="alert">{{error}}<button :disabled="busy" @click="query(changed?undefined:retryPage)">重试</button></div>
  <div v-if="busy" class="empty" role="status">正在查询日志…</div>
  <template v-else-if="page">
    <div v-if="changed" class="warning">筛选条件有修改，请点击查询更新结果。</div>
    <div v-if="!page.items.length" class="empty">没有匹配的日志</div>
    <template v-else>
      <div class="log-list">
        <table>
          <thead><tr><th>记录时间 ↓</th><th>类别</th><th>账号</th><th>操作或事件</th><th>目标</th><th>HTTP</th><th>请求号 / 事件号</th></tr></thead>
          <tbody><tr v-for="e in page.items" :key="e.id">
            <td><time>{{time(e.at).slice(0,19)}}</time></td>
            <td :class="e.type==='运行'?'blue':''">{{e.type}}</td><td>{{e.actor}}</td>
            <td>{{e.action}}</td><td>{{e.target}}</td>
            <td :class="e.status>=400?'hot':e.status?'FRESH':''">{{e.status||'—'}}</td>
            <td><code>{{e.requestId}}</code></td>
          </tr></tbody>
        </table>
      </div>
      <div class="bar"><small>第 {{index+1}} 页 · 本页 {{page.items.length}} 条</small>
        <span class="spacer"></span>
        <button :disabled="changed||!index" @click="query(index-1)">上一页</button>
        <button :disabled="changed||!page.nextCursor" @click="query(index+1)">下一页</button>
      </div>
    </template>
  </template>
  <p><small>含结束日期。HTTP 仅表示接口响应，设备动作结果请核对控制流水。采集异常按事件汇总。</small></p>
</div>
</template>
<style scoped>
.bar.filters{align-items:end;margin-bottom:8px}
.filters label{display:grid;gap:7px;color:#abc6e3;font-size:.94em}
.filters input,.filters select{min-width:0;height:36px;padding:6px 8px;border-radius:5px;background:#091d34;border:1px solid #335a80;color:#eaf6ff;color-scheme:dark}
.filters .keyword{flex:1;min-width:180px}
.log-list{overflow:auto;max-height:43vh;margin-top:8px}
.log-list th{position:sticky;top:0;background:#163354;z-index:1}
.log-list td,.log-list th{font-size:.9em;padding:6px;text-align:left}
.log-list td{white-space:normal;overflow-wrap:anywhere;max-width:14em}
.log-list td:nth-child(-n+3),.log-list th{white-space:nowrap}
.log-list td:last-child{max-width:none}
.log-list code{display:block;width:22em;max-width:100%;font-size:.92em;color:#aac6e2;user-select:all}
.log-list time{font-variant-numeric:tabular-nums}
</style>
