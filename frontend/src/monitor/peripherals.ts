import {computed, onUnmounted, ref, watch, type Ref} from 'vue'
import {message, request, type Module} from './api'

export type Meter='ac'|'dc'
export type Kind=Meter|'io'
export const names={ac:'交流', dc:'直流', io:'干接点'}
export interface Batch {
  sampleId:string, seq:number, receivedAt:number, model:string, version:string, frame:string,
  channels:{number:number,coil:number|null,coilAt:number|null,input:number|null,inputAt:number|null,feedback:number|null,feedbackAt:number|null}[],
  words:number[], values:Record<string,number>, comparisons:Record<string,{address:number,legacy:number,unsigned:number,decimals:number}>,
  beforeCount:number, lowCount:number, interruption:string, limitV:number, threshold:number
}
export interface PowerAlarm {
  alarmId:string, startedAt:number, recoveredAt:number|null, confirmedAt:number|null, confirmedBy:string|null, trigger:Batch
}
export interface Peripheral {
  type:Kind, deviceId:string, model:string, bus:string, slave:number, view:'bound'|'off'|'unbound',
  quality:string, remainingMs:number, lastAttemptAt:number|null, batch:Batch|null, alarm:PowerAlarm|null, revision:number, links:Link[]
}
export interface Link {deviceId:string,loop:number,signal:'alarm'|'fault',channel:number}
export interface Bindings {revision:number,links:Link[]}
const quality:Record<string,string>={FRESH:'在线', WAIT:'等待首批', IN_FLIGHT:'采集中', STALE:'等待新批次',
  OFFLINE:'通信中断', TIMEOUT:'响应超时', STORAGE:'存储暂停', UNBOUND:'未绑定', EXPIRED:'已过期'}
export function status(p:Peripheral) {return quality[p.quality]||'通信待核 · '+p.quality}
export function coil(io:Peripheral, n:number) {
  const value=io.batch?.channels?.find(c=>c.number===n)?.coil
  if(value!==0 && value!==1) return '未采'
  return (io.quality==='FRESH'?'':'上次有效 · ')+(value?'开':'关')
}
export const signalName={alarm:'告警',fault:'故障'}
export function objectName(l:Link) {return l.deviceId+(l.loop?' / '+l.loop+' 路':' 整机')}

// 首页、设备和管理页共用同一批次。触发手动刷新时废弃旧请求，离线不清除事件和上次值。
export function usePeripherals(enabled:boolean, module:Ref<Module>, operator=false) {
  const items=ref<Peripheral[]>([])
  const error=ref('')
  const links=ref<Link[]>([])
  let timer:number, controller:AbortController|undefined
  const expiry:number[]=[]
  function clear() {
    controller?.abort()
    clearTimeout(timer)
  }
  async function update() {
    clear()
    if(!enabled || document.hidden) return
    const signal=(controller=new AbortController()).signal
    const start=performance.now()
    try {
      // 站端在同一只读事务中获取线圈读回和绑定，页面不拼接两次快照。
      const all=await request<Peripheral[]>(operator?'operator/meters':'peripherals?module='+module.value,signal)
      if(signal.aborted) return
      expiry.splice(0).forEach(clearTimeout)
      items.value=all
      links.value=all.find(p=>p.type==='io')?.links||[]
      error.value=''
      for (const item of items.value) if(item.quality==='FRESH') {
        const left=start+item.remainingMs-performance.now()
        if(left<=0) item.quality='EXPIRED'
        else expiry.push(window.setTimeout(()=>item.quality='EXPIRED',left))
      }
    } catch(e) {
      if(signal.aborted) return
      error.value=message(e)
      for (const p of items.value) p.quality='OFFLINE'
    } finally {
      if(!signal.aborted) timer=window.setTimeout(update,2000)
    }
  }
  watch(module,()=>{items.value=[];links.value=[];update()},{immediate:true})
  document.addEventListener('visibilitychange',update)
  onUnmounted(()=>{
    clear()
    expiry.forEach(clearTimeout)
    document.removeEventListener('visibilitychange',update)
  })
  const io=computed(()=>items.value.find(p=>p.type==='io'))
  return {items,links,error,io,update}
}
