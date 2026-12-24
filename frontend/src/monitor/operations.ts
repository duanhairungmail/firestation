import { computed, onUnmounted, ref, watch, type Ref } from 'vue'
import { message, request, type Module, type Station } from './api'

export interface Observation {
  deviceId: string
  state: string
  lastAttemptAt: number
  lastValidAt: number | null
  lastValidFrame: string | null
}
export interface Alarm {
  alarmId: string
  deviceId: string
  module: Module
  loopNo: number
  location: string | null
  type: string
  ruleVersion: string
  content?: string | null
  threshold?: number | null
  sound?: boolean
  ruleId?: string | null
  templateId?: string | null
  firstAt: number
  lastAt: number
  occurrences: number
  lastBatch: string
  lastFrame: string
  confirmedAt: number | null
  confirmedBy: string | null
  recoveredAt: number | null
}
export interface AlarmDetails {
  alarm: Alarm
  changes: {kind: 'OPEN'|'CONFIRM'|'RECOVER', at: number, actor: string, requestId: string, evidence: string | null}[]
}
export interface Totals { deviceId: string, total: number, active: number, unconfirmed: number }
export interface ResultPage<T> { items: T[], offset: number, hasMore: boolean }
export interface Receipt {
  requestId: string
  deviceId: string
  action: string
  actor: string
  startedAt: number
  finishedAt: number | null
  outcome: string
  requestFrame: string
  responseFrame: string | null
}
export const states: Record<string,string> = {
  VALID:'状态有效', WAITING:'等待采样', STALE:'状态过期', TIMEOUT:'通信超时', OFFLINE:'通信离线',
  PROFILE_MISMATCH:'回放模式不匹配', STORAGE_ERROR:'存储异常', INVALID_STATUS:'状态字异常',
  INVALID_REPLY:'响应无效', UNKNOWN:'状态未知', DISABLED:'采样停用',
}
export const smokeLevels = ['示警','预警','巡警','火警1','火警2']
export const parameters:Record<Module,Record<string,string>> = {
  smoke:{DAY:'白天告警',NIGHT:'夜间告警',SWITCH:'管道与使能',SCHEDULE:'昼夜时段',OPTIONS:'采样与场景',CLOCK:'设备时间',COMM:'通信信息'},
  current:{I0:'总剩余电流 I0',IR:'阻性电流 IR',OPEN:'开路电流',UNDER:'欠压',OVER:'过压',ENV:'温湿度',MODEL:'型号与版本'},
}
export const settingResults:Record<string,string> = {
  VERIFIED:'已写入，回读一致',MISMATCH:'已应答，回读不一致',READBACK_FAILED:'已应答，回读失败',
  PROFILE_MISMATCH:'协议模式不匹配',REJECTED:'设备拒绝',OFFLINE:'通信离线',PENDING:'已登记，等待结果',
  TIMEOUT:'回执超时，结果待核',INVALID_REPLY:'回执无效，结果待核',UNKNOWN:'执行结果未知',
}
const faults = ['气流堵塞','气流漏气','风扇故障','显示屏通信故障',
  ...Array.from({length:10},(_,i)=>'系统故障'+(i+1)), '温湿度传感器故障','电压故障']
export function alarmName(a: Pick<Alarm,'type'|'module'>) {
  if (a.type === 'CURRENT_LIMIT') return '回路越限'
  if (a.type === 'WORK_ABNORMAL') return '工作异常'
  if (a.type.startsWith('SMOKE_LEVEL_')) return smokeLevels[Number(a.type.slice(12))-1] || a.type
  if (a.type.startsWith('FAULT_')) {
    const bit = Number(a.type.slice(6))
    return a.module === 'current' ? '模拟故障位 '+bit : faults[bit] || a.type
  }
  return a.type
}
export const scope = (a: Alarm) => a.loopNo ? a.loopNo+' 路' : '整机'
export async function operation<T>(path: string, signal?: AbortSignal, body?: object) {
  const result = await request<{simulation:boolean,data:T}>(
    path, signal, body ? 'POST' : 'GET', body)
  if (result.simulation !== true || result.data == null) throw new Error('模拟站操作响应异常')
  return result.data
}

