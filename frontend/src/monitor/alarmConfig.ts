import {onUnmounted, reactive} from 'vue'
import {message, request, type Module} from './api'

export interface Template {
  id: string
  module: Module
  type: string
  content: string
  revision: number
  updatedAt: number
}
export interface Rule extends Omit<Template,'content'> {
  deviceId: string
  loopNo: number
  threshold: number
  sound: boolean
  enabled: boolean
  templateId: string | null
  templateRevision: number
}
export interface Preview {
  signal: string
  policy?: {content:string, sound:boolean, version:string}
}
interface References { revision:number, levels:number[] }

export function useReferences(shared:boolean) {
  const state = reactive({levels:[] as number[],revision:shared?-1:0,shared,error:'',load,save})
  const controller = new AbortController()
  function accept(next:References) {
    if (!Number.isSafeInteger(next.revision) || next.revision<0 || !Array.isArray(next.levels) ||
        ![0,5].includes(next.levels.length) || next.levels.some(n=>!Number.isInteger(n)||n<0||n>65535))
      throw new Error('参考值响应无效')
    // 不让保存前已发出的轮询覆盖新版本，也不改正在编辑的草稿。
    if (next.revision>=state.revision) {
      state.levels=next.levels
      state.revision=next.revision
      state.error=''
    }
  }
  async function load() {
    if (!shared || document.hidden) return
    try {
      accept(await request<References>('alarm-references',controller.signal))
    } catch(e) { state.error=message(e) }
  }
  async function save(revision:number,levels:number[]) {
    if (!shared) { state.levels=levels; return }
    const next=await request<References>('alarm-references',controller.signal,'PUT',{revision,levels})
    if (next.revision!==revision+1) throw new Error('保存结果待核对，请重新读取')
    accept(next)
  }
  if (shared) {
    void load()
    const timer=window.setInterval(load,10000)
    document.addEventListener('visibilitychange',load)
    onUnmounted(()=>{
      controller.abort()
      clearInterval(timer)
      document.removeEventListener('visibilitychange',load)
    })
  }
  return state
}
export type ReferenceState = ReturnType<typeof useReferences>
