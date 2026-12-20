import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'

const smoke = 'vue-station-v1:smoke'
const current = 'vue-station-v1:current'
const logKey = 'station:demo:logs'
const button = (p, name) => p.getByRole('button', { name, exact: true }).click()
const get = (p, key) => p.evaluate(k => JSON.parse(localStorage.getItem(k)), key)
const home = p => p.click('[data-op="home"]')
async function login(p, account = 'admin') {
  await p.fill('#user', account)
  await p.fill('#pass', 'demo')
  await p.click('#login .enter')
  await p.waitForSelector('#login', { state: 'hidden' })
}
async function menu(p, name) {
  if (!await p.locator('[data-op="'+name+'"]').isVisible()) await p.click('[data-op="menu"]')
  await p.click('[data-op="' + name + '"]')
}
async function confirm(p, name = '确定') {
  await button(p.locator('.el-message-box'), name)
  await p.waitForSelector('.el-message-box', { state: 'hidden' })
}
async function csv(p) {
  const file = p.waitForEvent('download')
  await p.click('.rec-export')
  return (await readFile(await (await file).path(), 'utf8')).trim().split('\r\n')
}

// 只拦截指定键的一次读写，保留日志和后续无关保存。
async function failOnce(p, key, method = 'setItem') {
  await p.evaluate(({ key, method }) => {
    const original = Storage.prototype[method]
    Storage.prototype[method] = function (k, ...args) {
      if (k === key) {
        Storage.prototype[method] = original
        throw new DOMException('模拟失败', 'QuotaExceededError')
      }
      return original.call(this, k, ...args)
    }
  }, { key, method })
}
async function failed(p, key, submit) {
  await failOnce(p, key)
  const before = await get(p, key)
  const count = (await get(p, logKey)).filter(l => l.result === '失败').length
  await submit()
  await p.waitForFunction(({ logKey, count }) =>
    JSON.parse(localStorage.getItem(logKey)).filter(l => l.result === '失败').length > count,
    { logKey, count })
  assert.deepEqual(await get(p, key), before)
}

async function navigation(p, base) {
  const charts = []
  p.on('request', request => {
    if (/\/(charts|drawing|Trend)-.*\.js/.test(request.url())) charts.push(request.url())
  })
  await p.goto(base)
  await p.waitForSelector('.sensor')
  assert.deepEqual(charts, [])
  await failOnce(p, current)
  await p.click('#switch-mode')
  await p.getByText(/加载剩余电流失败/).first().waitFor()
  assert.equal(p.url(), base)
  assert.match(await p.title(), /极早期/)
  assert.equal(await get(p, current), null)
  assert.equal(await p.locator('.sensor').count(), 8)
  await p.click('#switch-mode')
  await p.waitForSelector('.circuit')
  const devices = (await get(p, current)).devices
  assert.equal(devices.length, 6)
  assert.equal(devices[0].name, '一号进线柜')
  await p.locator('.circuit').nth(8).dblclick()
  await p.waitForSelector('.trend canvas')
  assert.ok(charts.length >= 3)
  assert.equal(await p.innerText('.dd-loop .active'), '3')
  await button(p, '历史数据')
  await p.waitForSelector('.rec-body canvas')
  await p.goBack()
  await p.waitForSelector('.sensor')
  assert.equal(p.url(), base)
  assert.equal(await p.locator('.rec-wrap,.dd-page').count(), 0)
  await p.goForward()
  await p.waitForSelector('.circuit')
  await failOnce(p, smoke, 'getItem')
  await p.evaluate(() => { location.hash = 'smoke' })
  await p.getByText(/加载极早期失败/).first().waitFor()
  assert.equal(p.url(), base + '#current')
  assert.match(await p.title(), /剩余电流/)
  await p.goto(base + '#smoke')
  await p.waitForSelector('.sensor')
  await p.addInitScript(key => {
    const read = Storage.prototype.getItem
    Storage.prototype.getItem = function (k) {
      if (k === key) {
        Storage.prototype.getItem = read
        throw new Error('模拟读取失败')
      }
      return read.call(this, k)
    }
  }, smoke)
  await p.reload()
  await button(p, '重新加载')
  await p.waitForSelector('.sensor')
}

