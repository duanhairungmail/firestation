// 三个内置页面共用。只允许服务端响应授予有效状态，本地计时只负责撤销。
const monitor = (() => {
  const channel = new BroadcastChannel('station-session')
  let epoch = 0, deadline = Infinity, sessionTimer, reset = () => {}
  let timers = []
  function clearViews(message = '会话已失效，请重新登录') {
    ++epoch
    clearTimeout(sessionTimer)
    deadline = Infinity
    clearBlocks()
    reset(message)
  }
  channel.onmessage = () => clearViews()
  window.addEventListener('pagehide', () => { document.body.hidden = true })
  window.addEventListener('pageshow', e => { if (e.persisted) location.reload() })
  document.addEventListener('visibilitychange', () => {
    if (performance.now() >= deadline) clearViews()
    if (document.hidden) invalidate()
  })

  // 新登录替换会话期限。普通响应只能缩短期限，网络耗时从请求发起时计入。
  function scheduleSessionExpiry(response, start, login) {
    const expires = start + Number(response.headers.get('X-Session-Remaining-Ms'))
    if (login) channel.postMessage('relogin')
    deadline = login ? expires : Math.min(deadline, expires)
    clearTimeout(sessionTimer)
    sessionTimer = setTimeout(clearViews, Math.max(0, deadline - performance.now()))
  }

  async function request(path, signal, method = 'GET', body) {
    const login = method === 'POST'
    if (method === 'DELETE') {
      clearViews('')
      channel.postMessage('logout')
    }
    const version = epoch, start = performance.now()
    const response = await fetch('/api/v1/' + path, {
      signal, method, cache: 'no-store', credentials: 'same-origin',
      headers: body ? { 'Content-Type': 'application/json' } : {}, body: JSON.stringify(body)
    })
    const unauthorized = () => Object.assign(new Error('请使用站内管理员口令登录'), { status: 401 })
    if (version !== epoch) throw unauthorized()
    if (response.status === 401) {
      if (!login) clearViews()
      throw unauthorized()
    }
    if (!response.ok) {
      const data = await response.json()
      throw Object.assign(new Error(data.message || '查询失败'), { status: response.status })
    }
    if (method === 'DELETE') return
    scheduleSessionExpiry(response, start, login)
    const data = response.status === 204 ? undefined : await response.json()
    if (version !== epoch) throw unauthorized()
    if (!(performance.now() < deadline)) {
      clearViews()
      throw unauthorized()
    }
    return data
  }

  function clearBlocks() {
    for (const entry of timers) clearTimeout(entry.timer)
    timers = []
  }
  function invalidate() {
    for (const entry of timers) entry.expire()
    clearBlocks()
  }
  function watch(blocks, start, expire) {
    clearBlocks()
    for (const b of blocks) {
      if (b.freshness !== 'FRESH') continue
      // 扣除从请求发起到渲染的完整时间，包含网络延迟和并行历史查询的等待。
      const left = start + b.remainingMs - performance.now()
      const revoke = () => expire(b)
      if (document.hidden || !(left > 0)) revoke()
      else timers.push({ timer: setTimeout(revoke, Math.floor(left)), expire: revoke })
    }
  }
  function warning(b) {
    const parts = []
    if (b.line?.gapStartedAt != null) parts.push(b.line.storage === 'TRIAL' ? '存储故障，试采中' : '存储暂停')
    const task = { FAILED: '线路任务异常退出', BLOCKED: '轮询受阻', DISABLED: '未启动轮询' }[b.line?.task]
    if (task) parts.push(task)
    return parts.length ? ' · ' + parts.join(' · ') : ''
  }
  return { request, watch, clearBlocks, warning, onExpire: callback => { reset = callback } }
})()
