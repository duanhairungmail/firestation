/* 阶段 08 只读工作台。浏览器只持有当前页数据，认证由同源 HttpOnly Cookie 完成。
 * 不读取原帧，不在前端重做符号解释、倍率计算或通信时效裁决。 */
'use strict'
const { createApp, ref, computed, reactive, onUnmounted } = Vue
const names = {
  smoke: '极早期', current: '剩余电流', smokeline: '烟雾', temperature: '温度', humidity: '湿度', voltage: '电压',
  totalLeakage: '总漏电流', resistiveLeakage: '阻性电流', powerFactor: '功率因数', fundamental: '基波',
  h3: '3 次谐波', h5: '5 次谐波', h7: '7 次谐波', h9: '9 次谐波', statusWord4: '状态字 4', statusWord5: '状态字 5'
}
const metrics = {
  S01: ['smokeline'], S14: ['temperature', 'humidity', 'voltage'],
  C72: ['totalLeakage', 'resistiveLeakage', 'powerFactor', 'fundamental', 'h3', 'h5', 'h7', 'h9'],
  C00: ['statusWord4', 'statusWord5']
}
const states = { UNKNOWN: '首次未采', FRESH: '有效', LAST_KNOWN: '上次有效', STALE: '已过期' }
const reasons = {
  OFFLINE: '通信断开', EXPIRED: '超过有效期', TIMEOUT: '应答超时', STORAGE_PAUSED: '存储暂停',
  UNCONFIRMED: '等待本次连接采样', NO_SAMPLE: '暂无有效样本', DAMAGED_C72: '应答损坏'
}

// v2 台账限定 Asia/Shanghai。输入也明确按站点的 UTC+8 解释，不受测试机时区影响。
const clock = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai', year: 'numeric',
  month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' })
const time = ms => ms == null ? '—' : clock.format(ms) + '.' + String(ms % 1000).padStart(3, '0')
const localMs = value => Date.parse(value + '+08:00')
const show = value => value ?? '—'

async function request(path, signal, method = 'GET', body) {
  const response = await fetch('/api/v1/' + path, {
    signal, method, cache: 'no-store', credentials: 'same-origin',
    headers: body ? { 'Content-Type': 'application/json' } : {}, body: JSON.stringify(body)
  })
  if (response.status === 204) return
  const data = await response.json()
  if (!response.ok) throw Object.assign(new Error(data.message), { status: response.status })
  return data
}