async function concurrency(p, base) {
  const other = await p.context().newPage()
  await Promise.all([p.goto(base), other.goto(base)])
  await Promise.all([p, other].map(async page => {
    await page.click('#admin-nav')
    await login(page)
    await page.waitForSelector('.operations input[type=number]')
  }))
  const period = '.operations input[type=number]'
  await p.fill(period, '19')
  await p.click('.operations .gold')
  await other.fill(period, '27')
  await other.click('.operations .gold')
  await other.getByText(/其他页面已修改站点/).waitFor()
  assert.equal(await other.inputValue(period), '27')
  await home(other)
  await other.click('#switch-mode')
  await other.waitForSelector('.circuit')
  assert.equal((await get(p, smoke)).period, 19)
  const logs = await get(p, logKey)
  assert.equal(logs.filter(l => l.action === '用户登录').length, 2)
  assert.deepEqual(logs.filter(l => l.action === '采集周期').map(l => l.result), ['失败', '成功'])
  // 重新读同一快照，两个标签页同时写，只有一个可以提交。
  await other.goto(base)
  await other.waitForSelector('.sensor')
  await other.reload()
  await other.click('#admin-nav')
  await p.reload()
  await p.click('#admin-nav')
  await Promise.all([p, other].map(async (page, i) => {
    await login(page)
    await page.fill(period, String(30 + i))
  }))
  await Promise.all([p, other].map(page => page.click('.operations .gold')))
  await p.waitForFunction(key => JSON.parse(localStorage.getItem(key))
    .filter(l => l.action === '采集周期').length === 4, logKey)
  const results = (await get(p, logKey)).filter(l => l.action === '采集周期').slice(0, 2)
  assert.deepEqual(results.map(l => l.result).sort(), ['失败', '成功'])
  assert.equal((await get(p, smoke)).period, parseInt(results.find(l => l.result === '成功').data))
  await other.close()
}

async function permissions(p, base) {
  await p.goto(base)
  const ack = () => p.locator('.rec-body button:enabled').first().click()
  await p.click('#alarm-nav')
  await ack()
  await p.click('#cancel-login')
  for (const account of ['oper', 'audit']) {
    await ack()
    await login(p, account)
    await p.waitForSelector('.role-screen')
    assert.equal((await get(p, smoke)).alarms[0].confirmed, false)
    if (account === 'oper') {
      await p.click('[data-op=menu]')
      await button(p, '电源管理')
      assert.equal(await p.locator('.alarm-reset').count(), 0)
    }
    await home(p)
    await p.click('#alarm-nav')
  }
  await ack()
  await failed(p, smoke, async () => { await login(p); await confirm(p) })
  const logs = (await get(p, logKey)).filter(l => l.action === '单条告警确认')
  assert.deepEqual(logs.map(l => [l.account, l.result]), [
    ['admin', '失败'], ['audit', '拒绝'], ['oper', '拒绝'], ['', '取消']
  ])
  await p.locator('.rec-panel select').nth(1).selectOption('未确认')
  assert.equal(await p.locator('.rec-body tbody tr').count(), 2)
  await ack()
  await confirm(p)
  await p.getByText('共 1 条', { exact: true }).waitFor()
  await p.click('.rec-close')
  await p.locator('.sensor').nth(2).dblclick()
  await button(p, '消音')
  await confirm(p, '取消')
  await failed(p, smoke, async () => { await button(p, '复位'); await confirm(p) })
  await button(p, '消音')
  await confirm(p)
  await p.getByText('取消消音', { exact: true }).waitFor()
  const device = (await get(p, smoke)).devices[2]
  assert.equal(device.status, '预警')
  assert.equal(device.muted, true)
  await button(p, '后台管理')
  await menu(p, 'power')
  const key = 'demo:power-reset:smoke:直流电源'
  await failed(p, key, async () => { await p.click('.alarm-reset'); await confirm(p) })
  await p.click('.alarm-reset')
  await confirm(p)
  assert.ok(await p.evaluate(key => localStorage.getItem(key), key))
}

