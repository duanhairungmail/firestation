import { devicePath, labels, request, time, type Page, type Point, type Reading } from './api'

const current = ['totalLeakage','resistiveLeakage','powerFactor']
const waves = ['fundamental','h3','h5','h7','h9']
const status = ['statusWord4','statusWord5']
export const loops = [1,2,3,4,5,6]
export const options = {
  smoke: ['smokeline','temperature','humidity','voltage'],
  current: [...current,...waves,'currents','waves',...status,'status'],
}
export const titles: Record<string,string> = {...labels, currents:'电流报表',waves:'波形报表',status:'整机状态报表'}
const groups: Record<string,string[]> = {currents:current,waves,status}
export function blockFor(key: string) {
  if (key === 'smokeline') return 'S01'
  if (options.smoke.includes(key)) return 'S14'
  return status.includes(key) || key==='status' ? 'C00' : 'C72'
}

export interface Query {
  device: string
  key: string
  block: string
  scopes: number[]
  metrics: string[]
  begin: number
  end: number
}
export function queryFor(device:string, key:string, loop:number, from:string, to:string, days:boolean): Query {
  // 整日选择包含末日，接口仍使用下一天零点作为排他终点。站端固定 UTC+8。
  const suffix = days?'T00:00:00+08:00':'+08:00'
  const begin = Date.parse(from+suffix), end = Date.parse(to+suffix)+(days?86400000:0)
  if (!(begin>=0 && end>begin)) throw new Error('请检查起止时间，结束时间须晚于开始时间')
  const block = blockFor(key)
  return {device,key,block,begin,end,metrics:groups[key]??[key],scopes:block==='C72' ? (loop?[loop]:loops) : [0]}
}

// 近一月、三月按站端日历回退。月末落到短月时取该月最后一天。
export function windowStart(end:number, preset:number) {
  if (preset>0) return end-preset*3600000
  const local = new Date(end+28800000)
  const day = local.getUTCDate()
  local.setUTCMonth(local.getUTCMonth()+preset,1)
  const last = new Date(Date.UTC(local.getUTCFullYear(),local.getUTCMonth()+1,0)).getUTCDate()
  local.setUTCDate(Math.min(day,last))
  return local.getTime()-28800000
}

export interface Row {
  batch: Reading
  scope: number
  points: Point[]
  words: string
  trace: string
}
export interface HistoryPage extends Page<Reading> {
  totalBatches: number | null
  firstCursor: string | null
}
export interface Snapshot {
  query: Query
  total: number
  first: string
}
export const invalid = '历史批次不完整或已变化，请重新查询'
export function fetchPage(q: Query, cursor:string, limit:number, signal:AbortSignal) {
  const params = new URLSearchParams({block:q.block,from:String(q.begin),to:String(q.end),limit:String(limit)})
  if (q.metrics.length===1) params.set('metric',q.metrics[0])
  if (q.block==='C72' && q.scopes.length===1) params.set('loopNo',String(q.scopes[0]))
  if (cursor) params.set('cursor',cursor)
  else params.set('report','1')
  return request<HistoryPage>(devicePath(q.device)+'history?'+params,signal)
}

// 前后页都按批次计数，六路只在已校验的批次内部展开。显式 MISSING 可展示，少行或重复点则整页失败。
export function project(snapshot:Snapshot, page:HistoryPage, offset:number, limit:number, seen=new Set<string>()) {
  const {query:q,total}=snapshot
  const count=page.items.length
  if (count!==Math.min(total-offset,limit) || (offset+count<total ? !page.nextCursor : page.nextCursor!==null))
    throw new Error(invalid)
  const rows:Row[]=[]
  for (const batch of page.items) {
    const {receivedAt,sampleId,points}=batch
    if (!sampleId || seen.has(sampleId) || batch.block!==q.block || receivedAt==null ||
        !Number.isSafeInteger(receivedAt) || receivedAt<q.begin || receivedAt>=q.end ||
        points.some(p=>!q.scopes.includes(p.scopeNo) || (q.metrics.length===1 && p.metric!==q.key)))
      throw new Error(invalid)
    seen.add(sampleId)
    for (const scope of q.scopes) {
      const selected=q.metrics.map(metric=>{
        const found=points.filter(p=>p.scopeNo===scope && p.metric===metric)
        const p=found[0]
        if (found.length!==1 || !p.quality || (p.quality!=='MISSING' && !Number.isFinite(p.raw)) ||
            (p.quality==='MISSING' && (p.raw!=null || p.value!=null)) ||
            (p.quality==='VALID' && !Number.isFinite(p.value))) throw new Error(invalid)
        return p
      })
      const words=batch.diagnostics.filter(d=>(!scope || d.scopeNo===scope) &&
        (!d.metricKey || q.metrics.includes(d.metricKey) || (d.metricKey==='tempsign' && q.key==='temperature')))
        .map(d=>d.address+'='+d.rawUint16).join(' ')
      rows.push({batch,scope,points:selected,words,trace:page.requestTraceId})
    }
  }
  return rows
}

