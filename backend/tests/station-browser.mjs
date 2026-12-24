// 阶段 08。只操作 JAR 返回的页面，通过标准输入接收临时口令。日志仅保存可见文本和脱敏事件。
import { createRequire } from 'node:module'
import { createInterface } from 'node:readline'
import { join } from 'node:path'
import assert from 'node:assert/strict'
const { chromium } = createRequire(new URL('../../frontend/package.json', import.meta.url))('playwright-core')
const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'chrome' })
const wide = {width:1440,height:960}
const page = await browser.newPage({ viewport:wide, timezoneId:'America/New_York' })
page.setDefaultTimeout(6000)
const errors = [], messages = [], paths = []
page.on('pageerror', e => { errors.push(e.message); console.error(e.message) })
page.on('console', e => messages.push(e.text()))
page.on('request', req => {
  const url = new URL(req.url())
  if (url.protocol === 'http:') {
    assert.equal(url.hostname,'127.0.0.1')
    if (url.pathname.startsWith('/api/')) paths.push(url.pathname)
  }
})
const click = selector => page.click(selector)
const select = (selector,value) => page.selectOption(selector,value)
const capture = name => page.screenshot({ path:join(process.argv[2], name+'.png'),fullPage:true })
const waitText = (selector,s) => page.waitForFunction(([sel,t]) =>
  document.querySelector(sel)?.textContent.includes(t),[selector,s])
const ids = selector => page.locator(selector).evaluateAll(rows => rows.map(r => r.dataset.sample))
const matrix = () => page.locator('#matrix tbody tr').evaluateAll(rows =>
  rows.map(r => [...r.cells].slice(1).map(c => c.textContent)))
