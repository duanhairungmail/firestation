import {defineStore} from 'pinia'
import {ref,computed} from 'vue'
import {ElMessage,ElMessageBox} from 'element-plus'
import {simulationDate,mock,stationKey,StaleStation,type Mode,type Alarm,type Device,type Station} from './station'

// 同源页面共用一把站点锁，初始化和比较后写入都在锁内完成。日志单独串行追加。
async function exclusive<T>(key:string,work:()=>T):Promise<T>{
 return navigator.locks ? navigator.locks.request(key,work) : work()
}
export const RecordTab={closed:-1,history:0,alarmStats:1,deviceStats:2,alarms:3} as const
const hashMode=(hash:string):Mode=>hash==='#current'?'current':'smoke'
const labels={admin:'系统管理员',oper:'操作员',audit:'审计员'}
type Role=keyof typeof labels
type Log={time:string;actor:string;account?:string;mode?:Mode;action:string;data:string;result:string}
const logKey='station:demo:logs'

// 普通确认框只转换用户选择，权限、日志及站点切换由调用方处理。
async function askConfirmation(message:string){
 try{
  await ElMessageBox.confirm(message,'提示',{confirmButtonText:'确定',cancelButtonText:'取消'})
  return true
 }catch(error){
  if(error==='cancel'||error==='close')return false
  throw error
 }
}

