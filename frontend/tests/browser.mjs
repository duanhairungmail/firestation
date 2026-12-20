import { audit } from './audit.mjs'
import assert from 'node:assert/strict'
import { chromium } from 'playwright-core'
import { preview } from 'vite'

// 测试使用独立浏览器上下文，避免修改值班机已有的本地配置和日志。
const server = await preview({ preview: { host: '127.0.0.1', port: 0 } })
let browser
try {
  browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'chrome' })
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } })
  page.setDefaultTimeout(7000)
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  page.on('response', response => {
    if (response.status() >= 400) errors.push(response.url())
  })
  const base = server.resolvedUrls.local[0] + 'vue.html'
  const click = name => page.getByRole('button', { name, exact: true }).click()
  async function login(account) {
    await page.fill('#user', account)
    await page.fill('#pass', 'demo')
    await page.click('#login .enter')
    await page.waitForSelector('#login', { state: 'hidden' })
  }
  async function screen(selector, count) {
    await page.waitForSelector(selector)
    assert.equal(await page.locator(selector).count(), count)
    for (const [width, height] of [[1280, 720], [1920, 1080], [1440, 900]]) {
      await page.setViewportSize({ width, height })
      assert.ok(await page.evaluate(() => {
        const app = document.querySelector('#app')
        return app.scrollWidth <= innerWidth && app.scrollHeight <= innerHeight
      }), selector + ' 超出桌面显示范围')
    }
  }

  await page.goto(base)
  await screen('.station-device', 8)
  assert.equal(await page.locator('.ref').count(), 5)
  await page.locator('.station-device').filter({ hasText: '高压开关室' }).click()
  await page.waitForSelector('.trend canvas')
  await click('设备参数')
  await login('admin')
  await click('告警参数')
  await click('关闭')
  await click('返回首页')
  await page.click('#switch-mode')
  await screen('.loop-tile', 36)
  assert.match(await page.locator('.loop-tile').nth(8).innerText(), /告警/)
  assert.match(await page.locator('.loop-tile').nth(25).innerText(), /故障/)
  await page.locator('.loop-tile').nth(8).click()
  assert.match(await page.locator('.dd-head b').innerText(), /02/)
  assert.equal(await page.locator('.dd-loop .active').innerText(), '3')
  await click('设备设置')
  await click('IR设置')
  await click('关闭')
  assert.equal(await page.locator('.dd-loop .active').innerText(), '3')
  await click('历史数据')
  await page.waitForSelector('.rec-body canvas')
  const download = page.waitForEvent('download')
  await page.click('.rec-export')
  assert.match((await download).suggestedFilename(), /\.csv$/i)
  await page.click('.rec-close')
  await click('返回首页')
  await page.click('#admin-nav')
  await page.click('[data-op="menu"]')
  await page.click('[data-op="devices"]')
  await page.waitForSelector('[data-op="add"]')
  await page.click('[data-op="home"]')
  await click('退出登录')
  console.log('两种首页、参数弹窗、第 09 路定位、历史导出与管理员菜单通过')

  // 受限角色从管理入口登录，应直接进入各自的数据页。
  for (const [account, role, tabs] of [['oper', '操作员', 4], ['audit', '审计员', 1]]) {
    await page.goto(base + '#smoke')
    await page.click('#admin-nav')
    await login(account)
    assert.ok((await page.locator('.role-screen header').innerText()).includes(role))
    await page.click('[data-op="menu"]')
    assert.equal(await page.locator('.role-screen aside button').count(), tabs)
    assert.equal(await page.locator('.adm').count(), 0)
    await page.click('[data-op="home"]')
  }
  await page.goto(base + '#current')
  await page.waitForSelector('.loop-tile')
  assert.deepEqual(errors, [])
  console.log('演示入口、操作员与审计员菜单通过')
  await audit(browser, base)
} finally {
  await browser?.close()
  await server.close()
}
