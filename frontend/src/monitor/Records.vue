<script setup lang="ts">
import {useCodes} from './displayCodes'
const {deviceCode}=useCodes()
import { computed, defineAsyncComponent, onUnmounted, ref, shallowRef, watch } from 'vue'
import { devicePath, labels, message, request, time, type Frame, type Point } from './api'
import { csvRows, downloadCsv, downloadParts } from './csv'
import { blockFor, csvData, display, fetchPage, header, invalid, loops, options, project, qualityText,
  queryFor, scan, summary, titles, windowStart, type Row, type Snapshot } from './history'

const Trend = defineAsyncComponent(() => import('../Trend.vue'))
const props = defineProps<{device:string, target:'frames'|{block:string,point:Pick<Point,'metric'|'scopeNo'>},serverOffset:number}>()
const target = props.target==='frames' ? null : props.target
const current = target?.block.startsWith('C')
const key = ref(target?.point.metric??'')
const block = computed(()=>blockFor(key.value))
const loop = ref(target?.point.scopeNo||1)
const plotLoop = ref(loop.value)
const from = ref('')
const to = ref('')
const days = ref(false)
const frames = ref<Frame[]>([])
const shortcuts = [[1,'近 1 小时'],[6,'近 6 小时'],[12,'近 12 小时'],[24,'近 24 小时'],
  [168,'近一周'],[-1,'近一个月'],[-3,'近三个月']] as const
const preset = ref(0)
const pageSize = 20
const rows = shallowRef<Row[]>([])
const snapshot = shallowRef<Snapshot>()
const query = computed(()=>snapshot.value?.query)
const cursors = ref<string[]>([])
const next = ref('')
const busy = ref(false)
const error = ref('')
const full = shallowRef<ReturnType<typeof summary>>()
const task = ref('')
const progress = ref(0)
const notice = ref('')
const failure = ref('')
const selected = shallowRef<Row>()
const dialog = ref<HTMLDialogElement>()
let controller:AbortController|undefined

const local = shallowRef<ReturnType<typeof summary>>()
const analysis = computed(()=>full.value??local.value)
const whole = computed(()=>!!full.value || (snapshot.value?.total??0)<=pageSize)
const stats = computed(()=>analysis.value?.stats.filter(s=>!s.scope || s.scope===(loop.value||plotLoop.value))??[])
const plot = computed(()=>analysis.value?.plot.filter(p=>!p.scope || p.scope===(loop.value||plotLoop.value)).reverse()??[])
const points = computed(()=>plot.value.map(p=>[p.stamp,...p.values]))
const title = computed(()=>titles[key.value])
const multi = computed(()=>query.value && query.value.metrics.length>1)
const all = computed(()=>block.value==='C72' && loop.value===0)

function cancel() {
  controller?.abort()
  task.value=notice.value=failure.value=''
  busy.value=false
}
function clear() {
  cancel()
  snapshot.value=full.value=local.value=selected.value=undefined
  rows.value=[]
  cursors.value=[]
  error.value=next.value=''
}
watch([from,to],()=>{preset.value=0;clear()},{flush:'sync'})
onUnmounted(cancel)

