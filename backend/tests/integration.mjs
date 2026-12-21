import { createRequire } from 'node:module'
import { readFileSync, mkdtempSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import assert from 'node:assert/strict'
const { chromium, _electron } = createRequire(new URL('../../frontend/package.json', import.meta.url))('playwright-core')
const {port, password, mode} = JSON.parse(readFileSync(0, 'utf8'))
const base = 'http://127.0.0.1:' + port
const browser = await chromium.launch({channel:process.env.BROWSER_CHANNEL || 'chrome'})
const page = await browser.newPage({timezoneId:'America/Los_Angeles', viewport:{width:1280,height:720}})
page.setDefaultTimeout(8000)
const errors = []
page.on('pageerror', e => errors.push(e.message))
page.on('request', req => {
  if (req.method() !== 'GET' && !req.url().endsWith('/api/v1/session')) errors.push(req.url())
})
const click = name => page.getByRole('button',{name,exact:true}).click()
// 比较两个客户端实际引用的入口脚本和样式，防止桌面端意外加载另一份构建。
const resources = windowPage => windowPage.evaluate(() => ({
  scripts: Array.from(document.querySelectorAll('script[type=module][src]'), el => el.src),
  styles: Array.from(document.querySelectorAll('link[rel=stylesheet]'), el => el.href),
}))
async function login(secret) {
  await page.fill('#pass', secret)
  await click('登录')
}
async function check() {
  // 原来的演示地址和首页必须走同一套站端登录、权限和数据源。
  await page.goto(mode === 'sc' ? base+'/vue.html' : base)
  assert.equal(page.url(),base+'/')
  const assets = await resources(page)
  assert.ok(assets.scripts.length && assets.styles.length)
  assert.equal(await page.locator('main').count(),0)
  if (mode === 'sc') {
    await login('wrong')
    await page.getByText(/口令错误/).waitFor()
  }
  await login(password)
  await page.locator('[data-id]').waitFor()
  if (mode === 'live') {
    await page.waitForSelector('.FRESH')
    await page.screenshot({path:'target/online-smoke.png'})
    await page.click('.device-heading')
    const batch = page.locator('[data-block=S14] p')
    const previous = await batch.innerText()
    await page.waitForFunction(old => document.querySelector('[data-block=S14] p')?.innerText !== old,previous)
    await page.selectOption('[aria-label=刷新间隔]','30')
    await page.waitForSelector('#refresh:enabled')
    // 仅在此处模拟读库失败，验证保留旧值、撤销有效和显式恢复。
    await page.route('**/S-A/latest',route=>route.fulfill({status:503,json:{message:'模拟读库失败'}}),{times:1})
    await page.click('#refresh')
    await page.getByText(/模拟读库失败/).waitFor()
    assert.equal(await page.locator('.FRESH').count(),0)
    assert.match(await page.innerText('[data-metric=temperature]'),/-3\.25/)
    await click('重试')
    await page.waitForSelector('.FRESH')
    await page.click('[data-history=temperature]')
    await page.waitForSelector('tbody td')
    await page.locator('input[type=datetime-local]').first().fill('2020-01-01T00:00')
    await page.locator('input[type=datetime-local]').last().fill('2020-01-02T00:00')
    await click('查询')
    await page.getByText('该时段无匹配样本').waitFor()
    await page.evaluate(()=>new BroadcastChannel('station-session').postMessage('logout'))
    await page.waitForSelector('#login')
    assert.equal(await page.locator('#records').count(),0)
    console.log('在采自动刷新、读库失败提示、撤销有效、恢复、空窗和跨页清屏通过')
    return
  }
  if (mode !== 'sc') {
    const module = mode === 'c' ? 'current' : 'smoke'
    assert.equal(await page.locator('[data-module]').count(),1)
    assert.equal(await page.locator('[data-module]').getAttribute('data-module'),module)
    assert.equal(await page.locator('.UNKNOWN').count(),2)
    await page.locator('#login').waitFor()
    assert.equal(await page.locator('main').count(),0)
    console.log(mode,'单模块、缺测和绝对会话到期清屏通过')
    return
  }
  assert.equal(await page.locator('.FRESH').count(),0)
  // 核对新版入口与真实采集点，浏览器时区故意与站端不同。
  await page.waitForSelector('.live circle')
  await click('告警中心')
  const dialog = page.locator('dialog.management')
  const content = dialog.locator('.management-content')
  assert.match(await content.innerText(),/告警记录暂未开放/)
  assert.equal(await content.locator('button:enabled,input:enabled').count(),0)
  await click('关闭')
  await click('系统管理')
  assert.match(await content.innerText(),/Asia\/Shanghai/)
  await dialog.getByText('设备统计',{exact:true}).click()
  assert.deepEqual(await content.locator('tbody tr').first().locator('td').allTextContents(),['极早期','1','2'])
  await dialog.getByText('设备管理',{exact:true}).click()
  assert.equal(await content.locator('tbody tr').count(),2)
  assert.match(await content.innerText(),/S-A/)
  assert.equal(await content.getByRole('button',{name:'新增'}).isDisabled(),true)
  await page.screenshot({path:'target/online-management.png'})
  await click('查看设备台账')
  await dialog.waitFor({state:'detached'})
  assert.match(await page.innerText('.ledger'),/S-A/)
  await page.locator('#device-nav').click()
  await dialog.getByText('网关管理',{exact:true}).click()
  assert.match(await content.innerText(),/L1/)
  await click('关闭')
  await click('实时监测')
  await click('设备台账')
  assert.match(await page.innerText('.ledger'),/S-A/)
  await click('实时监测')
  await click('历史报表')
  await page.waitForSelector('#records tbody td')
  assert.match(await page.innerText('#records h3'),/热释离子数/)
  await click('实时监测')
  await page.waitForSelector('[data-id]')
  assert.match(await page.innerText('[data-id="S-A"]'),/-3\.25/)
  assert.equal(await page.locator('.values b').first().innerText(),'0')
  await page.fill('[aria-label="设备筛选"]','missing')
  await click('查询')
  await page.getByText('无匹配设备').waitFor()
  await click('重置')
  await page.click('.device-heading')
  assert.equal(await page.getByRole('button',{name:'消音'}).isDisabled(),true)
  await click('设备参数')
  assert.match(await dialog.innerText(),/暂未开放/)
  assert.equal(await content.locator('button:enabled,input:enabled').count(),0)
  await page.keyboard.press('Escape')
  await dialog.waitFor({state:'detached'})
  await page.click('[data-history=temperature]')
  await page.waitForSelector('.trend canvas')
  assert.equal(await page.locator('#records tbody tr').count(),20)
  assert.match(await page.innerText('tbody'),/-3\.25/)
  const sample = await page.locator('tbody tr').first().locator('td').nth(4).innerText()
  const download = page.waitForEvent('download')
  await click('导出本页 CSV')
  const csv = readFileSync(await (await download).path(),'utf8')
  assert.ok(csv.includes(sample) && csv.includes('-3.25') && csv.includes('14=1 15=325'))
  await click('下一页')
  await page.getByText('第 2 页',{exact:false}).waitFor()
  assert.ok(await page.locator('tbody tr').count() > 0)
  await click('上一页')
  await page.getByText(sample).waitFor()
  await click('返回详情')
  await click('原帧核对')
  await page.getByText(sample).waitFor()
  await click('返回详情')
  await click('返回首页')
  await click('剩余电流')
  await page.waitForSelector('.loop-tile')
  await page.waitForSelector('.live circle')
  for (const [width,height] of [[1440,900],[1920,1080],[1280,720]]) {
    await page.setViewportSize({width,height})
    assert.ok(await page.locator('.deck').evaluate(el=>el.scrollHeight<=el.clientHeight+1 && document.documentElement.scrollWidth<=innerWidth),'单台设备卡片超出可见区域')
  }
  await page.screenshot({path:'target/online-current.png'})
  assert.equal(await page.locator('.loop-tile').count(),6)
  await page.locator('.loop-tile').last().click()
  await page.waitForSelector('[data-metric=totalLeakage]')
  assert.equal(await page.locator('[data-block=C72] tbody tr').count(),8)
  assert.equal(await page.locator('[data-block=C00] tbody tr').count(),2)
  assert.match(await page.innerText('[data-metric=totalLeakage]'),/80/)
  assert.match(await page.innerText('[data-metric=statusWord4]'),/0x0001/)
  const history = page.waitForRequest(r => r.url().includes('/history?'))
  await page.click('[data-history=totalLeakage]')
  assert.equal(new URL((await history).url()).searchParams.get('loopNo'),'6')
  await page.waitForSelector('#records tbody td')
  assert.equal(await page.locator('tbody tr').first().locator('td').nth(1).innerText(),'80')
  await click('返回详情')
  await page.click('[data-history=statusWord4]')
  await page.waitForSelector('#records tbody td')
  assert.match(await page.innerText('tbody'),/0x0001/)
  const done = page.waitForResponse(r => r.request().method()==='DELETE')
  await click('退出登录')
  assert.equal((await done).status(),204)
  await page.waitForSelector('#login')
  assert.equal((await page.request.get(base+'/api/v1/station')).status(),401)
  assert.deepEqual(await page.evaluate(()=>Object.keys(localStorage)),[])
  console.log('双模块登录、筛选、零值、负温度、分页、CSV、原帧、回路、状态字和退出通过')
  const frontend = fileURLToPath(new URL('../../frontend', import.meta.url))
  const app = await _electron.launch({
    executablePath:createRequire(new URL('../../frontend/package.json',import.meta.url))('electron'),
    args:['--user-data-dir='+mkdtempSync(join(tmpdir(),'station-online-')),frontend],
    env:{...process.env,FIRE_HTTP_PORT:String(port)}
  })
  try {
    const desktop = await app.firstWindow()
    await desktop.fill('#pass',password)
    assert.deepEqual(await resources(desktop),assets)
    await desktop.click('#login button')
    await desktop.waitForSelector('[data-id="S-A"]')
    assert.equal(desktop.url(),base+'/')
    await desktop.click('[data-module=current]')
    await desktop.waitForSelector('.loop-tile')
    assert.equal(await desktop.locator('.loop-tile').count(),6)
    console.log('浏览器、Electron 同源入口脚本与样式一致，桌面登录和双模块切换通过')
  } finally { await app.close() }
}
try {
  await check()
  assert.deepEqual(errors,[])
} catch (e) {
  console.error(errors,(await page.innerText('body')).slice(0,600))
  throw e
} finally { await browser.close() }
