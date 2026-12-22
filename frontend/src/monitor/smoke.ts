import { type Latest } from './api'
import { alarmName, type Alarm } from './operations'

// 采集时效、设备告警、通信各自判断。上次值、无样本和告警接口不可用都不能推断为正常。
export function describe(d:Latest,connected:boolean,alarms:Alarm[],state:string) {
  const ion = d.blocks.find(b=>b.block==='S01')
  const environment = d.blocks.find(b=>b.block==='S14')
  const point = ion?.reading.points.find(p=>p.metric==='smokeline')
  const offline = !connected || state==='OFFLINE' || d.blocks.some(b=>b.reason==='OFFLINE' || b.lastResult==='OFFLINE')
  const fresh = d.blocks.length>0 && d.blocks.every(b=>b.freshness==='FRESH')
  const communication = offline?'离线':state==='TIMEOUT'?'超时':fresh?'在线':'待核'
  const levels = alarms.filter(a=>a.type.startsWith('SMOKE_LEVEL_'))
  const fault = alarms.some(a=>a.type.startsWith('FAULT_') || a.type==='WORK_ABNORMAL')
  const severe = levels.some(a=>Number(a.type.slice(12))>=3)
  const limit = alarms.some(a=>a.type==='CURRENT_LIMIT')
  const tone = severe || limit?'red':levels.length || fault?'gold':offline?'gray':communication==='在线'?'green':'gold'
  const badge = levels.length?levels.map(alarmName).join('、'):limit?'越限':fault?'故障':
    state==='VALID' && communication==='在线'?'正常':communication
  return {ion,environment,point,communication,offline,fresh,levels,fault,tone,badge}
}
export type SmokeStatus = ReturnType<typeof describe>
