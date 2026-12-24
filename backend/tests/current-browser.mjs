// 只从页面读文本。Python 端按分册独立预期校验，不向 DOM 或应用注入预期值。
import { createRequire } from 'node:module'
import assert from 'node:assert/strict'
import { join } from 'node:path'
import { readFileSync } from 'node:fs'

const { chromium } = createRequire(new URL('../../frontend/package.json',import.meta.url))('playwright-core')
const {port,password,sample,waves} = JSON.parse(readFileSync(0,'utf8'))
const browser = await chromium.launch({channel:process.env.BROWSER_CHANNEL || 'chrome'})
const page = await browser.newPage({viewport:{width:1280,height:900}})
page.setDefaultTimeout(5000)
const errors = []
page.on('pageerror',e => errors.push(e.message))
const capture = name => page.screenshot({path:join(process.argv[2],name+'.png'),fullPage:true})
const table = selector => page.locator(selector+' tr').evaluateAll(rows =>
  rows.filter(r => r.querySelector('td')).map(r => [...r.cells].map(c => c.textContent)))
try {
  await page.goto('http://127.0.0.1:'+port+'/current.html')
  await page.fill('input',password)
  await page.click('form button')
  await page.waitForSelector('main:visible')
  for (const field of ['#loopTime','#batch']) assert.ok((await page.innerText(field)).includes(sample))
  const matrix = await table('#matrix')
  assert.ok(matrix[2][0].includes('未启用'))
  const details = []
  for (let n=1;n<=6;n++) {
    await page.selectOption('#loop',String(n))
    details.push(await table('#comparison'))
  }
  await capture('B02')
  await page.selectOption('#loop','1')
  // 逐批向前读到 B04 的五个批次。返回最新并刷新后重走一遍，确保未重复缩放。
  async function walk() {
    const result = {}
    while (true) {
      const title = await page.innerText('#batch')
      const sid = waves.find(id => title.includes(id))
      if (sid) {
        result[sid] = (await table('#comparison'))[3]
        if (sid === waves.at(-1)) await capture('B04')
      }
      if (await page.isDisabled('#older')) break
      await page.click('#older')
    }
    assert.equal(Object.keys(result).length,5)
    return result
  }
  const values = await walk()
  await page.click('#newer')
  await page.click('#refresh')
  await page.waitForFunction(id => document.querySelector('#batch').textContent.includes(id),sample)
  assert.deepEqual(await walk(),values)
  await page.selectOption('#block','C00')
  await page.waitForSelector('#comparison tr:nth-child(2) td:first-child:text("statusWord4")')
  const status = await table('#comparison')
  assert.deepEqual(status.map(r => r.slice(0,4)),[['statusWord4','4','65535','0xFFFF'],['statusWord5','5','65535','0xFFFF']])
  assert.ok((await page.innerText('#wordState')).includes('OFFLINE'))
  await capture('C-T07')
  assert.deepEqual(errors,[])
  console.log(JSON.stringify({matrix,details,waves:values,status}))
} finally {
  await browser.close()
}
