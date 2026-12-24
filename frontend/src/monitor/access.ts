import type {Module,Point} from './api'
import type {Section} from './Management.vue'
import type {View} from './AlarmCenter.vue'

// 只恢复页面上下文，不保存提交函数。登录成功不会自动确认告警或执行设备动作。
export interface Entry {
  module:Module
  device?:string
  loop:number
  detail?:boolean
  section?:Section
  history?:{block:string,point:Point}|'frames'
  alarms?:{view:View,device:string,alarmId?:string}
  controls?:boolean
}