async function loopSave(p, base) {
  await p.goto(base + '#current')
  await p.locator('.circuit').nth(8).dblclick()
  await button(p, '回路设置')
  await login(p)
  const field = '.el-dialog input[name=name]'
  await p.fill(field, '失败的名称')
  await failed(p, current, () => button(p, '确定'))
  assert.equal(await p.inputValue(field), '失败的名称')
  assert.doesNotMatch(await p.innerText('.dd-meta'), /失败的名称/)
  assert.equal(await p.getByText('回路设置已保存').count(), 0)
  await button(p, '取消')
  await p.click('.dd-events button')
  await confirm(p)
  await p.waitForFunction(key => JSON.parse(localStorage.getItem(key)).alarms[0].confirmed, current)
  await p.reload()
  await p.locator('.circuit').nth(8).dblclick()
  assert.doesNotMatch(await p.innerText('.dd-meta'), /失败的名称/)
  await button(p, '返回首页')
  await p.locator('.circuit').nth(25).dblclick()
  await failed(p, current, () => p.click('.dd-events button').then(() => login(p)).then(() => confirm(p)))
  await button(p, '返回首页')
  await p.locator('.circuit').nth(8).dblclick()
  await button(p, '回路设置')
  await p.fill(field, '正确名称')
  await button(p, '确定')
  await p.getByText(/回路名称.*正确名称/).waitFor()
  assert.equal((await get(p, current)).alarms[1].confirmed, false)
  await p.reload()
  await p.locator('.circuit').nth(8).dblclick()
  assert.match(await p.innerText('.dd-meta'), /正确名称/)
}

async function parameters(p, base) {
  await p.goto(base + '#current')
  await p.locator('.circuit').nth(8).dblclick()
  await button(p, '设备设置')
  await login(p)
  const field = name => p.locator('#params [name="' + name + '"]')
  async function invalid(tab, name, value) {
    await button(p, tab)
    const input = field(name)
    const old = await input.inputValue()
    await input.fill(value)
    await button(p, tab === '设备时间' ? 'I0设置' : '设备时间')
    await button(p, '设置')
    await input.waitFor()
    assert.equal(await input.evaluate(el => el === document.activeElement), true, name)
    assert.equal(await p.locator('.el-message-box:visible').count(), 0)
    await input.fill(old)
  }
  for (const [tab, names] of [
    ['I0设置', ['limit0', 'delay5']], ['IR设置', ['irLimit2', 'irDelay2']],
    ['开路设置', ['open4', 'seconds4']], ['过压设置', ['high0', 'highDelay1']],
    ['欠压设置', ['low2', 'lowDelay2']]
  ]) {
    for (const name of names) for (const value of ['', '-1']) await invalid(tab, name, value)
  }
  await invalid('设备时间', 'clock', '')
  await invalid('温湿度设置', 'humidity', '101')
  await field('humidity').fill('0')
  const save = async () => { await button(p, '设置'); await confirm(p) }
  const clear = async () => { await button(p, '告警清除'); await confirm(p) }
  await failed(p, current, save)
  assert.equal(await field('humidity').inputValue(), '0')
  await button(p, '读取')
  assert.equal(await field('humidity').inputValue(), '85')
  await failed(p, current, clear)
  for (const v of ['0', '100']) {
    await field('humidity').fill(v)
    await save()
    const station = await get(p, current)
    assert.equal(station.devices[1].settings.humidity, Number(v))
    assert.equal(station.alarms[0].confirmed, false)
  }
  await clear()
  assert.deepEqual((await get(p, current)).alarms.slice(0, 2).map(a => a.confirmed), [true, false])
  await button(p, '关闭')
  await button(p, '参数设置')
  await menu(p, 'parameters')
  await invalid('告警参数', 'value1', '1000')
  await invalid('设置参数', 'rotation', '1000')
  for (const v of ['1', '999']) {
    await field('rotation').fill(v)
    await save()
    assert.equal((await get(p, current)).devices[1].settings.rotation, Number(v))
  }
  // 旧数据中后台专有字段非法，弹窗仍停留在可用页签。
  await p.evaluate(key => {
    const station = JSON.parse(localStorage.getItem(key))
    station.devices[1].settings.rotation = ''
    localStorage.setItem(key, JSON.stringify(station))
  }, current)
  await p.reload()
  await p.locator('.circuit').nth(8).dblclick()
  await button(p, '设备设置')
  await login(p)
  await button(p, '设置')
  await p.getByText(/请前往后台/).waitFor()
  await field('limit0').waitFor()
  await p.goto(base + '#smoke')
  await p.click('#admin-nav')
  await menu(p, 'parameters')
  for (const [tab, name, value] of [
    ['告警参数', 'alarm0-1', '20'], ['告警参数', 'alarm1-2', '39'],
    ['告警参数', 'alarm2-3', '61'], ['告警参数', 'alarm3-4', ''],
    ['设置参数', 'capacity', '19'], ['设置参数', 'capacity', '101']
  ]) {
    await button(p, tab)
    await field(name).fill(value)
    await button(p, '基础信息')
    await button(p, '设置')
    await field(name).waitFor()
    await button(p, '读取')
  }
  await save()
  assert.equal((await get(p, smoke)).devices[0].settings.capacity, 80)
}

