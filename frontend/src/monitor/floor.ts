import type { Module, Station } from './api'
import type { Equipment } from './network'
import { alarmName, states, type Alarm } from './operations'

export interface Area {id:number, parentId:number, name:string}
export interface Plan {id:number, areaId:number, name:string, version:number, width:number, height:number}
export interface Position {x:number, y:number}
interface Mark extends Position {deviceId:string, scope:number, planId:number, version:number}
export interface Layout {
  stationId:string, module:Module, revision:number, networkRevision:number,
  areas:Area[], plans:Plan[], marks:Mark[], devices:Pick<Equipment,'id'|'name'|'enabled'|'loops'|'location'>[]
}

export function floorView() {
  return {area:0, plan:0, version:0, selected:'', search:'', layer:'all', filter:'all', zoom:100,
    subset:undefined as string[]|undefined, scroll:0}
}
export type FloorView = ReturnType<typeof floorView>

// 路径包含自身。区域汇总按路径包含关系筛选，整机和回路跨层级只计一次。
export function areaTree(areas:Area[], root:string) {
  const tree:{id:number,name:string,path:number[],label:string}[]=[]
  function visit(parent:number, path:number[]) {
    for(const area of areas.filter(a=>a.parentId===parent && a.id!==0)){
      tree.push({...area,path:[...path,area.id],label:'　'.repeat(path.length-1)+'└ '+area.name})
      visit(area.id,[...path,area.id])
    }
  }
  tree.push({id:0,name:root,path:[0],label:root})
  visit(0,[0])
  return tree
}

export function objects(data:Layout,station:Station,events:(id:string)=>Alarm[],state:(id:string)=>string,error:string) {
  const marks=new Map(data.marks.map(m=>[m.deviceId+'/'+m.scope,m]))
  const plans=new Map(data.plans.map(p=>[p.id,p]))
  return data.devices.flatMap(device=>{
    const id=device.id
    const status=state(id)
    const blocks=station.plans.filter(p=>p.deviceId===id)
    const active=events(id)
    const communication=!device.enabled?'整机停用':error?'通信待核':station.brokerState!=='SUBSCRIBED'?'通信离线':
      station.operationsEnabled?(status==='VALID'?'通信正常':states[status]||'通信待核'):
      blocks.length && blocks.every(b=>b.freshSampleId)?'近期有采样':'采样待核'
    const abnormal=device.enabled && !['通信正常','近期有采样'].includes(communication)
    // 整机事件只归属整机。回路用本机号关联，切换排序和过滤不会改变对象身份。
    return [undefined,...device.loops].map(loop=>{
      const n=loop?.loopNo??0
      const key=id+'/'+n
      const mark=marks.get(key)
      const plan=mark && plans.get(mark.planId)
      const alarms=active.filter(a=>(a.loopNo||0)===n)
      const scope=n?'第 '+n+' 路':'整机'
      const label=(station.deviceCodes?.[id]??id)+' · '+scope
      return {key,id,n,label,name:device.name,alias:loop?.alias||'',location:loop?.location??device.location,
        enabled:device.enabled,disabled:loop?.enabled===false,communication,abnormal,mark,plan,
        review:!!mark && mark.version!==plan?.version,alarms:alarms.map(alarmName)}
    })
  })
}
export type FloorObject = ReturnType<typeof objects>[number]
