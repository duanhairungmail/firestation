import {createRequire} from 'node:module'
import {readFileSync} from 'node:fs'
import assert from 'node:assert/strict'

const require=createRequire(new URL('../../frontend/package.json',import.meta.url))
const {chromium}=require('playwright-core')
const {port,password,mqtt}=JSON.parse(readFileSync(0,'utf8'))
const browser=await chromium.launch({channel:process.env.BROWSER_CHANNEL||'chrome'})
const page=await browser.newPage({viewport:{width:1024,height:768}})
page.setDefaultTimeout(8000)
const errors=[]
page.on('pageerror',e=>errors.push(e.message))
const click=name=>page.getByRole('button',{name,exact:true}).first().click()
try {
  await page.goto('http://127.0.0.1:'+port)
  await page.getByText('正式站 · 建档停采',{exact:true}).waitFor()
  await page.click('#admin-nav')
  await page.fill('#user','admin')
  await page.fill('#pass',password)
  await page.click('#login .enter')
  if (mqtt) {
    await click('站点信息')
    await click('配置 MQTT')
    await page.selectOption('#mqtt-address','127.0.0.1')
    await page.fill('#mqtt-user','shared')
    await page.fill('#mqtt-password','x'.repeat(129))
    assert.ok(await page.getByRole('button',{name:'保存并启用'}).isDisabled())
    await page.fill('#mqtt-password','1')
    assert.equal(await page.locator('#mqtt-password').getAttribute('type'),'password')
    await page.screenshot({path:'target/zlan-edit.png'})
    await click('保存并启用')
    await page.getByText('监听中',{exact:true}).waitFor()
    const panel=page.locator('.mqtt')
    assert.match(await panel.innerText(),/firetopic\/[a-f0-9]{32}\/down/)
    assert.match(await panel.innerText(),/firetopic\/[a-f0-9]{32}\/up/)
    assert.ok((await panel.innerText()).includes(String(mqtt)))
    assert.ok(await panel.evaluate(el=>el.scrollWidth<=el.clientWidth+1))
    await page.screenshot({path:'target/zlan-info.png'})
    await click('配置 MQTT')
    assert.equal(await page.inputValue('#mqtt-password'),'')
    await click('取消配置')
    assert.deepEqual(errors,[])
    console.log('Chrome 1024×768 配置和启用站端服务、密码不回填、双向主题通过')
  } else {
  await click('网关管理')
  await click('新增网关')
  assert.equal(await page.locator('input[name=key]').count(),0)
  await page.fill('input[name=id]','G1')
  await page.fill('input[name=name]','东侧')
  await page.fill('input[name=port]','1')
  await page.fill('input[name=guardMs]','200')
  await click('保存')
  const gateway=page.locator('[data-object]').first()
  await gateway.waitFor()
  const id=await gateway.getAttribute('data-object')
  assert.match(id,/^[a-f0-9]{32}$/)
  for(const suffix of ['up','down']) assert.ok((await gateway.innerText()).includes('firetopic/'+id+'/'+suffix))
  assert.deepEqual(errors,[])
  console.log('Chrome 1024×768 空站登录、主题生成与新增正式网关通过')
  }
} catch (e) {
  await page.screenshot({path:'target/production-failure.png'})
  throw e
} finally {
  await browser.close()
}