async function management(p, base) {
  await p.goto(base)
  await p.click('#admin-nav')
  await login(p)
  await button(p, '数据备份')
  await menu(p, 'io')
  await p.fill('.io-panel article input[aria-label]', '模拟改名')
  await failed(p, smoke, async () => { await button(p, '保存'); await confirm(p) })
  await menu(p, 'devices')
  await p.locator('.grid-list tbody tr').first().click()
  await button(p, '修改')
  const edit = '.el-dialog input[name=name]'
  await p.fill(edit, '新的设备名')
  await failed(p, smoke, () => button(p, '确定'))
  assert.equal(await p.inputValue(edit), '新的设备名')
  assert.match(await p.innerText('.grid-list'), /1号主变室/)
  await button(p, '确定')
  await p.locator('.grid-list').getByText('新的设备名').waitFor()
  assert.equal((await get(p, smoke)).ports, undefined)
  await menu(p, 'settings')
  const restore = async () => { await button(p, '数据还原'); await confirm(p) }
  await failed(p, smoke, restore)
  await menu(p, 'devices')
  await p.locator('.grid-list').getByText('新的设备名').waitFor()
  await p.locator('.grid-list tbody tr').first().click()
  const remove = async () => { await button(p, '删除'); await confirm(p) }
  await failed(p, smoke, remove)
  assert.equal(await p.locator('.grid-list tr.selected').count(), 1)
  await remove()
  await p.click('[data-op=add]')
  await p.fill(edit, '替补设备')
  await p.locator('.el-dialog input[type=number]').first().fill('9')
  await button(p, '确定')
  await p.locator('.grid-list').getByText('替补设备').waitFor()
  assert.equal((await get(p, smoke)).devices.at(-1).id, 9)
  await home(p)
  await p.click('#alarm-nav')
  await p.getByText('共 64 条').waitFor()
  const all = await csv(p)
  assert.equal(all.length, 65)
  assert.equal(all.filter(line => line.includes('1号主变室')).length, 8)
  await p.selectOption('select[name=device]', '2')
  const filtered = await csv(p)
  assert.ok(filtered.length > 1 && filtered.slice(1).every(line => line.includes('2号主变室')))
  await p.click('.rec-close')
  await p.click('#admin-nav')
  await restore()
  await p.waitForSelector('.sensor')
  assert.equal((await get(p, smoke)).devices[0].id, 1)
  // 兼容无模块标志、缺失设备且没有名称快照的历史记录。
  await p.evaluate(key => {
    const data = JSON.parse(localStorage.getItem(key))
    data.devices.shift()
    delete data.mode
    for (const a of data.alarms) { delete a.deviceName; delete a.location }
    localStorage.setItem(key, JSON.stringify(data))
  }, smoke)
  await p.reload()
  await p.click('#alarm-nav')
  assert.equal((await csv(p)).filter(line => line.includes('设备 #1')).length, 8)
}