async function load(stack:string[]=[]) {
  const existing=stack.length?snapshot.value:undefined
  if (!existing) clear()
  else cancel()
  controller=new AbortController()
  const signal=controller.signal
  busy.value=true
  error.value=''
  try {
    if (!target) {
      const result=await request<Frame[]>(devicePath(props.device)+'frames',signal)
      if (!signal.aborted) frames.value=result
      return
    }
    const q=existing?.query??queryFor(props.device,key.value,loop.value,from.value,to.value,days.value)
    const page=await fetchPage(q,stack.at(-1)??'',pageSize,signal)
    if (signal.aborted) return
    const snap=existing??{query:q,total:page.totalBatches!,first:page.firstCursor!}
    if (!snap.first || !Number.isSafeInteger(snap.total) || snap.total<0) throw new Error(invalid)
    const path=existing?stack:[snap.first]
    const result=project(snap,page,(path.length-1)*pageSize,pageSize)
    const pageStats=summary(q,page.items.length)
    pageStats.add(result,0)
    local.value=pageStats
    snapshot.value=snap
    rows.value=result
    cursors.value=path
    next.value=page.nextCursor??''
  } catch(e) {
    if (!signal.aborted) {
      clear()
      error.value=message(e)
    }
  } finally {
    if (!signal.aborted) busy.value=false
  }
}
function recent(value:number) {
  const end=Math.floor((props.serverOffset+performance.now())/1000)*1000+1000
  days.value=false
  from.value=time(windowStart(end,value)).replace(' ','T')
  to.value=time(end).replace(' ','T')
  preset.value=value
  load()
}
function switchRange() {
  if (days.value) {
    if (from.value) from.value+='T00:00'
    if (to.value) to.value=time(Date.parse(to.value+'T00:00+08:00')+86400000).replace(' ','T')
  } else {
    from.value=from.value.slice(0,10)
    if (to.value) to.value=time(Date.parse(to.value+'+08:00')-1).slice(0,10)
  }
  days.value=!days.value
}
watch([key,loop],()=>{
  if (loop.value) plotLoop.value=loop.value
  load()
})
function filename(q:Snapshot['query'],suffix:string) {
  const scope=q.block==='C72'?(q.scopes.length===1?q.scopes[0]+'路-':'六路-'):''
  return deviceCode(q.device)+'-'+scope+titles[q.key]+'-'+time(q.begin).slice(0,10)+'-'+suffix+'.csv'
}
function exportPage() {
  const q=query.value!
  const range='第'+cursors.value.length+'页'
  downloadCsv(filename(q,range),[header(q),...csvData(q,rows.value,range,deviceCode(q.device))])
}
// 重新沿原快照读取，核对总批数与点位后才生成下载。取消或离开页面时丢弃未完成的内容。
async function run(exporting:boolean) {
  const snap=snapshot.value!
  const q=snap.query
  cancel()
  controller=new AbortController()
  const signal=controller.signal
  task.value=exporting?'导出':'统计'
  progress.value=0
  const result=summary(q,snap.total)
  const parts:BlobPart[]=[csvRows([header(q)])]
  try {
    await scan(snap,signal,(chunk,offset)=>{
      result.add(chunk,offset)
      if (exporting) parts.push(new Blob(['\r\n',csvRows(csvData(q,chunk,'完整区间',deviceCode(q.device)))]))
      progress.value=offset+chunk.length/q.scopes.length
    })
    signal.throwIfAborted()
    full.value=result
    if (exporting) {
      downloadParts(filename(q,'完整区间'),parts)
      notice.value='已请求下载 '+snap.total+' 批，共 '+snap.total*q.scopes.length+' 行明细'
    }
  } catch(e) {
    if (!signal.aborted) failure.value=task.value+'失败，'+message(e)
  } finally {
    if (!signal.aborted) task.value=''
  }
}
function inspect(row:Row) {
  selected.value=row
  dialog.value?.showModal()
}
if (target) recent(24)
else load()
</script>