let secret
async function command(c) {
  if (c.port) {
    secret = c.password
    // B08 核对历史原型，正式根路径的浏览器和桌面端由 integration 和 connected 覆盖。
    await page.goto('http://127.0.0.1:'+c.port+'/prototype.html')
    await page.fill('[type=password]',secret)
    await click('form button')
    await page.waitForSelector('[data-id]')
    assert.deepEqual(paths.slice(0,3),['/api/v1/session','/api/v1/station','/api/v1/devices'])
    assert.deepEqual(await page.locator('#module option').evaluateAll(list=>list.slice(1).map(x=>x.value)),c.modules)
    await capture('list')
    await click('[data-id="'+c.device+'"]')
    await page.waitForSelector('[data-block]')
    await select('[aria-label=刷新间隔]','30000')
    await page.waitForSelector('#refresh:enabled')
    return {browser:browser.version(),modules:c.modules}
  }
  const output = {}
  if (c.device) {
    // 两次 HTTP 读取之间可能恰好跨过 E。用浏览器自己刚收到的时效判定比对页面，
    // 同时仍与 Python 独立读取的 sampleId 和原值交叉核对。
    const pending=page.waitForResponse(r=>r.url().endsWith('/'+c.device+'/latest') && r.ok())
    const start = performance.now()
    if (await page.inputValue('#device')!==c.device) await select('#device',c.device)
    else await click('#refresh')
    await page.waitForSelector('#refresh:enabled')
    await page.waitForSelector('[data-block]')
    output.refreshMs = +(performance.now()-start).toFixed(2)
    output.snapshot=await (await pending).json()
    for (const b of c.blocks) {
      const selector = '[data-block="'+b.block+'"]'
      if (b.sampleId) await waitText(selector,b.sampleId)
      const actual=output.snapshot.blocks.find(x=>x.block===b.block)
      assert.equal(actual.sampleId,b.sampleId)
      if (c.states) assert.ok((await page.innerText(selector+' b')).startsWith(c.states[actual.freshness]))
      if (b.block.startsWith('S')) {
        for (const p of b.reading.points) {
          const value = await page.innerText('[data-metric="'+p.metric+'"]')
          assert.equal(value.split(' ')[0],String(p.value ?? '—'))
          assert.ok(value.includes(p.unit))
        }
      } else if (b.block==='C72') {
        output.matrix = await matrix()
        assert.equal(output.matrix.length,6)
        for(let n=1;n<=6;n++) assert.deepEqual(output.matrix[n-1],
          b.reading.points.filter(p=>p.scopeNo===n).map(p=>String(p.raw ?? '—')))
      } else {
        for(const p of b.reading.points) await waitText('[data-history="'+p.metric+'"]',p.hex || '—')
      }
    }
    if(c.expand && !(await page.locator('#compare').evaluate(el=>el.open))) await click('#compare summary')
    // 逐个展开时不使用随 open 状态变化的下标，避免第一项展开后第二项移到首位。
    if(c.words) for(const b of c.blocks) await click('[data-block="'+b.block+'"] details summary')
  }
  if(c.narrow) {
    await page.setViewportSize({width:760,height:880})
    if(await page.locator('#matrix').count()) {
      const shift = await page.locator('#matrix').evaluate(t=>{
        const box=t.parentElement, cell=t.rows[1].cells[0], x=cell.getBoundingClientRect().x
        box.scrollLeft=box.scrollWidth
        return [box.scrollLeft,cell.getBoundingClientRect().x-x]
      })
      assert.ok(shift[0]>0 && Math.abs(shift[1])<2)
    }
    await capture(c.name+'-narrow')
    await page.setViewportSize(wide)
  }
  if(c.history) {
    await click('[data-history="'+c.history+'"]')
    await page.waitForSelector('#records td')
    output.ids = await ids('#records tbody tr')
    assert.deepEqual(output.ids,c.ids)
    assert.deepEqual(await ids('.plot i'),[...c.ids].reverse())
  }
  if(c.race) {
    // 延迟真实响应，页面主动取消时 route.fulfill 允许被浏览器丢弃。
    let release, started, done
    const gate=new Promise(r=>release=r), arrived=new Promise(r=>started=r), ended=new Promise(r=>done=r)
    await page.route('**/S-A/latest',async route=>{
      const response=await route.fetch()
      started()
      await gate
      try { await route.fulfill({response}) } finally { done() }
    },{times:1})
    await select('#device','S-A')
    await arrived
    await select('#device','S-B')
    await waitText('[data-block=S01]',c.race)
    release()
    await ended
    await page.waitForTimeout(120)
    assert.equal(await page.inputValue('#device'),'S-B')
    assert.ok((await page.innerText('main')).includes('极早期二号'))
    await waitText('[data-block=S01]',c.race)
    await waitText('[data-metric=smokeline]','777')
  }
  if(c.loops) {
    await click('#back')
    await page.fill('#keyword','剩余')
    await click('[data-id="C-A"]')
    await click('[data-loop="6"]')
    await click('[data-loop="1"]')
    await click('[data-loop="6"]')
    await click('#compare summary')
    await click('[data-history=fundamental]')
    await page.waitForSelector('#records td')
    assert.equal(await page.inputValue('#loop'),'6')
    await click('#back')
    assert.equal(await page.inputValue('#keyword'),'剩余')
    await page.waitForSelector('tr.chosen')
    await click('[data-id="C-A"]')
    await waitText('#compare summary','第 6 路')
    await click('#compare summary')
    await click('[data-history=fundamental]')
    await page.waitForSelector('#records td')
    assert.equal(await page.inputValue('#loop'),'6')
  }
  if(c.window) {
    await select('#loop','1')
    await select('#limit','2')
    await page.fill('#from','2026-12-18T23:59:59.999')
    await page.fill('#to','2026-12-19T00:00:00.001')
    output.ids=[]
    for(let i=0;i<3;i++) {
      if(i) await click('#next')
      await page.waitForSelector('#records td')
      const batch = await ids('#records tbody tr')
      assert.deepEqual(await ids('.plot i'),[...batch].reverse())
      output.ids.push(...batch)
      await capture('U04-'+i)
    }
    assert.deepEqual(output.ids,c.window)
    assert.ok(await page.isDisabled('#next'))
    await select('#loop','6')
    await page.waitForSelector('#records td')
    assert.ok(await page.isDisabled('#prev'))
    await click('#back')
    await click('[data-id="C-A"]')
    await page.waitForSelector('#matrix')
  }
  if(c.failure) {
    if(c.failure==='net') await page.context().setOffline(true)
    await click('#refresh')
    await waitText('[role=alert]',c.failure==='net'?'连接失败':'存储不可用')
    await waitText('[data-block]','未核实')
    if(c.failure==='net') await page.context().setOffline(false)
  }
  if(c.recover) {
    await click('#refresh')
    await page.waitForSelector('#refresh:enabled')
    assert.equal(await page.locator('[role=alert]').count(),0)
    assert.ok((await page.innerText('main')).includes('设备详情'))
  }
  if(c.logout) {
    await click('[data-history=statusWord4]')
    await page.waitForSelector('#records td')
    await Promise.all([page.waitForResponse(r=>r.request().method()==='DELETE' && r.status()===204),click('#logout')])
    await page.goto(new URL('/index.html',page.url()).href)
    await page.goBack()
    await page.waitForSelector('form button')
    assert.equal(await page.locator('main').count(),0)
    assert.equal((await page.request.get(new URL('/api/v1/devices',page.url()).href)).status(),401)
    await page.fill('[type=password]',secret)
    await click('form button')
    await page.waitForSelector('[data-id]')
    await page.context().clearCookies()
    await click('#refresh')
    await waitText('[role=alert]','会话已失效')
    assert.equal(await page.locator('main').count(),0)
    output.events=messages.filter(m=>m.includes('站内')||m.includes('会话'))
  }
  if(c.name) await capture(c.name)
  assert.deepEqual(errors,[])
  assert.ok(!messages.some(m=>m.includes(secret)||m.includes('JSESSIONID')))
  output.text=await page.innerText('body')
  return output
}
try {
  for await(const line of createInterface({input:process.stdin})) {
    const result=await command(JSON.parse(line))
    console.log(JSON.stringify(result))
  }
} finally { await browser.close() }
