import {sampleFloor} from './floor'
export type Mode='smoke'|'current'
export const levels=['示警','预警','巡警','火警1','火警2']
export interface Loop {no:number;io:number;ir:number;pf:number;waves:number[];status:string;name?:string;start?:string;end?:string;model?:string;spec?:string}
export interface Device {
 terminals?:{no:number;name:string;loop:number}[]
 photos?:{name:string;url:string}[];mark?:{plan:string;x:number;y:number}
 owner?:string;phone?:string;model?:string;siteAddress?:string;remarks?:string;sort?:number
 outputs?:boolean[];settings?:Settings;manufacturer?:string;id:number;name:string;location:string;address:number;gateway:string;status:string;smoke:number;temp:number;humidity:number;voltage:number[];loops:Loop[];muted?:boolean}
export interface Alarm {deviceName?:string;location?:string;deviceId:number;loop:number;time:string;type:string;text:string;confirmed:boolean;active?:boolean}
export interface Station {
 mode?:Mode
 site?:{name:string;code:string;server:string;mqtt:string;user:string}
 hz?:boolean
 images?:{id?:string;name:string;url:string}[]
 ports?:{ids?:number[];name:string;active:boolean;device:number;threshold:number}[]
 devices:Device[];alarms:Alarm[];thresholds:number[];paused:boolean;period:number
 gateways:{name:string;code:string}[];locations:{name:string}[];users:{login:string;name:string;role:string}[]
 rules:{name:string;op:string;value:number;text:string;updated:string}[]
}
// 后续接站端服务时替换数据提供器，页面不访问硬件。

export function makeDevice(id:number,mode:Mode):Device{
 const names=['1号主变室','2号主变室','高压开关室','继保室','低压配电室','电缆夹层','蓄电池室','通信机房'];
 const zone=names[id-1]||('配电间'+id);
 const loops=Array.from({length:6},(_,i)=>{
  const ix=(id-1)*6+i+1;
  return {no:i+1,io:ix===9?365:30+ix*7%69,ir:9+ix*5%19,pf:0.82+ix%13/100,
   waves:[24+ix%15,3.4,2.7,1.5,0.8],status:ix===9?'预警':ix===26?'故障':'正常'}
 });
 return {id,outputs:[id===2,false],address:id,gateway:"模拟网关 01",name:mode==='current'?['一号进线柜','二号进线柜','站用配电柜','动力配电柜','照明配电柜','备用进线柜'][id-1]||'监测仪 '+id:zone,location:zone,
 status:mode==='current'?(id===2?'预警':id===5?'故障':'正常'):id===3?'预警':id===7?'离线':'正常',
 smoke:[36,21,319,43,19,58,0,32][id-1]??24,temp:22+id%7,humidity:43+id%9,
 voltage:[220.1,219.8,220.4],loops}
}
export function simulationDate(date:Date){
 const pad=(v:number)=>String(v).padStart(2,'0');
 return date.getFullYear()+'-'+pad(date.getMonth()+1)+'-'+pad(date.getDate())+' '+[date.getHours(),date.getMinutes(),date.getSeconds()].map(pad).join(':')
}

function initial(mode:Mode):Station{

 const thresholds=[88,288,388,488,588];
 const devices=Array.from({length:mode==='smoke'?8:6},(_,i)=>makeDevice(i+1,mode));
 const alarms=Array.from({length:64},(_,i)=>{
  const current=mode==='current',deviceId=i===0?(current?2:3):i===1?(current?5:7):1+(i*5+Math.floor(i/6))%devices.length;
  const loop=i===0?3:i===1?2:1+(i+Math.floor(i/7))%6;
  const type=(current?['剩余电流告警','回路异常','阻性剩余电流告警','欠压','过压']:['预警','通讯异常','示警','故障'])[i%(current?5:4)];
  const text=current?'第 '+loop+' 路 · '+type:([ '热释离子浓度达到预警值','设备通讯中断','热释离子浓度达到示警值','设备气流异常'])[i%4];
  const d=devices[deviceId-1]
  return {deviceId,deviceName:d.name,location:d.location,loop,time:simulationDate(new Date(Date.now()-i*2369000-120000)),type,text,confirmed:i>1,active:i<2};
 });

 const floor=sampleFloor()
 devices.forEach((d,i)=>d.mark={plan:floor.id,x:(120+i%4*200)/8.4,y:(i<4?110:336)/4.04})
 return {mode,images:[floor],site:{name:'云湖 110 kV 变电站',code:'YH-110',server:'',mqtt:'',user:''},devices,alarms,thresholds,paused:false,period:10,gateways:[{name:'模拟网关 01',code:'GW01'}],
 locations:devices.map(d=>({name:d.location})),users:[{login:'admin',name:'管理员',role:'系统管理员'}],
 rules:(mode==='smoke'?['报警级别','故障类型','设备工作状态']:['电压 / 温度 / 通信告警','电流告警']).map(name=>({name,op:'上限',value:0,text:'设备发生 '+name,updated:''}))}
}
export const stationKey=(mode:Mode)=>'vue-station-v1:'+mode

