import {levels,type Settings} from './station'

// 输入框、校验顺序和错误定位共用同一份定义，字段名沿用已有本地配置。
const channelTabs=[
 {kind:'channel',label:'I0设置',metric:'I0',fields:['limit','delay']},
 {kind:'channel',label:'IR设置',metric:'IR',fields:['irLimit','irDelay']},
 {kind:'channel',label:'开路设置',metric:'开路',fields:['open','seconds']}
] as const
const phaseTabs=[
 {kind:'phase',label:'过压设置',metric:'过压',fields:['high','highDelay']},
 {kind:'phase',label:'欠压设置',metric:'欠压',fields:['low','lowDelay']}
] as const
const environment={kind:'environment',label:'温湿度设置'} as const
const clock={kind:'clock',label:'设备时间'} as const
const info={kind:'info',label:'基础信息'} as const
const settings={kind:'settings',label:'设置参数'} as const
const alarms={kind:'alarms',label:'告警参数'} as const
export const detailTabs=[...channelTabs,...phaseTabs,environment,clock] as const
export const currentTabs=[...detailTabs,info,settings,alarms] as const
export const smokeTabs=[info,settings,alarms,{kind:'factory',label:'工厂参数'}] as const
export type ParameterTab=typeof currentTabs[number]|typeof smokeTabs[number]
const integer=(value:unknown,min=0,max=Infinity)=>typeof value==='number'&&Number.isInteger(value)&&value>=min&&value<=max
function validTime(value:string,type='datetime-local'){
 const input=document.createElement('input')
 input.type=type
 if(type==='datetime-local')input.step='1'
 input.value=value
 return !!input.value&&input.validity.valid
}

// 页签切换会卸载输入框。按整份待保存参数检查，并返回可定位的字段。
function issue(tab:ParameterTab,field:string,message:string){return {tab,field,message}}
export function validateCurrent(f:Settings){
 for(const tab of channelTabs){
  for(const [i,row] of f.channels.entries()){
   for(const [j,key] of tab.fields.entries()){
    if(!integer(row[key]))return issue(tab,key+i,'第 '+(i+1)+' 路'+(j?'延时':'阈值')+'须为非负整数')
   }
  }
 }
 for(const tab of phaseTabs){
  for(const [i,p] of f.phases.entries()){
   for(const [j,key] of tab.fields.entries()){
    if(!integer(p[key]))return issue(tab,key+i,p.name+' 相'+(j?'延时':'电压')+'须为非负整数')
   }
  }
 }
 if(!Number.isInteger(f.temperature))return issue(environment,'temperature','温度上限须为整数')
 if(!integer(f.humidity,0,100))return issue(environment,'humidity','湿度上限须为 0–100 的整数')
 if(!validTime(f.clock))return issue(clock,'clock','请填写有效设备时间')
 if(![4800,9600,19200,38400].includes(f.baud))return issue(settings,'baud','请选择波特率')
 if(!['无校验','奇校验','偶校验'].includes(f.parity))return issue(settings,'parity','请选择校验方式')
 if(!integer(f.rotation,1,999))return issue(settings,'rotation','液晶轮显间隔须为 1–999 秒')
 for(const [i,g] of f.general.entries()){
  for(const key of ['value','delay'] as const){
   if(!integer(g[key],0,999))return issue(alarms,key+i,g.name+(key==='value'?'阈值':'延时')+'须为 0–999 的整数')
  }
 }
}
export function validateSmoke(f:Settings){
 if(!integer(f.flow,1,3))return issue(settings,'flow','气流级别须为 1–3')
 if(!integer(f.capacity,20,100))return issue(settings,'capacity','采样能力须为 20–100 的整数')
 if(!validTime(f.clock))return issue(settings,'clock','请填写有效当前时间')
 for(const key of ['day','night'] as const){
  if(!validTime(f[key],'time'))return issue(settings,key,'请填写有效'+(key==='day'?'白天':'晚上')+'时间')
 }
 for(const [j,values] of [f.limits,f.evening,f.delays,f.nightDelays].entries()){
  for(const [i,level] of levels.entries()){
   const label=(j%2?'晚上':'白天')+level
   const field='alarm'+j+'-'+i
   if(j<2){
    if(!integer(values[i],1,255)||(i>0&&values[i]<=values[i-1]))
     return issue(alarms,field,label+'阈值须为 1–255 的整数，且各级阈值严格递增')
   }else if(!integer(values[i],0,60))return issue(alarms,field,label+'延时须为 0–60 秒')
  }
 }
}
