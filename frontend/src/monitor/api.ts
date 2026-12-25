export const roles = {admin:'管理员',oper:'操作员',audit:'审计员'} as const
export type Role = keyof typeof roles
export interface Identity {account:string,role:Role}
export interface Workspace {
  name:string, stationId:string, serverTime:number, modules:Module[], devices:(Pick<Device,'deviceId'|'name'|'module'> & {code:string})[],
  operationsEnabled:boolean, peripheralsEnabled:boolean, plans:Pick<Station['plans'][number],'deviceId'|'module'|'block'|'loops'>[]
}
export type Module = 'smoke' | 'current'
export interface Display { refreshSeconds: number, smokeSize: number, currentSize: number, view: 'cards'|'list' }
export const pageOptions = [2,4,6,8,16]
export const refreshOptions = [1,2,5,10,30]
export interface StationProfile {
  stationId: string
  revision: number
  fields: {name: string, code: string, address: string, server: string, mqtt: string, user: string}
  updatedAt: number | null
  updatedBy: string | null
}
export interface Station {
  display?: Display
  stationId: string
  name: string
  profileRevision: number
  networkRevision: number
  deviceCodes?: Record<string,string>
  busCodes?: Record<string,string>
  runId: string
  timeZone: string
  simulation: boolean
  pollingEnabled: boolean
  operationsEnabled?: boolean
  alarmConfigEnabled?: boolean
  peripheralsEnabled?: boolean
  serverTime: number
  modules: Module[]
  brokerState: string
  storageState: string
  pausedBuses: string[]
  plans: { busId: string, deviceId: string, module: Module, slave: number, block: string, profile: string, loops: number[], freshSampleId?: string | null }[]
  lines: Record<string, { task: string, storage: string, progressAt: number }>
}
export interface Point {
  metric: string
  scopeNo: number
  enabled?: boolean
  quality: string
  raw: number | null
  value: number | null
  unit: string | null
  hex?: string
  legacyShort?: number | null
  legacyValue?: number | null
  legacyUnit?: string
  protocolValue?: number | null
  source: string
}
export interface Reading {
  blockSeq?: number
  block: string
  sampleId: string | null
  requestId: string | null
  receivedAt: number | null
  ruleVersion: string
  points: Point[]
  diagnostics: {address: number, rawUint16: number, scopeNo?: number, metricKey?: string}[]
}
export interface Block {
  block: string
  freshness: 'FRESH' | 'UNKNOWN' | 'STALE' | 'LAST_KNOWN' | 'UNCERTAIN'
  reason: string | null
  remainingMs: number
  line: {task: string, storage: string}
  lastResult: string | null
  reading: Reading
}
export interface Device {
  deviceId: string
  name: string
  module: Module
  busId: string
  slaveAddr: number
}
export interface Latest extends Device {
  expiryMs?: number
  location: string
  siteAddress: string
  loops: import('./network').Circuit[]
  blocks: Block[]
  loopLocations: Record<number, string>
}
export interface Frame {
  block: string
  deviceId: string
  sampleId: string
  requestId: string
  receivedAt: number
  rawFrame: string
}
export interface Page<T> {items: T[], nextCursor: string | null, requestTraceId: string}

export const labels: Record<string, string> = {
  smoke: '极早期', current: '剩余电流', smokeline: '热释离子数', temperature: '温度',
  humidity: '湿度', voltage: '电压', totalLeakage: '总泄漏电流', resistiveLeakage: '阻性泄漏电流',
  powerFactor: '功率因数', fundamental: '基波', h3: '三次谐波', h5: '五次谐波',
  h7: '七次谐波', h9: '九次谐波', statusWord4: '设备状态字 4', statusWord5: '设备状态字 5',
  FRESH: '有效', UNKNOWN: '缺测', LAST_KNOWN: '上次值', STALE: '已过期', UNCERTAIN: '待核实',
}

