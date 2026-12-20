// 用隔离站返回的真实样本，只在浏览器内缩短或模拟服务端的有效时间窗口。
import { createRequire } from 'node:module'
import { readFileSync } from 'node:fs'
import assert from 'node:assert/strict'
const { chromium } = createRequire(new URL('../../frontend/package.json', import.meta.url))('playwright-core')
const {port, password} = JSON.parse(readFileSync(0, 'utf8'))
const base = 'http://127.0.0.1:' + port
const browser = await chromium.launch({channel:process.env.BROWSER_CHANNEL || 'chrome'})
try {
  const context = await browser.newContext()
  const page = await context.newPage()
  page.setDefaultTimeout(11000)
  const errors = []
  page.on('pageerror', e => errors.push(e.message))
  const login = async () => {
    await page.fill('[type=password]', password)
    await page.click('form button')
    await page.waitForSelector('[data-id="S-A"]')
  }
  await page.goto(base+'/prototype.html')
  await login()
  await page.selectOption('[aria-label=刷新间隔]','30000')
  await page.waitForSelector('#refresh:enabled')
  let hold = false, release
  const gate = new Promise(resolve => { release = resolve })
  await page.route('**/S-A/latest', async route => {
    const response = await route.fetch()
    if (hold) await gate
    const json = await response.json()
    json.blocks.forEach((b,i) => Object.assign(b, {freshness:'FRESH',reason:null,remainingMs:800+i*1200}))
    await route.fulfill({response, json})
  })
  await page.click('[data-id="S-A"]')
  await page.waitForSelector('[data-block=S01] b.FRESH')
  hold = true
  await page.click('#refresh')
  await page.waitForSelector('[data-block=S01] b:text("待核实")')
  assert.equal(await page.locator('[data-block=S14] b.FRESH').count(),1)
  await page.waitForSelector('[data-block=S14] b:text("待核实")')
  assert.ok((await page.innerText('[data-metric=temperature]')).includes('-3.25'))
  assert.ok(await page.isDisabled('#refresh'))
  release()
  await page.waitForSelector('#refresh:enabled')
  assert.equal(await page.locator('.FRESH').count(),0)
  hold = false
  await page.click('#refresh')
  await page.waitForSelector('[data-block=S01] b.FRESH')
  await page.evaluate(() => {
    Object.defineProperty(document,'hidden',{value:true,configurable:true})
    document.dispatchEvent(new Event('visibilitychange'))
  })
  assert.equal(await page.locator('.FRESH').count(),0)
  await page.evaluate(() => {
    delete document.hidden
    document.dispatchEvent(new Event('visibilitychange'))
  })
  await page.waitForSelector('[data-block=S01] b.FRESH')
  await page.click('[data-history=temperature]')
  await page.waitForSelector('#records td')
  const tab = await context.newPage()
  await tab.goto(base+'/smoke.html')
  await tab.waitForSelector('main:visible')
  await page.waitForSelector('form button')
  assert.equal(await page.locator('main').count(),0)
  await tab.waitForSelector('#login:visible')
  assert.equal(await tab.locator('tbody td').count(),0)
  await page.waitForTimeout(250)
  assert.equal((await context.request.get(base+'/api/v1/station')).status(),401)
  await login()
  await tab.reload()
  await tab.waitForSelector('main:visible')
  await tab.click('#logout')
  await page.waitForSelector('form button')
  assert.equal(await page.locator('main').count(),0)
  // 只改测试响应的时效字段。列表和手动核对页必须同样独立撤销绿色标记。
  const shortWindow = async route => {
    const response = await route.fetch()
    const json = await response.json()
    const rows = json.blocks ?? json.items.flatMap(item => item.blocks)
    rows.forEach(b => Object.assign(b,{freshness:'FRESH', reason:null, remainingMs:1200}))
    await route.fulfill({response,json})
  }
  await page.route('**/api/v1/devices?*',shortWindow)
  await login()
  await page.selectOption('[aria-label=刷新间隔]','30000')
  await page.waitForSelector('td .FRESH')
  await page.waitForSelector('td span:text("待核实")')
  assert.equal(await page.locator('td .FRESH').count(),0)
  await page.route('**/C-A/latest',shortWindow)
  await page.goto(base+'/current.html')
  await page.waitForSelector('#loopState.FRESH')
  const sample = await page.innerText('#loopTime')
  assert.ok(sample.includes('批次'))
  await page.waitForSelector('#loopState:text("待核实")')
  assert.equal(await page.innerText('#loopTime'),sample)
  await page.waitForSelector('form:visible')
  assert.equal(await page.locator('#matrix td, #comparison td').count(),0)
  console.log('R02/R07 list, manual page deadlines and clearing PASS')
  assert.deepEqual(errors,[])
  console.log('R02/R07 staggered expiry, slow request, visibility, static history, auto-refresh, logout PASS')
} finally { await browser.close() }
