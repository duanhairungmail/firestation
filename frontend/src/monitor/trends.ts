import { onUnmounted, reactive, watch } from 'vue'
import { devicePath, message, request, type Latest, type Page, type Point, type Reading } from './api'

export type Target = { block: string, point: Point }
export type Sample = { t: number, v: number, id: string, quality: string }
export type Series = { samples: Sample[], error: string, more?: string, limited?: boolean }
export function primary(d: Latest, no: number, metric='totalLeakage') {
  const current = d.module === 'current'
  const b = d.blocks.find(b=>b.block===(current?'C72':'S01'))
  const point = b?.reading.points.find(p=>current ? p.scopeNo===no && p.metric===metric : p.metric==='smokeline')
  return b && point ? {block:b.block,point} : undefined
}

// 卡片和大图共享样本。每台电流设备只补查展示中的一路，回路和指标都参与缓存键。
export function useTrends(source:()=>Latest[], targetFor:(d:Latest)=>Target|undefined, focus:()=>Latest|undefined, minutes:()=>number, liveOnly=false) {
  const series = reactive(new Map<string,Series>())
  const pending = new Map<string,AbortController>()
  // 避免高频站点无限翻页。仅右侧选中设备扩展时窗，其余卡片只需第一批。
  const maxSamples = 3600
  function key(d:Latest) {
    const p=targetFor(d)?.point
    return JSON.stringify([d.module,d.deviceId,p?.scopeNo,p?.metric])
  }
  function merge(id:string, target:Target, readings:Reading[]) {
    const data = series.get(id)!
    const byBatch = new Map(data.samples.map(p=>[p.id,p]))
    for (const r of readings) {
      if (!r.sampleId || r.receivedAt==null || r.block!==target.block) continue
      const p = r.points.find(p=>p.metric===target.point.metric && p.scopeNo===target.point.scopeNo)
      const v = target.block==='C72' ? p?.raw : p?.value
      if (p && v!=null) byBatch.set(r.sampleId,{id:r.sampleId,t:r.receivedAt,v,quality:p.quality})
    }
    // 同毫秒的不同批次仍须保留，轮询和补查中的同一批只画一次。
    const sorted = [...byBatch.values()].sort((a,b)=>a.t-b.t)
    const cutoff = (sorted.at(-1)?.t??0)-3600000
    data.samples = sorted.filter(p=>p.t>=cutoff).slice(-maxSamples)
    data.limited = data.samples.length===maxSamples
  }
  function needsMore(id:string, data:Series) {
    const d = focus()
    if (!d || id!==key(d) || !data.more || data.limited || !data.samples.length) return false
    return data.samples.at(-1)!.t-data.samples[0].t < minutes()*60000
  }
  async function backfill(id:string, device:string, target:Target, end:number) {
    const controller = new AbortController()
    pending.set(id,controller)
    const data = series.get(id)!
    const q = new URLSearchParams({block:target.block,metric:target.point.metric,
      from:String(Math.max(0,end-3600000)),to:String(end+1),limit:'60'})
    if (target.block==='C72') q.set('loopNo',String(target.point.scopeNo))
    try {
      do {
        const page = await request<Page<Reading>>(devicePath(device)+'history?'+(data.more || q),controller.signal)
        if (controller.signal.aborted) return
        merge(id,target,page.items)
        // 续页必须保留初次查询的起止时刻，不能随实时采集时钟移动。
        if (page.nextCursor && page.items.length) {
          const next = new URLSearchParams(data.more || q)
          next.set('cursor',page.nextCursor)
          next.set('limit','100')
          data.more = next.toString()
        } else data.more = undefined
      } while (needsMore(id,data))
    } catch (e) {
      if (!controller.signal.aborted) data.error = message(e)
    } finally {
      if (!controller.signal.aborted) pending.delete(id)
    }
  }
  function discard(id:string) {
    pending.get(id)?.abort()
    pending.delete(id)
    series.delete(id)
  }
  watch([()=>source().map(d=>({d,target:targetFor(d)})),focus,minutes],([devices])=>{
    const keep = new Set<string>()
    for (const {d,target} of devices) {
      const id = key(d)
      const r = d.blocks.find(b=>b.block===target?.block)?.reading
      if (!target || !r?.sampleId || r.receivedAt==null) continue
      keep.add(id)
      const data = series.get(id)
      if (!data) series.set(id,{samples:[],error:''})
      if (data?.samples.at(-1)?.id!==r.sampleId) merge(id,target,[r])
      if (!liveOnly && (!data || (!data.error && !pending.has(id) && needsMore(id,data)))) {
        void backfill(id,d.deviceId,target,r.receivedAt)
      }
    }
    for (const id of series.keys()) if (!keep.has(id)) discard(id)
  },{immediate:true})
  onUnmounted(()=>pending.forEach(controller=>controller.abort()))
  return (d:Latest)=>series.get(key(d))
}