// 站级告警独立于当前模块、设备分页和测量历史窗口。只在全部请求完成后替换上次快照。
export function useOperations(station: Ref<Station>, liveOnly=false) {
  const enabled = station.value.simulation && station.value.operationsEnabled === true
  const snapshot = ref<{status: Observation[], active: Alarm[], unconfirmed: number}>()
  const error = ref('')
  const ready = ref(false)
  let timer: number
  let expiry: number
  let controller: AbortController | undefined
  function cancel() {
    controller?.abort()
    clearTimeout(timer)
    clearTimeout(expiry)
  }
  async function refresh() {
    cancel()
    if (!enabled || document.hidden) return
    const devices = [...new Set(station.value.plans.map(p=>p.deviceId))]
    controller = new AbortController()
    const {signal} = controller
    expiry = window.setTimeout(()=>{
      ready.value = false
      error.value = '告警更新延迟'
    }, 4500)
    try {
      if (liveOnly) {
        const result = await request<NonNullable<typeof snapshot.value>>('live/alerts',signal)
        if (!devices.every(id=>result.status.some(s=>s.deviceId===id))) throw new Error('设备状态不完整')
        if (!signal.aborted) {
          snapshot.value = result
          ready.value = true
          error.value = ''
        }
        return
      }
      const [status, stats, page] = await Promise.all([
        operation<Observation[]>('operations/status',signal),
        operation<Totals[]>('alarms/stats',signal),
        operation<ResultPage<Alarm>>('alarms/active?limit=100',signal),
      ])
      if (!devices.every(id=>status.some(s=>s.deviceId===id))) throw new Error('设备状态不完整')
      // 多页间发生变化时保留旧快照，下一轮重取，避免漏项被显示为恢复。
      const active = page.items
      let more = page.hasMore
      while (more) {
        if (active.length > devices.length * 22) throw new Error('活动事件超出设备范围')
        const next = await operation<ResultPage<Alarm>>('alarms/active?limit=100&offset='+active.length, signal)
        active.push(...next.items)
        more = next.hasMore
      }
      if (new Set(active.map(a=>a.alarmId)).size !== active.length ||
          stats.reduce((n,s)=>n+s.active,0) !== active.length) throw new Error('告警正在变化，正在重新核对')
      if (signal.aborted) return
      snapshot.value = {status, active, unconfirmed:stats.reduce((n,s)=>n+s.unconfirmed,0)}
      ready.value = true
      error.value = ''
    } catch (e) {
      if (!signal.aborted) {
        ready.value = false
        error.value = message(e)
      }
    } finally {
      if (!signal.aborted) {
        clearTimeout(expiry)
        timer = window.setTimeout(refresh, 2000)
      }
    }
  }
  function visibility() {
    ready.value = false
    refresh()
  }
  if (enabled) {
    watch(() => station.value.networkRevision, visibility)
    document.addEventListener('visibilitychange',visibility)
    refresh()
  }
  onUnmounted(()=>{
    cancel()
    document.removeEventListener('visibilitychange',visibility)
  })
  const events = (id: string) => snapshot.value?.active.filter(a=>a.deviceId===id) ?? []
  const state = (id:string) => ready.value ? snapshot.value?.status.find(s=>s.deviceId===id)?.state || 'UNKNOWN' : 'UNKNOWN'
  const limit = (id:string,no:number) => events(id).some(a=>a.loopNo===no && a.type==='CURRENT_LIMIT')
  return {enabled, snapshot, ready, error, refresh, events, state, limit}
}

// 一个会话共用一个音频上下文。只有已启用且可见的页面提示活动且未确认的告警。
export function useSound(ops: ReturnType<typeof useOperations>) {
  const enabled = ref(false)
  const error = ref('')
  const ringing = computed(()=>enabled.value && ops.ready.value &&
    !!ops.snapshot.value?.active.some(a=>a.confirmedAt==null && a.sound!==false))
  let audio: AudioContext | undefined
  let timer: number
  let oscillator: OscillatorNode | undefined
  function stop() {
    clearInterval(timer)
    oscillator?.stop()
    oscillator = undefined
  }
  function beep() {
    if (!audio || audio.state !== 'running') {
      error.value = '本机声音被阻止，请允许播放后重新启用'
      enabled.value = false
      return
    }
    oscillator?.stop()
    oscillator = audio.createOscillator()
    const gain = audio.createGain()
    const now = audio.currentTime
    oscillator.frequency.value = 780
    gain.gain.setValueAtTime(.07,now)
    gain.gain.exponentialRampToValueAtTime(.001,now+.42)
    oscillator.connect(gain).connect(audio.destination)
    oscillator.start()
    oscillator.stop(now+.45)
  }
  async function activate(preview=false) {
    error.value = ''
    if (!preview && enabled.value) {
      enabled.value = false
      stop()
      return
    }
    try {
      audio ??= new AudioContext()
      const ctx = audio
      await ctx.resume()
      if (audio !== ctx) return
      if (preview) beep()
      else enabled.value = true
    } catch {
      error.value = '本机声音不可用，请检查播放权限'
      enabled.value = false
    }
  }
  watch(ringing, value=>{
    stop()
    if (value) {
      beep()
      timer = window.setInterval(beep,5000)
    }
  })
  onUnmounted(()=>{
    stop()
    void audio?.close()
    audio = undefined
  })
  return {enabled, ringing, error, activate}
}