<template>
<section class="panel" id="records">
  <template v-if="target">
    <div class="bar heading">
      <h3>{{title}}</h3>
      <span>{{block}} · {{block==='C72' ? (loop ? loop+' 路' : '六路') : '整机'}} · UTC+8</span>
      <span class="spacer"></span>
      <button :disabled="busy || !rows.length || !!task" @click="exportPage">导出本页 CSV</button>
      <button class="active" :disabled="busy || !rows.length || !!task" @click="run(true)">导出完整区间 CSV</button>
    </div>
    <form @submit.prevent="load()">
      <div class="bar filters">
        <select v-model="key" aria-label="历史指标">
          <option v-for="k in current?options.current:options.smoke" :key="k" :value="k">{{titles[k]}}</option>
        </select>
        <select v-if="block==='C72'" v-model.number="loop" aria-label="历史回路">
          <option :value="0">全部回路</option><option v-for="n in loops" :key="n" :value="n">{{n}} 路</option>
        </select>
        <button type="button" :aria-pressed="days" :class="{active:days}" @click="switchRange">按整日</button>
        <label>{{days?'起始日':'起点'}} <input :type="days?'date':'datetime-local'" :step="days?1:1" v-model="from" required></label>
        <label>{{days?'结束日（含）':'终点（不含）'}} <input :type="days?'date':'datetime-local'" :step="days?1:1" v-model="to" required></label>
        <button class="active" :disabled="busy">查询</button>
      </div>
      <div class="bar presets">
        <button v-for="[n,label] in shortcuts" :key="n" type="button" :class="{active:preset===n}" @click="recent(n)">{{label}}</button>
      </div>
    </form>
  </template>
  <h3 v-else>最近 50 批原帧</h3>
  <p v-if="busy" role="status">正在查询…</p>
  <div v-else-if="error" role="alert">{{error}} <button @click="load()">重新查询</button></div>
  <template v-else-if="!target">
    <table v-if="frames.length"><thead><tr><th>采集时间</th><th>区块</th><th>批次</th><th>原帧 Base64</th></tr></thead>
      <tbody><tr v-for="f in frames" :key="f.sampleId"><td>{{time(f.receivedAt)}}</td><td>{{f.block}}</td><td>{{f.sampleId}}</td><td class="frame">{{f.rawFrame}}</td></tr></tbody>
    </table>
    <p v-else>暂无原帧</p>
  </template>
  <template v-else-if="snapshot && query && rows.length">
    <div class="bar scope">
      <strong>{{whole?'区间':'本页'}}趋势与统计</strong>
      <span>共 {{snapshot.total}} 批</span>
      <select v-if="all" v-model.number="plotLoop" aria-label="统计回路">
        <option v-for="n in loops" :key="n" :value="n">查看第 {{n}} 路</option>
      </select>
      <button v-if="!whole && !task" @click="run(false)">统计完整区间</button>
      <button v-if="full && snapshot.total>pageSize && !task" @click="full=undefined">仅看本页</button>
      <span class="spacer"></span>
      <span v-if="task" role="status">{{task}}中 {{progress}} / {{snapshot.total}} 批</span>
      <button v-if="task" @click="cancel">取消</button>
      <span v-if="notice" role="status">{{notice}}</span>
      <span v-if="failure" role="alert">{{failure}}</span>
    </div>
    <div class="metrics">
      <div v-for="s in stats" :key="s.metric">
        <b>{{labels[s.metric]}}</b>
        <span>有效 {{s.valid}}　缺测 {{s.missing}}　待核 {{s.excluded}}</span>
        <span v-if="s.valid">最低 {{s.min}}　最高 {{s.max}}　均值 {{+(s.sum/s.valid).toFixed(6)}} {{s.unit}}</span>
      </div>
    </div>
    <small v-if="current" class="warning">按无符号原始字绘图。倍率、单位及状态位待核，旧版与协议对照不计入工程量统计。</small>
    <small v-if="analysis && analysis.stride>1">趋势每 {{analysis.stride}} 批显示一点并保留首尾，统计与导出覆盖完整区间。</small>
    <Trend :key="key+':'+loop+':'+plotLoop+':'+whole+':'+(whole?0:cursors.length)" :labels="query.metrics.map(m=>labels[m])"
      :rows="points" :unit="current?'原始字':stats[0]?.unit||''" :details="plot" samples/>
    <div class="bar pager-row">
      <strong>批次明细</strong><span>每页 {{pageSize}} 批 · 最新在前</span>
      <span class="spacer"></span>
      <button :disabled="!!task || cursors.length===1" @click="load(cursors.slice(0,-1))">上一页</button>
      第 {{cursors.length}} 页 / 共 {{Math.ceil(snapshot.total/pageSize)}} 页
      <button :disabled="!!task || !next" @click="load([...cursors,next])">下一页</button>
    </div>
    <div class="data-scroll">
      <table><thead><tr>
        <th>采集时间 (UTC+8)</th><th v-if="all">回路</th>
        <template v-if="multi"><th v-for="m in query.metrics" :key="m">{{labels[m]}} · 原始字</th></template>
        <template v-else><th>原始字</th>
          <template v-if="block==='C72'"><th>旧版值</th><th>旧版单位</th><th>协议对照</th></template>
          <th v-else-if="block==='C00'">十六进制</th>
          <template v-else><th>读数</th><th>单位</th></template>
        </template>
        <th>批次</th><th>规则</th><th>质量</th><th>地址与原始字</th>
      </tr></thead>
      <tbody><tr v-for="r in rows" :key="r.batch.sampleId+'-'+r.scope">
        <td>{{time(r.batch.receivedAt)}}</td><td v-if="all">{{r.scope}} 路</td>
        <template v-if="multi"><td v-for="p in r.points" :key="p.metric" :title="qualityText(p)">{{p.raw??'—'}}</td></template>
        <template v-else>
          <td>{{r.points[0].raw??'—'}}</td>
          <template v-if="block==='C72'"><td>{{r.points[0].legacyValue??'—'}}</td><td>{{r.points[0].legacyUnit??'—'}}</td><td>{{r.points[0].protocolValue??'—'}}</td></template>
          <td v-else-if="block==='C00'">{{r.points[0].hex??'—'}}</td>
          <template v-else><td>{{display(r.points[0])??'—'}}</td><td>{{r.points[0].unit}}</td></template>
        </template>
        <td><button class="batch" :title="r.batch.sampleId??''" @click="inspect(r)">{{r.batch.sampleId}}</button></td>
        <td>{{r.batch.ruleVersion}}</td><td>{{[...new Set(r.points.map(qualityText))].join(' / ')}}</td><td>{{r.words}}</td>
      </tr></tbody></table>
    </div>
    <dialog ref="dialog" @close="selected=undefined">
      <template v-if="selected">
        <div class="bar"><h3>批次核对 · {{deviceCode(device)}} {{selected.scope?selected.scope+' 路':''}}</h3>
          <span class="spacer"></span><button @click="dialog?.close()">关闭</button></div>
        <p>{{time(selected.batch.receivedAt)}} · {{block}} · {{selected.batch.ruleVersion}}</p>
        <p>批次 {{selected.batch.sampleId}}<br>采集请求 {{selected.batch.requestId}}<br>地址与原始字 {{selected.words}}</p>
        <div v-for="p in selected.points" :key="p.metric" class="check">
          <b>{{labels[p.metric]}} · {{qualityText(p)}}</b>　原始字 {{p.raw??'—'}} {{p.hex}}
          <span v-if="p.quality==='VALID'">　读数 {{p.value}} {{p.unit}}</span>
          <p v-if="block==='C72'">旧版有符号字 {{p.legacyShort??'—'}}　旧版值 {{p.legacyValue??'—'}} {{p.legacyUnit}}　协议对照 {{p.protocolValue??'—'}}</p>
          <p>{{p.source}}</p>
        </div>
      </template>
    </dialog>
  </template>
  <p v-else>{{snapshot?'该时段无匹配样本':'条件已修改，请重新查询'}}</p>