// 站端接口使用 UTC 毫秒，表单和导出固定按 UTC+8 展示，不受浏览器时区影响。
export function time(ms: number | null) {
  return ms == null ? '—' : new Date(Math.floor(ms / 1000) * 1000 + 8 * 3600000).toISOString().slice(0,19).replace('T',' ')
}
export function devicePath(id: string) {
  return 'devices/' + encodeURIComponent(id) + '/'
}

export const channel = new BroadcastChannel('station-session')
let lifetime = new AbortController()
let deadline = Infinity
let expiryTimer: number
export function clearSession() {
  lifetime.abort()
  lifetime = new AbortController()
  clearTimeout(expiryTimer)
  deadline = Infinity
}
function expire() {
  clearSession()
  window.dispatchEvent(new Event('station-expired'))
}
document.addEventListener('visibilitychange', () => {
  if (performance.now() >= deadline) expire()
})
window.addEventListener('pagehide', () => { document.body.hidden = true })
window.addEventListener('pageshow', e => { if (e.persisted) location.reload() })

export class RequestError extends Error {
  constructor(readonly status: number, detail: string) { super(detail) }
}

// 响应只能缩短已有会话。注销、替换会话和页面切换均取消在途请求。
export async function request<T>(path: string, signal?: AbortSignal, method = 'GET', body?: object, networkRevision?: number): Promise<T> {
  // 只有登录返回 204 并替换会话，告警确认和设备控制均返回业务数据。
  const login = method === 'POST' && path === 'session'
  const logout = method === 'DELETE' && path === 'session'
  // 只读屏显即使在其他窗口已登录也不带会话，且绝不更改登录截止时间。
  const live = path.startsWith('live/') && method==='GET'
  const start = performance.now()
  const timeout = AbortSignal.timeout(10000)
  const combined = AbortSignal.any([lifetime.signal, timeout, ...(signal ? [signal] : [])])
  try {
    const res = await fetch('/api/v1/' + path, {
      signal: combined, method, credentials: live ? 'omit' : 'same-origin', cache: 'no-store',
      headers: {
        ...(body ? {'Content-Type': body instanceof File ? body.type : 'application/json'} : {}),
        ...(networkRevision === undefined ? {} : {'X-Network-Revision': String(networkRevision)}),
      }, body: body instanceof File ? body : JSON.stringify(body),
    })
    const data = res.status === 204 ? undefined : await res.json().catch(() => undefined)
    combined.throwIfAborted()
    if (res.status === 401) {
      if (!login && !logout && !live) expire()
      if (logout) return undefined as T
      throw new Error(login ? '账号或口令错误，连续失败后请等待 30 秒再试' : '请重新登录')
    }
    if (!res.ok) {
      const trace = res.headers.get('X-Request-Trace-Id')
      throw new RequestError(res.status, (data?.message || '站端请求失败，HTTP ' + res.status) + (trace ? ' · ' + trace : ''))
    }
    if (logout) return undefined as T
    if ((login && res.status !== 204) || (!login && !data)) throw new Error('站端响应格式异常')
    if (live) return data
    const end = start + Number(res.headers.get('X-Session-Remaining-Ms'))
    deadline = login ? end : Math.min(deadline, end)
    if (!(deadline > performance.now())) {
      expire()
      throw new Error('站端会话已到期，请重新登录')
    }
    clearTimeout(expiryTimer)
    expiryTimer = window.setTimeout(expire, deadline - performance.now())
    if (login) {
      channel.postMessage('relogin')
      const role=res.headers.get('X-Station-Role'), account=res.headers.get('X-Station-Account')
      if (!role || !Object.hasOwn(roles,role) || !account) throw new Error('未取得有效登录身份，请检查站端版本')
      return {account,role} as T
    }
    return data
  } catch (error) {
    if (timeout.aborted) throw new Error('站端请求超时，请检查连接后重试')
    if (error instanceof TypeError) throw new Error('无法连接站端，请检查后端服务')
    throw error
  }
}
export function message(e: unknown) {
  return e instanceof Error ? e.message : '站端请求失败'
}
