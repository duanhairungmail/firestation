// 核对页只消费站内接口。量程、正负号、倍率和时效状态均由后端计算。
const $ = selector => document.querySelector(selector)
const labels = {smokeline:'烟雾', temperature:'温度', humidity:'湿度', voltage:'电压'}
const states = {UNKNOWN:'缺测', FRESH:'有效', LAST_KNOWN:'上次有效值', STALE:'已过期'}
const time = ms => new Date(ms).toLocaleString('sv-SE', {timeZone:'Asia/Shanghai', year:'numeric', month:'2-digit', day:'2-digit', hour:'2-digit', minute:'2-digit', second:'2-digit', fractionalSecondDigits:3})
const format = p => p.value == null ? '缺测' : p.value.toFixed(p.metric === 'smokeline' ? 0 : 2)
let generation = 0
let timer

function append(parent, tag, text, style = '') {
  const element = document.createElement(tag)
  element.textContent = text
  element.className = style
  parent.append(element)
  return element
}

async function api(path, method = 'GET', body) {
  return monitor.request(path, AbortSignal.timeout(10000), method, body)
}

function statusLabel({ freshness, reason }) {
  const label = states[freshness]
  if (reason === 'CLOCK_ANOMALY') return label + ' · 时钟异常'
  if (freshness === 'LAST_KNOWN') return label + ' · ' + reason
  return label
}

function render(latest, history, block, start) {
  $('#cards').replaceChildren()
  const badges = new Map()
  for (const b of latest.blocks) {
    const {reading:r, freshness} = b
    const card = append($('#cards'), 'article', '')
    const row = append(card, 'div', '', 'row')
    append(row, 'h2', r.block + (r.block === 'S01' ? '　烟雾' : '　环境与供电'))
    badges.set(b, append(row, 'strong', statusLabel(b) + monitor.warning(b), freshness))
    const values = append(card, 'div', '', 'points')
    for (const p of r.points) {
      const container = append(values, 'div', '')
      append(container, 'small', labels[p.metric] + ' / ' + p.unit)
      append(append(container, 'div', ''), 'b', format(p))
    }
    append(card, 'small', r.receivedAt == null ? '暂无有效采样' : '采集于 ' + time(r.receivedAt))
  }
  monitor.watch(latest.blocks, start, b => {
    badges.get(b).className = ''
    badges.get(b).textContent = '待核实' + monitor.warning(b)
  })
  $('#raw').textContent = block === 'S01' ? '原始字 1' : '原始字 14 / 15 / 16 / 17'
  $('tbody').replaceChildren()
  for (const r of history) {
    const row = append($('tbody'), 'tr', '')
    append(row, 'td', time(r.receivedAt))
    append(row, 'td', r.points.map(p => format(p) + ' ' + p.unit).join('　'))
    append(row, 'td', r.diagnostics.map(v => v.rawUint16).join(' / '))
    append(append(row, 'td', ''), 'code', r.sampleId)
  }
  if (!history.length) append(append($('tbody'), 'tr', ''), 'td', '暂无采集历史').colSpan = 4
  $('#note').textContent = latest.busId + ' · 从站 ' + latest.slaveAddr + '　' + latest.blocks[0].reading.ruleVersion
    + '　有效期 ' + latest.expiryMs + ' ms　烟雾单位沿用旧页标注　最近 50 批　查询于 ' + time(latest.serverTime)
  $('main').hidden = false
}

function reset(message) {
  generation++
  monitor.clearBlocks()
  for (const selector of ['#cards','tbody','#note','#device']) $(selector).replaceChildren()
  clearTimeout(timer)
  $('main').hidden = true
  $('#login').hidden = false
  $('#controls').style.display = 'none'
  $('#notice').textContent = message
}

// 切换设备期间先隐藏旧读数。较早的网络响应即使最后返回也不能覆盖当前设备。
async function refresh() {
  clearTimeout(timer)
  const current = ++generation
  const path = 'devices/' + encodeURIComponent($('#device').value)
  const block = $('#block').value
  try {
    const start = performance.now()
    const [latest, history] = await Promise.all([api(path + '/latest'), api(path + '/history?limit=50&block=' + block)])
    if (current !== generation) return
    render(latest, history.items, block, start)
    timer = setTimeout(refresh, 2000)
  } catch (error) {
    if (current === generation) reset(error.message)
  }
}

async function start() {
  try {
    const station = await api('station')
    const devices = station.plans.filter(p => p.block === 'S01')
    if (!devices.length) throw new Error('该站未启用极早期模块')
    $('#device').replaceChildren(...devices.map(p => new Option(p.deviceId + ' · ' + p.busId, p.deviceId)))
    $('#notice').textContent = ''
    $('#login').hidden = true
    $('#controls').style.display = 'flex'
    await refresh()
  } catch (error) { reset(error.message) }
}

$('#login').onsubmit = async event => {
  event.preventDefault()
  const password = $('input').value
  $('input').value = ''
  try {
    await api('session', 'POST', {account:'admin', password})
    await start()
  } catch (error) { reset(error.message) }
}
$('#logout').onclick = async () => {
  reset('')
  try { await api('session', 'DELETE') } catch (error) { reset(error.message) }
}
$('#device').onchange = $('#block').onchange = () => { $('main').hidden = true; refresh() }
$('#refresh').onclick = refresh
monitor.onExpire(reset)
start()
