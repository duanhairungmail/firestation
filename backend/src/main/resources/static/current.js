// 所有取数均走已登录的只读接口。切换装置后丢弃晚到的旧请求，翻批时固定本次历史列表。
const $ = selector => document.querySelector(selector)
const metrics = ['totalLeakage','resistiveLeakage','powerFactor','fundamental','h3','h5','h7','h9']
const labels = ['总漏电流','阻性漏电流','功率因数','基波','3 次','5 次','7 次','9 次']
const states = {FRESH:'有效', UNKNOWN:'缺测', LAST_KNOWN:'上次有效值', STALE:'已过期'}
const time = ms => new Date(ms).toLocaleString('sv-SE', {timeZone:'Asia/Shanghai', year:'numeric',
  month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',fractionalSecondDigits:3})
const meta = r => r.sampleId ? time(r.receivedAt) + '　' + r.ruleVersion + '　批次 ' + r.sampleId : '暂无采样'
let generation = 0, batches = [], index = 0
for(let i=1;i<=6;i++) $('#loop').add(new Option('回路 ' + i,i))

async function api(path, method='GET', data) {
  return monitor.request(path, AbortSignal.timeout(10000), method, data)
}

function row(table, values, tag='td') {
  const tr = table.insertRow()
  for (const value of values) {
    const cell = document.createElement(tag)
    cell.textContent = value ?? '缺测'
    tr.append(cell)
  }
  return tr
}

function renderLatest(latest, start) {
  $('#stamp').textContent = '查询时状态（上海） ' + time(latest.serverTime)
  for (const b of latest.blocks) {
    const {reading:r,freshness,reason} = b
    const prefix = r.block === 'C72' ? '#loop' : '#word'
    $(prefix+'Time').textContent = meta(r)
    $(prefix+'State').className = freshness
    const label = reason === 'CLOCK_ANOMALY' ? '待核实 · 时钟异常' : states[freshness] + (reason ? ' · '+reason : '')
    $(prefix+'State').textContent = label + monitor.warning(b)
    if (r.block === 'C72') {
      $('#matrix').replaceChildren()
      // 接口按原帧地址排序，表格按回路与业务键定位，不能假设数组每八个元素是一组。
      for (let n=1;n<=6;n++) {
        const points = r.points.filter(p => p.scopeNo === n)
        row($('#matrix'), [n + (points[0].enabled ? '' : ' · 未启用'),
          ...metrics.map(key => points.find(p => p.metric === key).raw)])
      }
    } else {
      $('#status').replaceChildren()
      for (const p of r.points) {
        const value = document.createElement('b')
        value.textContent = p.raw == null ? '缺测' : p.raw + ' / ' + p.hex
        $('#status').append('地址 ' + p.address, value)
      }
    }
  }
  monitor.watch(latest.blocks, start, b => {
    const badge = $(b.block === 'C72' ? '#loopState' : '#wordState')
    badge.className = ''
    badge.textContent = '待核实，请刷新' + monitor.warning(b)
  })
}

function renderHistory() {
  const r = batches[index], table = $('#comparison')
  const loops = $('#block').value === 'C72'
  $('#loop').hidden = !loops
  $('#newer').disabled = !index
  $('#older').disabled = index+1 >= batches.length
  $('#page').textContent = (r ? index+1 : 0) + ' / ' + batches.length
  $('#batch').textContent = r ? meta(r) : '暂无历史'
  table.replaceChildren()
  if (!r) return
  row(table, loops ? ['测点','地址','原始字','旧 short','旧链路','协议（单位待核）','来源']
    : ['状态字','地址','原始字','十六进制','来源'], 'th')
  for (const p of r.points) {
    if (loops && p.scopeNo !== Number($('#loop').value)) continue
    // 页面只补显示位数，不再乘倍率。旧链路允许负值，协议列不追加 mA。
    const i = metrics.indexOf(p.metric)
    const values = loops ? [labels[i],p.address,p.raw,p.legacyShort,
      p.legacyValue.toFixed(i < 2 ? 0 : 3) + (p.legacyUnit ? ' '+p.legacyUnit : ''),
      p.protocolValue == null ? '—' : p.protocolValue.toFixed(2),p.source]
      : [p.metric,p.address,p.raw,p.hex,p.source]
    row(table,values).lastChild.className = 'source'
  }
}

function reset(message) {
  generation++
  batches = []
  monitor.clearBlocks()
  for (const id of ['device','stamp','matrix','status','comparison','batch','page','loopTime','wordTime','loopState','wordState']) {
    $('#'+id).replaceChildren()
  }
  $('main').hidden = true
  $('form').hidden = false
  $('#notice').textContent = message
}

async function refresh() {
  const token = ++generation
  const path = 'devices/' + encodeURIComponent($('#device').value)
  try {
    const start = performance.now()
    const [latest,history] = await Promise.all([api(path+'/latest'),api(path+'/history?limit=50&block='+$('#block').value)])
    if (token !== generation) return
    batches = history.items
    index = 0
    renderLatest(latest, start)
    renderHistory()
    $('main').hidden = false
  } catch (error) { if (token === generation) reset(error.message) }
}

async function start() {
  try {
    const devices = (await api('station')).plans.filter(p => p.block === 'C72')
    if (!devices.length) throw Error('本站未启用剩余电流模块')
    $('#device').replaceChildren(...devices.map(p => new Option(p.deviceId+' · '+p.busId,p.deviceId)))
    $('form').hidden = true
    $('#notice').textContent = ''
    await refresh()
  } catch (error) { reset(error.message) }
}

$('form').onsubmit = async event => {
  event.preventDefault()
  const password = $('input').value
  $('input').value = ''
  try { await api('session','POST',{account:'admin',password}); await start() }
  catch (error) { reset(error.message) }
}
$('#logout').onclick = async () => {
  reset('')
  try { await api('session','DELETE') } catch (error) { reset(error.message) }
}
$('#refresh').onclick = refresh
$('#device').onchange = $('#block').onchange = () => { $('main').hidden = true; refresh() }
$('#loop').onchange = renderHistory
$('#newer').onclick = () => { index--; renderHistory() }
$('#older').onclick = () => { index++; renderHistory() }
monitor.onExpire(reset)
start()