async function historical(p, base) {
  await p.clock.install({ time: new Date(2026, 10, 10, 12) })
  for (const mode of ['current', 'smoke']) {
    await p.goto(base + '#' + mode)
    await p.locator(mode === 'current' ? '.circuit' : '.sensor').nth(mode === 'current' ? 8 : 0).dblclick()
    await button(p, '历史数据')
    await p.locator('.rec-panel input[type=date]').last().fill('2026-11-09')
    for (const metric of mode === 'current' ? ['剩余电流', '谐波'] : ['热释离子']) {
      if (mode === 'current') await p.selectOption('[name=metric]', metric)
      await button(p, '查询')
      await p.waitForSelector('.rec-body canvas')
      const plot = () => p.locator('.rec-body canvas').evaluate(canvas => canvas.toDataURL())
      const curve = await plot()
      const before = await csv(p)
      assert.equal(before.length, 241)
      if (metric === '剩余电流') assert.ok(before.slice(1).every(row => Number(row.split('"').at(-2)) <= 1))
      await button(p, '数据明细')
      const first = await p.innerText('.rec-body tbody tr:first-child')
      await p.clock.runFor(5200)
      await button(p, '查询')
      await p.waitForSelector('.rec-body canvas')
      assert.ok(await plot() === curve, '同一时间窗的曲线发生变化')
      await button(p, '数据明细')
      assert.equal(await p.innerText('.rec-body tbody tr:first-child'), first)
      assert.deepEqual(await csv(p), before)
    }
  }
}


async function stationTools(p, base) {
  await p.goto(base)
  await p.click('#admin-nav')
  await login(p)
  await menu(p, 'site')
  await p.setInputFiles('.upload input', 'assets/765.png')
  await p.waitForSelector('.extra tbody tr:nth-child(2) img')
  assert.equal((await get(p, smoke)).images.at(-1).name, '765.png')
  await menu(p, 'io')
  const outputs = p.locator('.io-panel article')
  const toggle = p.locator('.io-panel .bar input[type=checkbox]')
  assert.equal(await outputs.count(), 1)
  await toggle.uncheck()
  assert.equal(await outputs.count(), 4)
  await outputs.last().getByLabel('输出口名称').fill('隐藏输出')
  await button(outputs.last(), '极早期选型 ▾')
  await p.locator('.bind-option input').first().check()
  await button(p, '确认')
  await toggle.check()
  assert.equal((await get(p, smoke)).ports, undefined)
  await button(p, '保存')
  await p.click('.el-message-box__headerbtn')
  await p.waitForSelector('.el-message-box', { state: 'hidden' })
  assert.equal((await get(p, smoke)).ports, undefined)
  await button(p, '保存')
  await confirm(p)
  const port = (await get(p, smoke)).ports[3]
  assert.deepEqual(port.ids, [1])
  assert.equal(port.name, '隐藏输出')
  await menu(p, 'devices')
  await p.locator('.grid-list tbody tr').first().click()
  await button(p, '删除')
  await p.getByText('请先解除输出口绑定').waitFor()
  await menu(p, 'power')
  await p.waitForSelector('.alarm-reset')
  await home(p)
  await p.click('#switch-mode')
  await p.waitForSelector('.circuit')
  await p.click('#admin-nav')
  await menu(p, 'io')
  assert.equal(await outputs.count(), 2)
  await menu(p, 'power')
  await p.waitForSelector('.alarm-reset')
  await home(p)
  await button(p, '退出登录')
  await p.click('#admin-nav')
  await login(p, 'oper')
  await p.click('[data-op=menu]')
  assert.equal(await p.locator('.role-screen aside button').count(), 3)
}