export async function scan(snapshot:Snapshot, signal:AbortSignal, accept:(rows:Row[],offset:number)=>void) {
  let cursor=snapshot.first, offset=0
  const seen=new Set<string>()
  while (cursor) {
    const page=await fetchPage(snapshot.query,cursor,100,signal)
    signal.throwIfAborted()
    const rows=project(snapshot,page,offset,100,seen)
    accept(rows,offset)
    offset+=page.items.length
    cursor=page.nextCursor??''
  }
  if (offset!==snapshot.total) throw new Error(invalid)
}

const quality:Record<string,string> = {MISSING:'缺测',VALID:'有效',RAW_ONLY:'仅原值'}
export function qualityText(p:Point) { return quality[p.quality]??p.quality }
export function display(p:Point) {
  if (p.quality==='MISSING') return null
  if (p.quality==='VALID') return p.value
  return p.quality==='RAW_ONLY' ? p.raw : null
}
export function summary(q:Query,total:number) {
  const stats=q.scopes.flatMap(scope=>q.metrics.map(metric=>({
    scope,metric,unit:'',valid:0,missing:0,excluded:0,sum:0,min:Infinity,max:-Infinity
  })))
  // 大区间只稀疏显示散点，每批仍参与统计与导出。保留首尾，不按时间戳合并同毫秒批次。
  const stride=Math.ceil(total/3000)
  const plot: {scope:number,stamp:number,id:string,values:(number|null)[],quality:string[]}[]=[]
  function add(rows:Row[],offset:number) {
    rows.forEach(({scope,batch,points},i)=>{
      const n=offset+Math.floor(i/q.scopes.length)
      if (n%stride===0 || n===total-1) plot.push({scope,stamp:batch.receivedAt!,id:batch.sampleId!,
        values:points.map(display),quality:points.map(qualityText)})
      points.forEach((p,j)=>{
        const s=stats[(i%q.scopes.length)*q.metrics.length+j]
        if (p.quality==='MISSING') s.missing++
        else if (p.quality!=='VALID' || p.value==null) s.excluded++
        else {
          if (s.valid && s.unit!==(p.unit??'')) throw new Error('历史单位不一致，请缩小时间范围')
          s.unit=p.unit??''
          s.valid++
          s.sum+=p.value
          s.min=Math.min(s.min,p.value)
          s.max=Math.max(s.max,p.value)
        }
      })
    })
  }
  return {stats,plot,add,stride}
}

const fields=['原始字','读数','单位','十六进制','旧版值','旧版单位','协议对照']
const extra=['质量','来源','旧版有符号字']
function values(p:Point) {
  return [p.raw,p.quality==='VALID'?p.value:null,p.unit,p.hex,p.legacyValue,p.legacyUnit,p.protocolValue]
}
// 单项保留原导出列序。组合报表一批一路一行，各分量独立标明原值、质量和对照值。
export function header(q:Query) {
  const start=['设备','区块','回路','指标','起点 UTC+8','终点不含 UTC+8','查询号','采集时间 (UTC+8)']
  const meta=['批次','规则','地址与原始字']
  const end=['采集请求号','批次序号','导出范围']
  return q.metrics.length===1 ? [...start,...fields,...meta,...extra,...end] :
    [...start,...meta,...q.metrics.flatMap(m=>[...fields,...extra].map(f=>labels[m]+'·'+f)),...end]
}
export function csvData(q:Query,rows:Row[],range:string,code=q.device) {
  return rows.map(({batch:b,scope,points,words,trace})=>{
    const start=[code,q.block,scope||'',titles[q.key],time(q.begin),time(q.end),trace,time(b.receivedAt)]
    const meta=[b.sampleId,b.ruleVersion,words]
    const end=[b.requestId,b.blockSeq,range]
    const detail=(p:Point)=>[p.quality,p.source,p.legacyShort]
    return points.length===1 ? [...start,...values(points[0]),...meta,...detail(points[0]),...end] :
      [...start,...meta,...points.flatMap(p=>[...values(p),...detail(p)]),...end]
  })
}
