import assert from 'node:assert/strict'
import { mkdtemp } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'
import { _electron as electron } from 'playwright-core'

// 独立的临时用户目录隔离桌面端已有配置，测试退出时关闭本次创建的窗口。
const profile = await mkdtemp(join(tmpdir(), 'firestation-qa-'))
const app = await electron.launch({ args: ['--user-data-dir=' + profile, '.', '--demo'], timeout: 15000 })
try {
  const page = await app.firstWindow({ timeout: 10000 })
  page.setDefaultTimeout(8000)
  await page.waitForSelector('.station-device')
  assert.equal(page.url(), pathToFileURL(join(process.cwd(), 'dist/vue.html')).href)
  assert.equal(await page.locator('.station-device').count(), 8)
  await page.click('#switch-mode')
  await page.waitForSelector('.loop-tile')
  assert.equal(await page.locator('.loop-tile').count(), 36)
  await page.locator('.loop-tile').nth(8).click()
  await page.waitForSelector('.trend canvas')
  assert.equal(await page.locator('.dd-loop .active').innerText(), '3')
  console.log('Electron 离线加载、模块切换和第 09 路趋势通过')
} finally {
  await app.close()
}