</section>
</template>

<style scoped>
#records{min-width:0}
#records .bar{gap:9px;padding:7px 0}
#records .heading{padding-top:2px}
#records .filters label{display:flex;align-items:center;gap:6px;flex-wrap:wrap;max-width:100%}
#records input{padding:7px;max-width:100%}
#records .presets{font-size:.9em;padding-bottom:14px;border-bottom:1px solid var(--line)}
#records .scope{padding:14px 0 10px}
.metrics{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,205px),1fr));gap:8px;margin-bottom:8px}
.metrics>div{display:flex;gap:6px 18px;align-items:center;flex-wrap:wrap;padding:9px 14px;background:#0a1c30;border-radius:6px;color:#bad1e7;font-size:.94em}
.metrics b{color:#73d9ff}
.metrics>div:not(:only-child){gap:4px 10px;padding:8px 10px;font-size:.9em}
#records small{display:block;color:#a7c7e6}
#records small.warning{color:#ffca74}
#records .trend{min-width:0;height:224px}
#records .pager-row{padding:12px 0}
.data-scroll{overflow:auto;max-height:62vh}
#records th{position:sticky;top:0;z-index:1}
#records .batch{max-width:13em;overflow:hidden;text-overflow:ellipsis;display:block;white-space:nowrap;color:#7bd6ff;background:none;border:none;padding:0;text-align:left}
#records dialog{padding:12px 20px}
.check{border-top:1px solid var(--line);padding-top:10px}
@media(max-width:650px){
  #records{padding:12px}
  #records .spacer{display:none}
  #records .filters label{width:100%;justify-content:space-between}
  #records .filters input{width:100%}
  #records .presets button{flex:auto}
}
</style>
