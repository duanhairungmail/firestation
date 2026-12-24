// 只通过浏览器操作后端随包提供的核对页。外部脚本用标准输入通知采样步骤，无须注入页面数据。
import { createRequire } from 'node:module'
import { createInterface } from 'node:readline'
import assert from 'node:assert/strict'
import { join } from 'node:path'

const { chromium } = createRequire(new URL('../../frontend/package.json', import.meta.url))('playwright-core')
const browser = await chromium.launch({channel:process.env.BROWSER_CHANNEL || 'chrome'})
const page = await browser.newPage({viewport:{width:1280, height:760}})
page.setDefaultTimeout(5000)
const errors = []
page.on('pageerror', error => errors.push(error.message))
try {
  for await (const line of createInterface({input:process.stdin})) {
    const {port, password, device, block, values, state, name, sampleId} = JSON.parse(line)
    if (port) {
      await page.goto('http://127.0.0.1:' + port + '/smoke.html')
      await page.waitForSelector('#notice:not(:empty)')
      await page.fill('input', password)
      await page.click('#login button')
      await page.waitForSelector('main:visible')
    } else {
      await page.selectOption('#device', device)
      await page.selectOption('#block', block)
      await page.click('#refresh')
      // 用批次编号和渲染结果同步页面，避免拍下上一次刷新留下的旧表格。
      await page.waitForFunction(({sampleId, state, values}) =>
        !document.querySelector('main').hidden &&
        document.querySelector('tbody code')?.textContent === sampleId &&
        document.querySelectorAll('strong')[state[0]]?.textContent === state[1] &&
        [...document.querySelectorAll('b')].map(b => b.textContent).join() === values.join(),
        {sampleId, state, values})
      assert.equal((await page.innerText('main')).includes('-0.00'), false)
      if (block === 'S01') assert.equal(await page.innerText('tbody tr:first-child td:nth-child(2)'), values[0] + ' 万颗/cc')
      await page.screenshot({path:join(process.argv[2], name + '.png'), fullPage:true})
    }
    assert.deepEqual(errors, [])
    console.log('OK')
  }
} finally {
  await browser.close()
}
