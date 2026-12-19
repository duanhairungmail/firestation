import {defineStore} from 'pinia'
import {ref,computed} from 'vue'
import {ElMessage} from 'element-plus'
import {simulationDate,mock, type Mode, type Device, type Station} from './station'

export const useStation=defineStore('station',()=>{
 const role=ref<'admin'|'oper'|'audit'>('admin')
 const labels={admin:'系统管理员',oper:'操作员',audit:'审计员'}
 type Log={time:string;actor:string;action:string;data:string;result:string}
 const logKey='station:demo:logs'
 const logs=ref<Log[]>(JSON.parse(localStorage.getItem(logKey)??'[]'))
 function log(action:string,details='',success=true,account:string=role.value){
  const actor=Object.hasOwn(labels,account)?labels[account as keyof typeof labels]:''
  logs.value.unshift({time:simulationDate(new Date()),actor,action,data:details,result:success?'成功':'失败'})
  logs.value.length=Math.min(logs.value.length,500)
  try{localStorage.setItem(logKey,JSON.stringify(logs.value))}
  catch(e){console.error(e);ElMessage.error('演示日志保存失败')}
 }
 log('系统启动','',true,'')
 const mode=ref<Mode>(location.hash==='#current'?'current':'smoke')
 const data=ref<Station>(mock.load(mode.value))
 const current=computed(()=>mode.value==='current')
 const title=computed(()=>current.value?'剩余电流预警系统':'火灾极早期预警系统')
 const view=ref<'home'|'detail'|'admin'>('home')
 const adminTab=ref('settings'),records=ref(-1),page=ref(0),loop=ref(1),selected=ref<number>()
 const device=computed(()=>data.value.devices.find(d=>d.id===selected.value))
 const now=ref(new Date()),sample=ref(0),login=ref(false),authenticated=ref(false)
 let next=()=>{}
 function save(){
   try{ mock.save(mode.value,data.value);return true }
   catch(error){console.error(error);ElMessage.error('本地数据未保存');return false}
 }
 function home(){view.value='home';records.value=-1;selected.value=undefined}
 function switchMode(){
   save();mode.value=current.value?'smoke':'current';location.hash=mode.value
   data.value=mock.load(mode.value);page.value=0;sample.value=0;home()
 }
 function detail(d:Device,n=1){selected.value=d.id;loop.value=n;records.value=-1;view.value='detail'}
 function guard(fn:()=>void){if(authenticated.value)fn();else{next=fn;login.value=true}}
 function admin(tab='settings'){guard(()=>{adminTab.value=tab;view.value='admin'})}
 function logout(){
   if(authenticated.value)log('用户退出','['+role.value+']')
   role.value='admin';authenticated.value=false;home()
 }
 function authorize(account:string,password:string){
   if(!Object.hasOwn(labels,account)||password!=='demo'){
    log('用户登录','用户名或密码错误',false,account);return false
   }
   role.value=account as keyof typeof labels
   authenticated.value=true;login.value=false;log('用户登录','['+account+']')
   // 受限账号不继续执行从管理入口传入的编辑回调。
   if(role.value==='admin')next()
   else {home();view.value='admin'}
   next=()=>{}
   return true
 }
 function tick(){
   now.value=new Date()
   if(!data.value.paused)mock.tick(data.value,++sample.value)
 }
 return {role,logs,log,logout,mode,data,current,title,view,adminTab,records,page,loop,device,now,sample,login,authenticated,save,home,switchMode,detail,guard,admin,authorize,tick}
})