// 旧快照没有模块标记和告警快照。首次读取时补齐可查资料，等用户保存再写回。
export function parseStation(raw:string,mode:Mode):Station{
 const data:Station=JSON.parse(raw)
 if(!data||typeof data!=='object'||(data.mode!==undefined&&data.mode!==mode))
  throw new Error('站点数据无效或模块不匹配')
 for(const key of ['devices','alarms','locations','gateways','users','rules','thresholds'] as const){
  if(!Array.isArray(data[key]))throw new Error('站点数据缺少 '+key)
 }
 if(!data.users.length||data.devices.some(d=>!Array.isArray(d.loops)||d.loops.length!==6))
  throw new Error('用户或回路数据不完整')
 data.mode=mode
 const devices=new Map(data.devices.map(d=>[d.id,d]))
 for(const alarm of data.alarms){
  const d=devices.get(alarm.deviceId)
  alarm.deviceName??=d?.name
  alarm.location??=d?.location
 }
 return data
}

export class StaleStation extends Error {}
export const mock={
 load(mode:Mode){
  const key=stationKey(mode)
  const stored=localStorage.getItem(key)
  if(stored!==null)return {data:parseStation(stored,mode),raw:stored}
  const data=initial(mode),raw=JSON.stringify(data)
  localStorage.setItem(key,raw)
  return {data,raw}
 },
 save(mode:Mode,data:Station,expected:string){
  const key=stationKey(mode)
  // 比较加载时的原始内容，避免模拟采样影响冲突检测，也兼容没有版本号的备份。
  if(localStorage.getItem(key)!==expected)throw new StaleStation()
  const raw=JSON.stringify(data)
  localStorage.setItem(key,raw)
  return raw
 },
 tick({devices,period}:Station,sample:number){
 if(sample%period===0){
  for(const d of devices){
   if(d.status==='离线')continue;
   d.temp=+(22+d.id%7+0.5*Math.sin(sample/20+d.id)).toFixed(1)
   d.humidity=+(43+d.id%9+Math.cos(sample/30+d.id)).toFixed(1)
  }
 }
 if(sample%2)return;
 for(const d of devices){
  if(d.status==='离线')continue;
  d.smoke=Math.max(1,d.smoke+Math.round(3*Math.sin(sample+d.id)));
  for(const l of d.loops){
   const delta=Math.sin(sample/3+l.no+d.id);
   l.io=+(l.io+delta).toFixed(2);l.ir=+(l.ir+delta/3).toFixed(2);
   l.waves=[24+(Number(d.id)*6+l.no)%15,3.4,2.7,1.5,0.8].map((v,j)=>+(v*(1+.08*Math.sin(sample/4+j+l.no))).toFixed(2))
  }
 }

 }
}

export function defaults(now:Date){
 const row=(n:number)=>({name:'第 '+n+' 路',limit:300,delay:5,irLimit:100,irDelay:5,open:10,seconds:5})
 return {baud:9600,sound:true,day:'08:00',night:'18:00',flow:2,ports:[true,true,true,true],
  // 设备参数与首页参考值分开，以下均为离线示例。
  limits:[20,40,60,80,100],evening:[20,40,60,80,100],
  delays:levels.map(()=>5),nightDelays:levels.map(()=>5),
  enableDay:true,enableNight:true,silent:false,adapt:false,assist:true,detect:true,
  scene:'普通环境',capacity:80,rotation:5,parity:'无校验',
  general:[{name:'欠压',unit:'V',value:190,delay:5},{name:'过压',unit:'V',value:250,delay:5},
   {name:'剩余电流越上限',unit:'A',value:1,delay:5},{name:'剩余电流阻性分量越上限',unit:'A',value:1,delay:5}],
  channels:Array.from({length:6},(_,i)=>row(i+1)),
  phases:['A','B','C'].map(name=>({name,high:250,low:190,highDelay:5,lowDelay:5})),
  temperature:50,humidity:85,clock:simulationDate(now).replace(' ','T')}
}
export type Settings=ReturnType<typeof defaults>
