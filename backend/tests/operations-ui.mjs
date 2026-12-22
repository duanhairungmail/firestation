import {createRequire} from 'node:module'
import {createInterface} from 'node:readline'
import {mkdtempSync, readFileSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {fileURLToPath} from 'node:url'
import assert from 'node:assert/strict'

const require = createRequire(new URL('../../frontend/package.json',import.meta.url))
const {chromium,_electron} = require('playwright-core')
const pipe = createInterface({input:process.stdin})
const input = pipe[Symbol.asyncIterator]()
const {port,desktopPort,password} = JSON.parse((await input.next()).value)
const base = 'http://127.0.0.1:'+port+'/'
async function inject(changes) {
  console.log('INJECT '+JSON.stringify(changes))
  assert.equal((await input.next()).value,'OK')
}
const errors = []
const writes = []
const browser = await chromium.launch({channel:process.env.BROWSER_CHANNEL || 'chrome'})
let app
let page = await browser.newPage({timezoneId:'America/Los_Angeles',viewport:{width:1280,height:720}})
const button = name=>page.getByRole('button',{name,exact:true})
const click = name=>button(name).click()
const modal = ()=>page.locator('.ops-dialog')
const visible = selector=>page.locator(selector).first().waitFor()
const count = async (active,unconfirmed)=>{
  await page.waitForFunction(([a,u])=>{
    const text = document.querySelector('.ops-strip')?.innerText
    return text?.includes('全站活动 '+a) && text.includes('未确认 '+u)
  },[active,unconfirmed])
}
async function login(client=page) {
  client.setDefaultTimeout(12000)
  client.on('pageerror',e=>errors.push(e.message))
  client.on('console',m=>{if(m.type()==='error') errors.push(m.text())})
  client.on('request',r=>{
    if (r.method()==='POST' && !r.url().endsWith('/session')) writes.push([r.url(),r.postDataJSON()])
  })
  await client.fill('#pass',password)
  await client.click('#login button')
  await client.locator('[data-id=S-A] .signal-line .FRESH').waitFor()
}
async function desktopWindow() {
  app = await _electron.launch({
    executablePath:require('electron'),
    args:['--user-data-dir='+mkdtempSync(join(tmpdir(),'ops-ui-')),fileURLToPath(new URL('../../frontend',import.meta.url))],
    env:{...process.env,FIRE_HTTP_PORT:String(desktopPort)}
  })
  const desktop = await app.firstWindow()
  await login(desktop)
  assert.equal(desktop.url(),base)
  return desktop
}
async function sameReading(clients,value,active,unconfirmed) {
  await Promise.all(clients.map(client=>client.waitForFunction(([v,a,u])=>{
    const text = document.querySelector('.ops-strip')?.innerText || ''
    return document.querySelector('[data-id=S-A] .values b')?.innerText===String(v) &&
      text.includes('全站活动 '+a) && text.includes('未确认 '+u)
  },[value,active,unconfirmed])))
}
async function control(action,outcome='ACKNOWLEDGED') {
  const before = writes.length
  await page.click('[data-action='+action+']')
  assert.equal(writes.length,before)
  await click('确认发送')
  await visible('[data-outcome='+outcome+']')
  assert.equal(writes.length,before+1)
  await click('查询此请求')
  await visible('[data-outcome='+outcome+']')
  assert.equal(writes.length,before+1)
}
async function openControls(id) {
  await page.click('[data-id='+id+'] .device-heading')
  await click('设备控制')
  await visible('[data-action]:enabled')
}
async function checkSettings() {
  const panel=page.locator('.parameters')
  const field=name=>panel.getByLabel(name,{exact:true})
  const change=async (name,value,outcome='VERIFIED')=>{
    await field(name).fill(value)
    const before=writes.length
    await click('设置参数')
    await click('取消')
    assert.equal(writes.length,before)
    await click('设置参数')
    await click('确认写入')
    await visible('[data-setting='+outcome+']')
    assert.equal(writes.length,before+1)
    await click('查询原请求')
    await panel.getByRole('button',{name:'查询原请求',disabled:false}).waitFor()
    assert.equal(writes.length,before+1)
  }
  await click('设备参数')
  assert.equal(await field('参数设备').inputValue(),'S-A')
  await click('读取参数')
  await field('火警 2 阈值').fill('256')
  assert.ok(await button('设置参数').isDisabled())
  await change('火警 2 阈值','207')
  await page.screenshot({path:'target/ops-parameters-smoke.png'})
  await field('参数设备').selectOption('S-B')
  assert.equal(await panel.locator('input').count(),0)
  await click('读取参数')
  assert.equal(await field('火警 2 阈值').inputValue(),'200')
  await click('关闭')
  await click('返回首页')
  await click('剩余电流')
  await visible('[data-id=C-A]')
  await click('系统管理')
  await page.locator('.management .sections').getByText('设备参数设置',{exact:true}).click()
  await click('读取参数')
  assert.equal(await field('6 路阈值').inputValue(),'145')
  await change('6 路阈值','340')
  assert.equal(await field('6 路延时').inputValue(),'151')
  await page.screenshot({path:'target/ops-parameters-current.png'})
  await click('温湿度')
  await click('读取参数')
  await inject({'C-A':{mode:'lost'}})
  await change('温度上限','-3.2','TIMEOUT')
  assert.ok(await button('设置参数').isDisabled())
  await click('读取参数')
  assert.equal(await field('温度上限').inputValue(),'-3.2')
  await panel.getByText('原字 468').waitFor()
  await click('关闭')
  await click('极早期')
  await page.click('[data-id=S-A] .device-heading')
  await click('设备控制')
  await modal().getByText('设置 · 白天告警').waitFor()
  await click('关闭')
  console.log('PASS 设备参数、切换设备、设置预览、校验、回读、丢回执与流水')
}
async function check() {
  // 观察真实音频节点，验证每个页面共用一个上下文。
  await page.addInitScript(()=>{
    window.contexts = []
    window.tones = 0
    window.AudioContext = class extends AudioContext {
      constructor(...args) { super(...args); window.contexts.push(this) }
      createOscillator() { window.tones++; return super.createOscillator() }
    }
  })
  await page.goto(base)
  await login()
  await count(0,0)
  const desktop = await desktopWindow()
  const clients = [page,desktop]
  await sameReading(clients,0,0,0)
  // Windows 桌面滚动条会占据布局宽度，Chrome 无头模式则不占。对齐可用区域后只容许像素取整。
  const viewport = await desktop.evaluate(()=>({width:document.documentElement.clientWidth,height:document.documentElement.clientHeight}))
  await page.setViewportSize(viewport)
  const layout = client=>client.locator('.smoke-grid').evaluate(grid=>{
    const css=getComputedStyle(grid)
    const card=grid.firstElementChild.getBoundingClientRect()
    return {cols:css.gridTemplateColumns.split(' ').length,rows:css.gridTemplateRows.split(' ').length,
      width:card.width,height:card.height,area:[document.documentElement.clientWidth,document.documentElement.clientHeight]}
  })
  const [webGrid,deskGrid] = await Promise.all(clients.map(layout))
  for (const grid of [webGrid,deskGrid]) {
    assert.equal(grid.cols,4)
    assert.equal(grid.rows,2)
  }
  assert.deepEqual(webGrid.area,deskGrid.area)
  for (const key of ['width','height']) {
    assert.ok(Math.abs(webGrid[key]-deskGrid[key])<=1,JSON.stringify({webGrid,deskGrid}))
  }
  for (const client of clients) {
    assert.equal(await client.inputValue('[aria-label=每页台数]'),'8')
    assert.equal(await client.locator('.smoke-card').count(),2)
  }
  await page.setViewportSize({width:1280,height:720})
  await click('试听')
  await page.waitForFunction(()=>window.tones===1)
  await click('启用本机声音')
  await inject({'S-A':{level:4,faults:0x8004},'C-A':{loops:33,faults:2}})
  await sameReading(clients,320,6,6)
  for (const client of clients) {
    const fits = await client.locator('[data-id=S-A].smoke-card').evaluate(card=>{
      const code = card.querySelector('.code')
      return code.clientHeight>=code.scrollHeight && card.scrollHeight<=card.clientHeight+1
    })
    assert.ok(fits,'告警换行后应完整显示设备编号和卡片内容')
  }
  await desktop.screenshot({path:'target/ops-desktop-shared.png'})
  await page.waitForFunction(()=>window.tones>=2)
  await click('本机静音')
  assert.equal(await page.evaluate(()=>window.contexts.length),1)
  assert.equal(writes.length,0)
  assert.match(await page.innerText('[data-id=S-A] .signal-line'),/火警1.*2 项故障/)
  await visible('[data-id=S-A] .block:nth-last-child(1) .FRESH')
  await page.screenshot({path:'target/ops-dashboard.png'})
  await page.selectOption('[aria-label=本页时效]','火警1')
  await visible('[data-id=S-A]')
  await page.selectOption('[aria-label=本页时效]','fault')
  await visible('[data-id=S-A]')
  await page.selectOption('[aria-label=本页时效]','')
  await page.locator('.alarms .event').first().click()
  await visible('.ops-dialog .change')
  await click('关闭')
  assert.equal(writes.length,0)
  await click('告警中心')
  await visible('[data-alarm=SMOKE_LEVEL_4]')
  assert.equal(await modal().locator('tbody tr').count(),6)
  assert.match(await modal().innerText(),/火警1/)
  await page.screenshot({path:'target/ops-alarms.png'})
  await page.click('[data-alarm=SMOKE_LEVEL_4] button')
  // 一次错误响应不得把事件从未确认集合中移除。
  await page.route('**/alarms/*/confirm',route=>route.fulfill({status:200,body:'{'}),{times:1})
  await click('确认此告警')
  await modal().getByRole('alert').waitFor()
  await count(6,6)
  await click('确认此告警')
  await modal().getByText(/已确认 · admin/).waitFor()
  await count(6,5)
  await sameReading(clients,320,6,5)
  await app.close()
  app=undefined
  console.log('PASS 网页和桌面独立登录同一联调站，卡片布局一致，离子数 0 → 320、6 条活动告警及确认同步')
  assert.equal(writes.length,2)
  await click('返回列表')
  await inject({'S-A':{faults:4}})
  await count(5,5)
  await page.click('[data-view=unconfirmed]')
  await page.locator('[data-alarm=FAULT_15]').filter({hasText:'已恢复'}).locator('button').click()
  await click('确认此告警')
  await count(5,4)
  await modal().getByText(/已确认 · admin/).waitFor()
  await click('返回列表')
  await page.click('[data-view=stats]')
  await visible('[data-stat=S-A]')
  assert.deepEqual(await page.locator('[data-stat=S-A] td').allTextContents(),['S-A','3','2','1','1'])
  await page.selectOption('[aria-label=告警设备]','C-A')
  await page.selectOption('[aria-label=告警回路]','6')
  await modal().getByRole('button',{name:'查询',exact:true}).click()
  await visible('[data-stat=C-A]')
  assert.deepEqual(await page.locator('[data-stat=C-A] td').allTextContents(),['C-A','1','1','0','1'])
  await page.click('[data-view=history]')
  await visible('[data-alarm=CURRENT_LIMIT]')
  const download = page.waitForEvent('download')
  await click('导出本页 CSV')
  assert.match(readFileSync(await (await download).path(),'utf8'),/C-A.*6 路.*回路越限/)
  await page.fill('[aria-label=告警终点]','2020-01-01T00:00')
  await modal().getByRole('button',{name:'查询',exact:true}).click()
  await modal().getByText('无匹配记录').waitFor()
  await click('关闭')
  console.log('PASS 全站多异常、提示音、静音无下行、单项恢复、先后确认、统计、回路过滤、时区和 CSV')
  await click('剩余电流')
  await visible('.loop-tile.red')
  for (const key of ['limit','fault','']) {
    await page.selectOption('[aria-label=本页时效]',key)
    await visible('[data-id=C-A].current-card.red')
  }
  assert.deepEqual(await page.locator('.loop-tile').evaluateAll(nodes=>nodes.map(n=>n.classList.contains('red'))),[true,false,false,false,false,true])
  for (const [width,height] of [[1440,900],[1920,1080],[1280,720]]) {
    await page.setViewportSize({width,height})
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth))
    assert.ok(await page.locator('.current-card').evaluate(el=>el.scrollHeight<=el.clientHeight+1 && el.scrollWidth<=el.clientWidth+1),'六路卡片内容越界')
    assert.ok(await page.locator('.pager').evaluate(el=>el.getBoundingClientRect().bottom<=innerHeight),'分页栏未完全显示')
  }
  await page.screenshot({path:'target/ops-current.png'})
  await openControls('C-A')
  assert.equal(await page.locator('[data-action]').count(),1)
  await control('CLEAR')
  assert.ok(writes.at(-1)[0].endsWith('C-A/reset'))
  await inject({'C-A':{replay:true}})
  await modal().getByText('回放模式不匹配').waitFor()
  assert.ok(await page.isDisabled('[data-action=CLEAR]'))
  await count(5,4)
  await inject({'C-A':{replay:false}})
  await visible('[data-action=CLEAR]:enabled')
  await click('关闭')
  await click('返回首页')
  await click('极早期')
  await openControls('S-A')
  await inject({'S-A':{online:false}})
  await modal().getByText('通信超时').waitFor()
  assert.ok(await page.isDisabled('[data-action=RESET]'))
  await count(5,4)
  await inject({'S-A':{online:true}})
  await visible('[data-action=RESET]:enabled')
  await page.click('[data-action=RESET]')
  await click('取消')
  assert.equal(writes.length,4)
  await control('RESET')
  await count(5,4)
  for (const [mode,outcome] of [['reject','REJECTED'],['lost','TIMEOUT'],['wrong','INVALID_REPLY'],['crc','INVALID_REPLY']]) {
    await inject({'S-A':{mode}})
    await control('MUTE',outcome)
  }
  await page.screenshot({path:'target/ops-controls.png'})
  await control('UNMUTE')
  // 下行已执行且 HTTP 响应体损坏时，使用原请求号取回记录。
  await page.route('**/S-A/controls',async route=>{
    const response = await route.fetch()
    await route.fulfill({response,json:{}})
  },{times:1})
  const before = writes.length
  await page.click('[data-action=MUTE]')
  await click('确认发送')
  await modal().getByText(/未取得可靠结果/).waitFor()
  await click('查询此请求')
  await visible('[data-outcome=ACKNOWLEDGED]')
  assert.equal(writes.length,before+1)
  await inject({'S-A':{level:0,faults:0},'C-A':{loops:0,faults:0}})
  await count(0,4)
  await control('TEST_FIRE')
  await count(1,5)
  await control('TEST_STOP')
  await count(0,5)
  await control('TEST_FAULT')
  await count(1,6)
  await control('TEST_STOP')
  await count(0,6)
  await modal().getByRole('button',{name:'下一页'}).click()
  await modal().getByText(/第 2 页/).waitFor()
  await click('关闭')
  console.log('PASS 整机与六路范围、状态失效禁控、复位、拒绝、丢回执、错址、CRC、自检、查询不重发、流水分页')
  await checkSettings()
  await inject({'S-A':{faults:255}})
  await count(8,14)
  await page.getByText(/设备故障.*5 \/ 8/).waitFor()
  await page.route('**/operations/status',route=>route.fulfill({status:200,body:'{'}),{times:1})
  await page.getByText(/保留上次告警/).waitFor()
  await count(8,14)
  await page.getByText(/保留上次告警/).waitFor({state:'hidden'})
  await click('告警中心')
  await page.click('[data-view=history]')
  await modal().getByRole('button',{name:'下一页'}).click()
  await modal().getByText(/第 2 页/).waitFor()
  assert.equal(await modal().locator('tbody tr').count(),6)
  await page.locator('[data-alarm=SMOKE_LEVEL_4] button').click()
  await modal().getByText('事件时间线').waitFor()
  assert.equal(await modal().locator('.change').count(),3)
  await click('查看设备')
  await visible('.signal-panel')
  await click('系统管理')
  await page.locator('.management').getByText('设备告警统计',{exact:true}).click()
  await visible('[data-stat=S-A]')
  await click('关闭')
  await click('退出登录')
  await visible('#login')
  await page.waitForFunction(()=>window.contexts[0].state==='closed')
  await inject({'S-A':{faults:0}})
  page = await desktopWindow()
  await count(0,14)
  await openControls('S-B')
  await control('TEST_FAULT')
  await count(1,15)
  await click('关闭')
  await click('告警确认')
  await page.click('[data-alarm=FAULT_2] button')
  await click('确认此告警')
  await count(1,14)
  await click('关闭')
  await click('设备控制')
  await control('TEST_STOP')
  await count(0,14)
  await click('关闭')
  await click('设备参数')
  await click('读取参数')
  await page.getByLabel('火警 2 阈值',{exact:true}).fill('203')
  await click('设置参数')
  await click('确认写入')
  await visible('[data-setting=VERIFIED]')
  await click('关闭')
  await click('退出登录')
  await visible('#login')
  assert.deepEqual(errors,[])
  console.log('PASS 告警历史分页、退出释放音频、Electron 第二线路故障测试、确认和恢复，无前端错误')
}
try {
  await check()
} catch (e) {
  console.error(errors,(await page.innerText('body')).slice(-1150))
  await page.screenshot({path:'target/ops-failure.png'})
  throw e
} finally {
  pipe.close()
  process.stdin.unref()
  await app?.close()
  await browser.close()
}
