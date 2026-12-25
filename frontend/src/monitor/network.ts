import {request, type Module} from './api'

export interface Circuit {
  loopNo:number, alias:string, location:string, enabled:boolean,
  startPoint:string, endPoint:string, model:string, specification:string
}
export const circuitFields = {alias:'回路别名',location:'安装位置',startPoint:'起点',endPoint:'终点',model:'线缆型号',specification:'规格'}
export interface Gateway { id:string, code:string, name:string, key:string, up:string, down:string }
export interface Line { id:string, code:string, name:string, gatewayId:string, port:number, timeoutMs:number, guardMs:number }
export interface Equipment {
  id:string, code:string, name:string, busId:string, slave:number, enabled:boolean, module:Module, profile:string, loops:Circuit[],
  createdRevision:number, history:boolean, activeAlarm:boolean, location:string, manufacturer:string, model:string,
  owner:string, phone:string, siteAddress:string, remarks:string, sort:number
}
export interface Inventory {
  stationId:string, revision:number, timeoutMs:number, guardMs:number, expiryMs:number,
  gateways:Gateway[], buses:Line[], devices:Equipment[]
}

// 设备档案、六回路和位置共用同一份全站清单。校验完成后才能替换当前草稿。
export async function inventory(stationId:string, signal:AbortSignal, change?:{
  path:string, method:'POST'|'PUT'|'DELETE'|'PATCH', revision:number, fields:object
}) {
  const result = await request<Inventory>(change?.path ?? 'network',signal,change?.method,
    change && {...change.fields,stationId,revision:change.revision})
  if (result.stationId !== stationId) throw new Error('站点不一致，请重新登录')
  if (change && result.revision !== change.revision+1) throw new Error('保存结果待核对，请重新读取')
  if (!Number.isSafeInteger(result.revision) || result.revision<0 ||
      !Array.isArray(result.gateways) || !Array.isArray(result.buses) || !Array.isArray(result.devices) ||
      result.devices.some(d=>!d?.id || !['smoke','current'].includes(d.module) || !Array.isArray(d.loops) ||
        d.loops.length!==(d.module==='current'?6:0) ||
        d.loops.some((l,i)=>l?.loopNo!==i+1 || typeof l.enabled!=='boolean' ||
          Object.keys(circuitFields).some(k=>typeof l[k as keyof typeof circuitFields]!=='string'))))
    throw new Error('设备或回路档案不完整，请重新读取')
  return result
}
export const kinds = {gateways:'网关', buses:'线路', devices:'设备'}
export type Kind = keyof typeof kinds
export type Item = Gateway | Line | Equipment
export const details = {location:'安装位置', manufacturer:'生产厂家', model:'设备型号', owner:'负责人',
  phone:'联系电话', siteAddress:'安装地址', remarks:'备注'}
export const tasks:Record<string,string> = {
  STARTING:'启动中', IDLE:'空闲', RUNNING:'轮询中', OFFLINE:'离线', BLOCKED:'隔离中',
  DISABLED:'未启动', FAILED:'异常', PROBING:'探测中', STOPPED:'已停止'
}
export function lineFor(data:Inventory, busId:string) {
  return data.buses.find(b=>b.id===busId)
}
export function gatewayCode(data:Inventory, id?:string) {
  return data.gateways.find(g=>g.id===id)?.code ?? id
}
export function busCode(data:Inventory|undefined, id:string) {
  return data && lineFor(data,id)?.code || id
}
export function binding(data:Inventory,row:Item) {
  if ('key' in row) return row.key
  if ('gatewayId' in row) return gatewayCode(data,row.gatewayId)+' / 端口 '+row.port+' · 超时 '+row.timeoutMs+' ms · 隔离 '+row.guardMs+' ms'
  return busCode(data,row.busId)+' / 从站 '+row.slave+(row.enabled?(row.module==='current'?' · C72、C00 · 六回路':' · S01、S14'):' · 停用')
}