async function reports(p, base) {
  await p.goto(base + '#current')
  await p.waitForSelector('.circuit')
  await p.evaluate(key => {
    const data = JSON.parse(localStorage.getItem(key))
    data.alarms[0].text = '="测试",告警'
    localStorage.setItem(key, JSON.stringify(data))
  }, current)
  await p.reload()
  await p.click('#alarm-nav')
  const records = await csv(p)
  assert.equal(records.length, 65)
  assert.ok(records[1].includes('"\'=""测试"",告警"'))
  await button(p, '下一页')
  assert.ok(records[11].includes(await p.innerText('.rec-body tbody tr:first-child td:first-child')))
  await p.locator('input[type=date]').first().fill('')
  await button(p, '查询')
  assert.deepEqual(await csv(p), records)
  await button(p, '设备告警统计')
  await login(p)
  const stats = await csv(p)
  const station = await get(p, current)
  const labels = ['欠压', '过压']
  for (const type of ['剩余电流告警', '剩余电流分量告警']) {
    for (let loop = 1; loop <= 6; loop++) labels.push('第' + loop + '路' + type)
  }
  const header = ['设备名称', '通讯状态', '安装位置', ...labels.map(label => label + '次数'), '其他次数', '总次数']
  assert.equal(stats[0], header.map(x => '"' + x + '"').join(','))
  for (const [i, device] of station.devices.entries()) {
    const counts = stats[i + 1].replaceAll('"', '').split(',').slice(3).map(Number)
    const events = station.alarms.filter(a => a.deviceId === device.id)
    assert.equal(counts.at(-1), events.length)
    assert.equal(counts.slice(0, -1).reduce((a, b) => a + b), events.length)
    for (const [j, label] of labels.entries()) {
      assert.equal(counts[j], events.filter(a => {
        if (['欠压', '过压'].includes(a.type)) return a.type === label
        return '第' + a.loop + '路' + a.type.replace('阻性剩余电流', '剩余电流分量') === label
      }).length, device.name + label)
    }
  }
  await button(p, '设备统计')
  await p.locator('.device-summary button').last().click()
  assert.equal(await p.locator('.rec-body tbody tr').count(), 1)
  assert.equal(await p.locator('.device-summary b').first().innerText(), '6')
  await button(p, '详情')
  assert.match(await p.innerText('.dd-head b'), /二号进线柜/)
  await p.goto(base + '#smoke')
  await p.click('#data-nav')
  await p.selectOption('select[name=device]', '1')
  await p.waitForSelector('.rec-body canvas')
  await p.selectOption('select[name=device]', '')
  assert.equal(await p.locator('.rec-export,.rec-body canvas').count(), 0)
  await button(p, '设备告警统计')
  const ordinary = await csv(p)
  await p.click('.rec-close')
  await p.click('#admin-nav')
  await menu(p, 'alarmStats')
  const embedded = await csv(p)
  assert.match(ordinary[0], /安装位置.*其他次数.*总次数/)
  assert.match(embedded[0], /实时含量.*火警状态/)
  assert.doesNotMatch(embedded[0], /安装位置|总次数/)
  for (let i = 1; i < ordinary.length; i++) {
    assert.deepEqual(ordinary[i].split(',').slice(3, -2), embedded[i].split(',').slice(4))
  }
  await menu(p, 'deviceStats')
  assert.deepEqual(await p.locator('.rec-body th').allTextContents(), ['设备名称', '通讯状态', '故障状态'])
  assert.equal(await p.locator('.rec-body button').count(), 0)
}


async function legacyParameters(p, base) {
  await p.goto(base + '#current')
  await p.waitForSelector('.circuit')
  await p.evaluate(key => {
    const station = JSON.parse(localStorage.getItem(key))
    station.devices[1].settings = { channels: [{ limit: 0, delay: 0 }] }
    localStorage.setItem(key, JSON.stringify(station))
  }, current)
  await p.reload()
  await p.click('#admin-nav')
  await login(p)
  await menu(p, 'parameters')
  const select = p.locator('.parameters .bar select')
  await select.selectOption('2')
  assert.equal(await p.inputValue('[name=limit0]'), '0')
  assert.equal(await p.inputValue('[name=delay0]'), '0')
  await button(p, 'IR设置')
  assert.equal(await p.inputValue('[name=irLimit5]'), '100')
  await p.fill('[name=irLimit5]', '42')
  await button(p, '设置')
  await confirm(p, '取消')
  await button(p, '告警清除')
  await confirm(p)
  assert.equal(await p.inputValue('[name=irLimit5]'), '42')
  assert.deepEqual((await get(p, current)).devices[1].settings, { channels: [{ limit: 0, delay: 0 }] })
  await select.selectOption('1')
  assert.equal(await p.inputValue('[name=irLimit5]'), '100')
  await select.selectOption('2')
  await button(p, '设置')
  await confirm(p)
  const channels = (await get(p, current)).devices[1].settings.channels
  assert.equal(channels.length, 6)
  assert.equal(channels[0].limit, 0)
  await p.goto(base + '#smoke')
  await p.waitForSelector('.sensor')
  await p.evaluate(key => {
    const station = JSON.parse(localStorage.getItem(key))
    station.devices[0].settings = { delays: [0, 2, 3, 4, 5] }
    localStorage.setItem(key, JSON.stringify(station))
  }, smoke)
  await p.reload()
  await p.click('#admin-nav')
  await login(p)
  await menu(p, 'parameters')
  await button(p, '告警参数')
  assert.equal(await p.inputValue('[name=alarm3-0]'), '0')
  await p.fill('[name=alarm3-0]', '7')
  assert.equal(await p.inputValue('[name=alarm2-0]'), '0')
  await button(p, '设置')
  await confirm(p)
  assert.deepEqual((await get(p, smoke)).devices[0].settings.nightDelays, [7, 2, 3, 4, 5])
}