export const useStation=defineStore('station',()=>{
 const statsCard=ref(0),reportDevice=ref<number>(),onlyPending=ref(false),onlyActive=ref(false)
 const role=ref<Role>(),authenticated=computed(()=>role.value!==undefined)
 const canWrite=computed(()=>authenticated.value&&role.value==='admin')
 const active=ref<{mode:Mode;data:Station;raw:string}>()
 const loadError=ref('')
 const mode=computed(()=>active.value?.mode??hashMode(location.hash))
 // App 在加载成功前仅挂载重试入口。
 const data=computed(()=>active.value?.data!)
 const current=computed(()=>mode.value==='current')
 const title=computed(()=>current.value?'剩余电流预警系统':'火灾极早期预警系统')
 const view=ref<'home'|'detail'|'admin'>('home')
 const adminTab=ref('settings'),records=ref<number>(RecordTab.closed),page=ref(0),loop=ref(1),selected=ref<number>()
 const device=computed(()=>data.value?.devices.find(d=>d.id===selected.value))
 const now=ref(new Date()),sample=ref(0),login=ref(false)
 const logs=ref<Log[]>([])
 async function log(action:string,details='',result='成功',account:string=role.value??''){
  const actor=Object.hasOwn(labels,account)?labels[account as Role]:account?'未知账号':'未登录'
  const entry={time:simulationDate(new Date()),actor,account,mode:mode.value,action,data:details,result}
  try{
   await exclusive(logKey,()=>{
    const previous:Log[]=JSON.parse(localStorage.getItem(logKey)??'[]')
    if(!Array.isArray(previous))throw new Error('日志格式不正确')
    const latest=[entry,...previous.slice(0,499)]
    localStorage.setItem(logKey,JSON.stringify(latest))
    logs.value=latest
   })
  }catch(error){console.error(error);ElMessage.error('演示日志保存失败')}
 }
 log('系统启动','','成功','')
 let pending:{run:()=>void;action?:string;target?:string}|undefined
 function cancelLogin(){
  if(pending?.action)log(pending.action,pending.target,'取消')
  pending=undefined;login.value=false
 }
 function allowed(action:string,target:string){
  if(canWrite.value)return true
  log(action,target,'拒绝')
  ElMessage.warning('仅管理员可执行此操作')
  return false
 }
 function guard(action:string,target:string,run:()=>void){
  if(!authenticated.value){pending={run,action,target};login.value=true}
  else if(allowed(action,target))run()
 }
 function adminEntry(run:()=>void){
  if(!authenticated.value){pending={run};login.value=true}
  else if(canWrite.value)run()
  else {home();view.value='admin'}
 }
 function admin(tab='settings'){adminEntry(()=>{adminTab.value=tab;view.value='admin'})}
 function logout(){
  if(authenticated.value)log('用户退出')
  role.value=undefined;cancelLogin();home()
 }
 function authorize(account:string,password:string){
  if(!Object.hasOwn(labels,account)||password!=='demo'){
   log('用户登录','用户名或密码错误','失败',account);return false
  }
  role.value=account as Role
  const request=pending
  pending=undefined;login.value=false;log('用户登录')
  if(canWrite.value)request?.run()
  else {
   if(request?.action)allowed(request.action,request.target??'')
   home();view.value='admin'
  }
  return true
 }

 function home(){reportDevice.value=undefined;onlyPending.value=onlyActive.value=false;view.value='home';records.value=RecordTab.closed;selected.value=undefined}
 function detail(d:Device,n=1){reportDevice.value=undefined;onlyPending.value=onlyActive.value=false;selected.value=d.id;loop.value=n;records.value=RecordTab.closed;view.value='detail'}
 let lastHash=location.hash, navigation=0
 async function load(hash:string,push=false){
  const request=++navigation,target=hashMode(hash)
  if(active.value&&hash===lastHash)return
  loadError.value=''
  try{
   const candidate=await exclusive(stationKey(target),()=>request===navigation?mock.load(target):undefined)
   if(!candidate||request!==navigation)return
   if(push)history.pushState(null,'',hash)
   cancelLogin()
   ElMessageBox.close()
   lastHash=hash
   active.value={mode:target,...candidate}
   page.value=sample.value=0;loop.value=1;home()
  }catch(error){
   if(request!==navigation)return
   console.error('加载站点失败',target,error)
   if(active.value&&location.hash!==lastHash)history.replaceState(null,'',location.href.split('#')[0]+lastHash)
   loadError.value='加载'+(target==='current'?'剩余电流':'极早期')+'失败，请重试。'+String(error)
   ElMessage.error(loadError.value)
  }
 }
 function navigate(){return load(location.hash)}
 function switchMode(){return load(current.value?'#smoke':'#current',true)}

 async function confirmAction(message:string,action:string,target:string){
  if(!allowed(action,target))return false
  const origin=active.value
  const accepted=await askConfirmation(message)
  if(active.value!==origin)return false
  if(!accepted)log(action,target,'取消')
  return accepted&&allowed(action,target)
 }
 // 草稿和模拟采样均不作为已提交版本。失败时保留原对象，成功后才发布独立副本。
 async function save(action:string,target:string,change:(draft:Station)=>void|Station){
  if(!allowed(action,target))return false
  const origin=active.value!
  try{
   return await exclusive(stationKey(origin.mode),()=>{
    if(origin!==active.value||!allowed(action,target))return false
    const draft:Station=JSON.parse(JSON.stringify(origin.data))
    const candidate=change(draft)??draft
    const raw=mock.save(origin.mode,candidate,origin.raw)
    active.value={mode:origin.mode,data:JSON.parse(raw),raw}
    log(action,target)
    return true
   })
  }catch(error){
   console.error(action,error)
   const conflict=error instanceof StaleStation
   log(action,target+(conflict?' · 版本冲突':''),'失败')
   ElMessage.error(conflict?'其他页面已修改站点，未覆盖。请复制草稿后重新加载':'本地数据未保存，请重试')
   return false
  }
 }
 function confirmAlarm(alarm:Alarm,refresh?:()=>void){
  const index=data.value.alarms.indexOf(alarm)
  if(index<0||alarm.confirmed)return
  const action='单条告警确认',target='设备 '+alarm.deviceId+' · '+alarm.time+' · '+alarm.type
  guard(action,target,async()=>{
   if(!await confirmAction('确认已经知悉这条模拟事件？本操作不复位设备。',action,target))return
   if(await save(action,target,draft=>{draft.alarms[index].confirmed=true})){refresh?.();ElMessage.success('已确认，设备状态不变')}
  })
 }
 function tick(){
  now.value=new Date()
  if(data.value&&!data.value.paused)mock.tick(data.value,++sample.value)
 }
 return {statsCard,reportDevice,onlyPending,onlyActive,role,logs,log,logout,mode,data,current,title,view,adminTab,records,page,loop,device,now,sample,login,
  authenticated,canWrite,save,home,switchMode,navigate,loadError,detail,guard,adminEntry,admin,authorize,cancelLogin,
  confirmAlarm,confirmAction,allowed,tick}
})