// 每次登录重新挂载工作台。退出或失效会销毁整个子树，包括筛选、游标、选中设备和样本。
const desk = {
  template: '#desk', props: ['station'], emits: ['expire'],
  setup(props, { emit }) {
    const devices = [...new Set(props.station.plans.map(p => p.deviceId))]
    const blocks = id => props.station.plans.filter(p => p.deviceId === id).map(p => p.block)
    const view = ref('list'), device = ref(''), loop = ref(1), interval = ref(2000)
    const list = reactive({ module: '', keyword: '', cursors: [''] })
    const history = reactive({ block: '', metric: '', from: '', to: '', limit: 20, cursors: [''] })
    const result = ref(null), loading = ref(false), error = ref('')
    const pages = computed(() => view.value === 'history' ? history.cursors : list.cursors)
    const title = computed(() => ({ list: '设备列表', latest: '设备详情', history: '历史查询' })[view.value])
    const block = code => result.value?.blocks?.find(b => b.block === code)
    const row = n => metrics.C72.map(key => block('C72').reading.points.find(p => p.scopeNo === n && p.metric === key))
    const status = b => {
      // 暂停时不能让原先的绿色“有效”继续充当实时证明。原时间和值仍留在界面供核对。
      if (error.value) return '缓存 · 未核实'
      const cause = b.freshness === 'UNKNOWN' && b.lastResult && b.lastResult !== 'IN_FLIGHT' ? b.lastResult : b.reason
      return states[b.freshness] + (cause ? ' · ' + (reasons[cause] || cause) : '')
    }

    let active, timer
    function stop() {
      clearTimeout(timer)
      active?.abort()
      active = null
      loading.value = false
    }

    function path() {
      const params = new URLSearchParams()
      if (view.value === 'list') {
        if (list.module) params.set('module', list.module)
        if (list.keyword.trim()) params.set('keyword', list.keyword.trim())
      } else if (view.value === 'latest') {
        // 详情一次取齐六路。选中回路只对本地全量快照投影，C00 始终是同一设备的一对原字。
        return 'devices/' + device.value + '/latest'
      } else {
        const { block, metric, limit, from, to } = history
        for (const [k, v] of Object.entries({ block, metric, limit })) params.set(k, v)
        if (block === 'C72') params.set('loopNo', loop.value)
        if (from) params.set('from', localMs(from))
        if (to) params.set('to', localMs(to))
      }
      if (pages.value.at(-1)) params.set('cursor', pages.value.at(-1))
      return (view.value === 'list' ? 'devices' : 'devices/' + device.value + '/history') + '?' + params
    }

    async function load(clear = false) {
      stop()
      if (clear) {
        result.value = null
        error.value = ''
      }
      if (document.hidden) return
      const current = active = new AbortController()
      loading.value = true
      const timeout = setTimeout(() => current.abort(), 10000)
      try {
        const data = await request(path(), current.signal)
        // abort 不能撤回已经进入微任务队列的回调。只有当前请求能提交结果、报错或布置下次刷新。
        if (active !== current) return
        result.value = data
        if (error.value) console.info('站内查询已恢复')
        error.value = ''
      } catch (e) {
        if (active !== current) return
        if (e.status === 401) return emit('expire')
        error.value = e.status === 503 ? '存储不可用或批次校验失败' :
          e.status ? e.message : '站内查询服务连接失败'
        console.warn('站内查询失败', e.status ?? '连接中断')
      } finally {
        clearTimeout(timeout)
        if (active === current) {
          loading.value = false
          active = null
          // 用完成后的单次定时替代固定间隔。服务失败停止，历史仅由查询、翻页和返回前台触发。
          if (!error.value && view.value !== 'history') timer = setTimeout(() => load(), interval.value)
        }
      }
    }

    function latest(id) {
      if (device.value !== id) loop.value = 1
      device.value = id
      view.value = 'latest'
      load(true)
    }
    function selectLoop(n) {
      loop.value = n
      load()
    }
    function openHistory(code, key) {
      view.value = 'history'
      history.block = code
      history.metric = key
      history.from = history.to = ''
      query()
    }
    function changeDevice() {
      loop.value = 1
      history.block = blocks(device.value)[0]
      changeBlock()
    }
    function changeBlock() {
      history.metric = metrics[history.block][0]
      query()
    }
    function query() {
      // 先撤销旧页，即使新条件尚未输入完整，也不能在新标题下保留旧样本。
      pages.value.splice(0, pages.value.length, '')
      if (view.value === 'history' && history.from && history.to && localMs(history.from) >= localMs(history.to)) {
        stop()
        result.value = null
        error.value = '结束时间须晚于开始时间'
        return
      }
      load(true)
    }
    function turn(forward) {
      if (forward) pages.value.push(result.value.nextCursor)
      else pages.value.pop()
      load(true)
    }

    // 每页只请求一个测点。批次按接口倒序展示，散点另取副本正序排布。
    // 07 未提供完整断线区间，故不插值、不连线。横轴按真实毫秒定位，同毫秒样本逐批列于表内。
    const trend = computed(() => {
      if (view.value !== 'history' || !result.value) return []
      const points = result.value.items.slice().reverse().map(r => {
        const p = r.points[0]
        return { id: r.sampleId, at: r.receivedAt, value: p?.value ?? p?.raw }
      }).filter(p => p.value != null)
      const values = points.map(p => p.value)
      const lo = Math.min(...values), hi = Math.max(...values)
      return points.map(p => {
        const span = points.at(-1).at - points[0].at
        return { ...p, x: span ? 4 + 92 * (p.at - points[0].at) / span : 50,
          y: hi === lo ? 50 : 12 + 76 * (hi - p.value) / (hi - lo) }
      })
    })
    function visibility() {
      if (document.hidden) stop()
      else load()
    }
    document.addEventListener('visibilitychange', visibility)
    onUnmounted(() => {
      stop()
      document.removeEventListener('visibilitychange', visibility)
    })
    load()
    return { names, metrics, devices, blocks, view, device, loop, interval, list, history, result, loading, error,
      pages, title, block, row, status, load, latest, selectLoop, openHistory, changeDevice, changeBlock,
      query, turn, trend, time, show }
  }
}

createApp({
  components: { Desk: desk },
  setup() {
    const station = ref(null), password = ref(''), busy = ref(false), message = ref('')
    function expire() {
      station.value = null
      message.value = '会话已失效，请重新登录'
      console.warn('管理员会话已失效')
    }
    async function login() {
      if (busy.value) return
      busy.value = true
      message.value = ''
      try {
        const submitted = password.value
        password.value = ''
        await request('session', AbortSignal.timeout(10000), 'POST', { account: 'admin', password: submitted })
        const site = await request('station', AbortSignal.timeout(10000))
        if (!site.simulation || site.timeZone !== 'Asia/Shanghai') throw new Error()
        station.value = site
      } catch (e) {
        message.value = e.status === 401 ? '登录失败，请检查管理员口令' : '无法读取模拟站信息，请重试'
        console.warn('登录或站点加载失败')
      } finally {
        busy.value = false
      }
    }
    async function logout() {
      station.value = null
      busy.value = true
      message.value = ''
      try {
        await request('session', AbortSignal.timeout(10000), 'DELETE')
      } catch (e) {
        if (e.status !== 401) message.value = '本页已清空，服务端注销未确认，请恢复连接后重新登录并退出'
      } finally {
        busy.value = false
      }
    }
    // 浏览器后退缓存可能保留整个旧 DOM。页面离开时立即隐藏，恢复时重新加载登录页。
    window.addEventListener('pagehide', () => { document.body.hidden = true })
    window.addEventListener('pageshow', e => { if (e.persisted) location.reload() })
    return { station, password, busy, message, names, login, logout, expire }
  }
}).mount('#app')
