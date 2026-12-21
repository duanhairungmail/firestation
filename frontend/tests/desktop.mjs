import assert from 'node:assert/strict'
import { mkdtemp } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { chromium, _electron as electron } from 'playwright-core'
import { preview } from 'vite'

// 预览同一份正式构建，仅检查登录页和旧书签。登录后的回归由临时站负责。
const profile = await mkdtemp(join(tmpdir(), 'firestation-qa-'))
const server = await preview({ preview: { host:'127.0.0.1', port:0 } })
let browser, app
try {
  const home = server.resolvedUrls.local[0]
  browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'chrome' })
  const page = await browser.newPage()
  await page.goto(home+'vue.html#current')
  await page.waitForSelector('#login')
  assert.equal(page.url(),home+'#current')
  app = await electron.launch({
    args: ['--user-data-dir='+profile, '.'],
    env: { ...process.env, FIRE_HTTP_PORT:new URL(home).port },
    timeout:15000
  })
  const desktop = await app.firstWindow()
  await desktop.waitForSelector('#login')
  assert.equal(desktop.url(),home)
  assert.equal(await desktop.innerText('#login'),await page.innerText('#login'))
  assert.match(await desktop.innerText('#login'),/站端登录/)
  console.log('旧书签跳转及浏览器、Electron 正式登录页通过')
} finally {
  await app?.close()
  await browser?.close()
  await server.close()
}
