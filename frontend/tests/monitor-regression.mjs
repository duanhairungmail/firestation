import assert from 'node:assert/strict'
import {readFile} from 'node:fs/promises'
import {chromium} from 'playwright-core'
import {preview} from 'vite'

const server=await preview({preview:{host:'127.0.0.1',port:0}})
let browser
try {
  browser=await chromium.launch({channel:process.env.BROWSER_CHANNEL||'chrome'})
  const page=await browser.newPage({timezoneId:'America/Los_Angeles'})
  page.setDefaultTimeout(9000)
  const errors=[]
  page.on('pageerror',e=>errors.push(e.message))
  const click=name=>page.getByRole('button',{name,exact:true}).first().click()
  const home=server.resolvedUrls.local[0]
  const station={stationId:'T',name:'测试',runId:'r',modules:['smoke'],simulation:false,operationsEnabled:false,
    serverTime:Date.parse('2026-12-24T23:58:00+08:00'),plans:[],devices:[],networkRevision:1,profileRevision:1,
    pollingEnabled:false,brokerState:'OFFLINE',storageState:'OK',pausedBuses:[],lines:[]}
  const service={stationId:'T',revision:'a',listening:true,enabled:true,passwordSet:true,username:'local',
    address:'127.0.0.1',addresses:['127.0.0.1'],port:1883,subscribers:{}}
  let offline=false,networkFailed=true,role='admin',delayReport=false,releaseReport
  const ranges=[]
  await page.route('**/api/v1/**',async route=>{
    const url=new URL(route.request().url()),q=url.searchParams
    const path=url.pathname.split('/api/v1/')[1]
    const headers={'X-Session-Remaining-Ms':'1200000'}
    const ok=json=>route.fulfill({json,headers})
    if(path==='session') return route.fulfill({status:204,headers:{...headers,'X-Station-Role':role,'X-Station-Account':role}})
    if(path==='live/station'&&offline) return route.abort()
    if(['live/station','station','workspace'].includes(path)) return ok(station)
    if(path==='station/profile') return ok({stationId:'T',revision:1,fields:{name:'测试',code:'T',user:'',mqtt:'',server:'',address:''}})
    if(path==='network') return networkFailed?route.abort():ok({stationId:'T',revision:1,devices:[],gateways:[],buses:[]})
    if(path==='station/mqtt') {
      if(route.request().method()==='PUT') {
        if(route.request().postDataJSON().enabled) return route.fulfill({status:409,json:{message:'保存冲突'},headers})
        Object.assign(service,{enabled:false,listening:false,revision:'b'})
      }
      return ok(service)
    }
    if(path==='operator/meters'||path==='peripherals') return ok([])
    if(path==='reports/meters') {
      const from=Number(q.get('from')),to=Number(q.get('to')),limit=Number(q.get('limit')),start=(Number(q.get('page'))-1)*limit
      ranges.push([from,to])
      if(delayReport) await new Promise(resolve=>releaseReport=resolve)
      const items=Array.from({length:Math.min(limit,101-start)},(_,i)=>({sampleId:'S'+(start+i),model:'M',values:{},
        version:1,words:[1],frame:'00',receivedAt:from+1000*(start+i)}))
      return ok({items,total:101,ceiling:101})
    }
    if(path.endsWith('devices')) return ok({items:[],nextCursor:null})
    throw Error(path)
  })
  await page.goto(home)
  await page.locator('#refresh:enabled').waitFor()
  offline=true
  await page.click('#refresh')
  const retry=page.getByText(/正在自动重试/)
  await retry.waitFor()
  offline=false
  await page.evaluate(()=>{
    for(const hidden of [true,false,true,false]){
      Object.defineProperty(document,'hidden',{value:hidden,configurable:true})
      document.dispatchEvent(new Event('visibilitychange'))
    }
    delete document.hidden
  })
  await retry.waitFor({state:'hidden',timeout:4000})
  console.log('PASS 公共监测断线、反复切换可见性及恢复')

  const login=async()=>{
    await page.fill('#user',role)
    await page.fill('#pass','fixture')
    await page.click('#login .enter')
  }
  await page.click('#admin-nav')
  await login()
  const panel=page.locator('.mqtt')
  await panel.getByRole('alert').first().waitFor()
  networkFailed=false
  await panel.getByRole('alert').first().waitFor({state:'hidden'})
  await click('配置 MQTT')
  await page.fill('#mqtt-user','draft')
  page.on('dialog',dialog=>dialog.accept())
  await click('保存并重连')
  await panel.getByText('保存冲突').waitFor()
  await page.waitForResponse(r=>r.url().endsWith('/station/mqtt')&&r.request().method()==='GET')
  assert.equal(await page.inputValue('#mqtt-user'),'draft')
  assert.ok(await panel.getByText('保存冲突').isVisible())
  await click('取消配置')
  await click('关闭服务')
  const closed=panel.getByText(/已关闭内置/)
  await closed.waitFor()
  Object.assign(service,{revision:'c',enabled:true,listening:true})
  await panel.getByText('监听中',{exact:true}).waitFor()
  assert.equal(await closed.count(),0)
  console.log('PASS 清单读取恢复、保留保存错误与草稿、另一窗口更新版本清除旧提示')

  role='oper'
  Object.assign(station,{simulation:true,peripheralsEnabled:true})
  await page.goto(home)
  await page.click('#sign-in')
  await login()
  await page.locator('.role-screen').waitFor()
  const advance=ms=>page.evaluate(ms=>{
    const now=performance.now.bind(performance)
    performance.now=()=>now()+ms
  },ms)
  await click('电源管理')
  const power=page.locator('.power-panel'),dates=power.locator('input[type=date]')
  const download=power.getByRole('button',{name:'导出区间 CSV'})
  await power.locator('tbody button').first().waitFor()
  assert.equal(await dates.first().inputValue(),'2026-12-24')
  await advance(240000)
  await click('重置')
  await power.locator('tbody button').first().waitFor()
  assert.equal(await dates.first().inputValue(),'2026-12-25')
  await click('设备统计')
  await click('电源管理')
  await power.locator('tbody button').first().click()
  assert.equal(await dates.first().inputValue(),'2026-12-25')
  assert.deepEqual(ranges.at(-1),['25','26'].map(day=>Date.parse('2026-12-'+day+'T00:00:00+08:00')))
  await dates.first().fill('2026-12-24')
  assert.ok(await download.isDisabled())
  assert.equal(await power.locator('.evidence').count(),0)
  delayReport=true
  const slow=page.waitForRequest(r=>r.url().includes('/reports/meters'))
  await click('查询')
  await slow
  await dates.last().fill('2026-12-23')
  delayReport=false
  releaseReport()
  await click('查询')
  await power.getByText(/请核对起止日期/).waitFor()
  assert.ok(await download.isDisabled())
  await click('重置')
  await power.locator('tbody button').first().waitFor()
  assert.equal(await dates.first().inputValue(),'2026-12-25')
  await dates.last().fill('2026-12-27')
  assert.ok(await download.isDisabled())
  await click('查询')
  await power.locator('tbody button').first().waitFor()
  const file=page.waitForEvent('download')
  await download.click()
  const rows=(await readFile(await (await file).path(),'utf8')).trim().split('\r\n').slice(1)
  assert.equal(rows.length,101)
  assert.ok(rows.every(row=>row.includes('2026-12-25 ')))
  assert.equal(new Set(rows).size,101)
  assert.deepEqual(errors,[])
  console.log('PASS 跨日进入与重置、日期失效、取消慢请求、非法区间、101 行跨页 CSV')
} finally {
  await browser?.close()
  await server.close()
}