async function adminLists(p, base) {
  await p.goto(base)
  await p.waitForSelector('.sensor')
  // 排序后第二页只剩原数组下标 0 的记录。
  await p.evaluate(key => {
    const station = JSON.parse(localStorage.getItem(key))
    station.paused = true
    const first = station.devices[0]
    first.settings = { capacity: 45 }
    first.photos = [{ name: '照片', url: '' }]
    station.gateways.push({ name: '网关二', code: 'GW02' })
    for (const id of [9, 10, 11]) {
      station.devices.push({ ...first, id, address: id, name: '设备' + id, location: '继保室' })
    }
    localStorage.setItem(key, JSON.stringify(station))
  }, smoke)
  await p.reload()
  await p.click('#device-nav')
  await login(p)
  const rows = p.locator('.grid-list tbody tr')
  const edit = '.el-dialog input[name=name]'
  const before = (await get(p, smoke)).devices[0]
  const byAddress = p.locator('th.sortable').filter({ hasText: '通讯地址' })
  await byAddress.click()
  await byAddress.click()
  await button(p, '下一页')
  assert.equal(await rows.count(), 1)
  await rows.first().dblclick()
  assert.equal(await p.inputValue(edit), before.name)
  await p.fill(edit, '后台测试设备')
  await p.locator('.el-dialog input[type=number]').first().fill('2')
  await button(p, '确定')
  await p.getByText('同一网关下通讯地址重复').waitFor()
  await p.locator('.el-dialog select').first().selectOption({ label: '网关二' })
  await button(p, '确定')
  await p.waitForSelector(edit, { state: 'hidden' })
  const updated = (await get(p, smoke)).devices[0]
  for (const key of ['loops', 'photos', 'settings', 'outputs']) assert.deepEqual(updated[key], before[key])
  await p.fill('.operations input', '后台测试设备')
  await button(p, '查询')
  assert.equal(await rows.count(), 1)
  assert.match(await rows.first().innerText(), /网关二/)
  await menu(p, 'gateways')
  await rows.last().locator('td').nth(1).dblclick()
  await p.fill(edit, '改名网关')
  const code = p.locator('.el-dialog input').last()
  for (const invalid of ['GW01', 'GW#', 'GW+', 'GW/']) {
    await code.fill(invalid)
    await button(p, '确定')
    assert.ok(await code.isVisible())
  }
  await code.fill('GW03')
  await button(p, '确定')
  await p.waitForSelector(edit, { state: 'hidden' })
  await menu(p, 'locations')
  await rows.first().dblclick()
  await p.fill(edit, '改名位置')
  await button(p, '确定')
  await p.waitForSelector(edit, { state: 'hidden' })
  const devices = (await get(p, smoke)).devices
  assert.equal(devices[0].gateway, '改名网关')
  assert.equal(devices[0].location, '改名位置')
  assert.ok(devices.slice(1).every(d => d.gateway !== '改名网关' && d.location !== '改名位置'))
  await rows.first().click()
  await button(p, '删除')
  await p.getByText('有设备正在使用').waitFor()
  await menu(p, 'devices')
  await button(p, '下一页')
  await rows.first().click()
  await button(p, '删除')
  await confirm(p)
  assert.equal(await rows.count(), 10)
  assert.match(await p.innerText('.pager'), /1\s*\/\s*1/)
  assert.equal((await get(p, smoke)).devices.at(-1).id, 10)
}

export async function audit(browser, base) {
  const cases = [adminLists, legacyParameters, stationTools, reports, navigation, concurrency, permissions, loopSave, parameters, management, historical]
  for (const test of cases) {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } })
    context.setDefaultTimeout(7000)
    const errors = []
    context.on('page', page => page.on('pageerror', e => errors.push(e.message)))
    try {
      await test(await context.newPage(), base)
      assert.deepEqual(errors, [])
      console.log('审计回归通过', test.name)
    } finally {
      await context.close()
    }
  }
}
