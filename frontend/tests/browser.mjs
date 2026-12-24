import assert from 'node:assert/strict'
import { checkFieldScreen } from './field-screen.mjs'
import { chromium } from 'playwright-core'
import { preview } from 'vite'
import { mkdir, readFile } from 'node:fs/promises'

// 正式入口使用可重复的站端响应夹具。跨进程、实际入库和控制回执另外用 backend/tests 验证。
const server = await preview({preview:{host:'127.0.0.1',port:0}})
let browser
try {
  browser = await chromium.launch({channel:process.env.BROWSER_CHANNEL||'chrome'})
  const page = await browser.newPage({viewport:{width:1440,height:900},timezoneId:'America/Los_Angeles'})
  page.setDefaultTimeout(7000)
  const errors = []
  page.on('pageerror',e=>errors.push(e.message))
  const now = Date.UTC(2026,11,20,23,30)
  const devices = Array.from({length:16},(_,i)=>({
    module:'smoke',deviceId:'S-'+String(i+1).padStart(2,'0'),name:['主控室','开关室','电缆夹层','蓄电池室'][i%4]+'探测器 '+(i+1),
    location:(i<8?'东楼':'西楼')+' · '+(i%4+1)+' 层',busId:'L1',slaveAddr:i+1
  }))
  const station = {modules:['smoke'],stationId:'A',runId:'r',networkRevision:1,profileRevision:1,name:'测试站',
    simulation:true,serverTime:now,brokerState:'SUBSCRIBED',storageState:'OK',pausedBuses:[],
    plans:devices.flatMap(d=>['S01','S14'].map(block=>({...d,block,loops:[]})))}
  function point(metric,value,unit) { return {metric,scopeNo:0,value,raw:value,quality:'VALID',unit} }
  function reading(d,i,block='S01'){
    const n=d.slaveAddr
    const value=n===1?0:Math.round(n*12+5*Math.sin(i/4+n)+2*Math.sin(i/2))
    return {block,diagnostics:[],sampleId:d.deviceId+'-'+block+'-'+i,receivedAt:now-i*5000-(i>30?30000:0),
      points:block==='S01'?[point('smokeline',value,'万颗/cc')]:
        [point('temperature',-3.25,'°C'),point('humidity',0,'%'),point('voltage',24,'V')]}
  }
  const layout={stationId:'A',module:'smoke',revision:0,networkRevision:1,areas:[{id:0,parentId:0,name:'A'}],
    devices:devices.map(d=>({...d,id:d.deviceId,enabled:true,loops:[]})),plans:[],marks:[]}
  let uploaded
  let reportFault=''
  await page.route('**/api/v1/**',async route=>{
    const url=new URL(route.request().url())
    if(url.pathname==='/api/v1/live/station') return route.fulfill({json:{...station,operationsEnabled:false}})
    url.pathname=url.pathname.replace('/api/v1/live/devices','/api/v1/devices')
    const [,name,id,action]=url.pathname.split('/api/v1/').at(-1).match(/^([^/]+)(?:\/([^/]+)\/(.+))?$/)
    const headers={'X-Session-Remaining-Ms':'120000'}
    if(name==='session') return route.fulfill({status:204,headers:{...headers,'X-Station-Role':'admin','X-Station-Account':'admin'}})
    const d=devices.find(d=>d.deviceId===id)
    let json
    if(name==='station') json=station
    else if(name==='floor' && id==='smoke'){
      if(action==='image') return route.fulfill({body:uploaded,contentType:'image/png',headers})
      if(action==='plans'){
        uploaded=route.request().postDataBuffer()
        layout.plans.push({id:++layout.revision,version:1,areaId:0,width:1440,height:900,name:'测试图'})
      } else if(route.request().method()==='PUT'){
        const {deviceId,planId,version,x,y}=route.request().postDataJSON()
        layout.marks.push({deviceId,planId,version,x,y,scope:0})
        layout.revision++
      }
      json=layout
    }
    else if(action==='latest') json={...d,loops:[],expiryMs:15000,blocks:['S01','S14'].map(block=>{
      const offline=d.slaveAddr===4
      return {block,freshness:offline?'LAST_KNOWN':'FRESH',reason:offline?'OFFLINE':null,
        remainingMs:15000,lastResult:offline?'OFFLINE':'COMMITTED',line:{task:'RUNNING',storage:'OK'},reading:reading(d,0,block)}
    })}
    else if(action==='history') {
      const start=Number(url.searchParams.get('cursor'))
      const size=Number(url.searchParams.get('limit'))
      const items=Array.from({length:Math.min(size,720-start)},(_,i)=>reading(d,start+i))
      if(!start) items[3].receivedAt=items[2].receivedAt
      if (size===100 && start===100) {
        if (reportFault==='short') items.pop()
        if (reportFault==='repeat') items[0].sampleId=reading(d,0).sampleId
        if (reportFault==='offline') return route.fulfill({status:503,json:{message:'读库中断'},headers})
      }
      if (size===100 && start===0) {
        items[0].points[0].raw=items[0].points[0].value=0
        items[1].points[0]={...items[1].points[0],quality:'MISSING',raw:null,value:null}
      }
      json={items,nextCursor:start+size<720?String(start+size):null,totalBatches:720,firstCursor:'0',requestTraceId:'trace-'+start}
    } else if(name==='devices') json={items:devices.slice(0,Number(url.searchParams.get('limit'))),nextCursor:null}
    else throw Error(url.pathname)
    return route.fulfill({json,headers})
  })
  const click = name=>page.getByRole('button',{name,exact:true}).click()
  await page.goto(server.resolvedUrls.local[0])
  await page.waitForSelector('[data-id]')
  assert.equal(await page.locator('#login').count(),0)
  await page.click('#sign-in')
  await page.fill('#pass','fixture')
  await page.click('#login .enter')
  await page.waitForSelector('#logout')
  await page.waitForFunction(()=>document.querySelectorAll('.live .sample-segment').length===2)
  await page.locator('.live .muted[title*="355 个"]').waitFor()
  assert.deepEqual(await page.locator('.live option').allTextContents(),['近 15 分钟','近 30 分钟','近 60 分钟'])
  assert.equal(await page.inputValue('[aria-label=趋势时窗]'),'30')
  await page.locator('.live circle').last().hover()
  await page.locator('.sample-tip').waitFor()
  await page.selectOption('[aria-label=趋势时窗]','15')
  await page.locator('.live .muted[title*="175 个"]').waitFor()
  await page.selectOption('[aria-label=趋势时窗]','60')
  await page.locator('.live .muted[title*="715 个"]').waitFor()
  await page.selectOption('[aria-label=趋势时窗]','30')
  assert.equal(await page.inputValue('[aria-label=每页台数]'),'8')
  assert.equal(await page.innerText('[aria-label=每页台数] option:checked'),'8台/页')
  assert.equal(await page.locator('.live svg g path[fill=none]').count(),2)
  assert.equal(await page.locator('.smoke-card .values b').first().innerText(),'0')
  assert.match(await page.locator('.smoke-card').first().innerText(),/-3.25/)
  assert.equal(await page.locator('.smoke-card').count(),8)
  await page.locator('[data-id=S-02]').click()
  await page.locator('.live .muted[title*="355 个"]').waitFor()
  assert.match(await page.innerText('.charttitle'),/开关室/)
  await click('查看所选设备详情')
  await page.locator('[data-block=S01]').waitFor()
  assert.match(await page.innerText('.toolbar'),/S-02/)
  await click('返回首页')
  await page.locator('[data-id=S-02].selected').waitFor()
  await click('查历史')
  await page.locator('#records tbody td').first().waitFor()
  assert.match(await page.innerText('#records tbody tr'),/S-02-S01-0/)
  const reports=page.locator('#records')
  const downloads=[]
  page.on('download',d=>downloads.push(d))
  await click('近三个月')
  await reports.locator('tbody td').first().waitFor()
  assert.match(await reports.locator('input').first().inputValue(),/^2026-09-21T07:30/)
  for (reportFault of ['short','repeat','offline']) {
    await click('导出完整区间 CSV')
    await reports.getByRole('alert').filter({hasText:'导出失败'}).waitFor()
    assert.equal(downloads.length,0)
  }
  reportFault=''
  await click('统计完整区间')
  await reports.locator('.metrics').filter({hasText:/有效 719.*缺测 1.*最低 0/}).waitFor()
  await click('下一页')
  await reports.locator('tbody .batch').first().filter({hasText:'S-02-S01-20'}).waitFor()
  const download=page.waitForEvent('download')
  await click('导出完整区间 CSV')
  const exported=(await readFile(await (await download).path(),'utf8')).trim().split('\r\n').slice(1)
  assert.equal(exported.length,720)
  exported.forEach((line,i)=>assert.ok(line.includes('"S-02-S01-'+i+'"')))
  assert.match(exported[1],/"","","万颗\/cc".*MISSING/)
  await reports.locator('tbody .batch').first().click()
  await reports.locator('dialog[open]').filter({hasText:'S-02-S01-20'}).waitFor()
  await page.keyboard.press('Escape')
  await click('按整日')
  await reports.locator('input').first().fill('2026-12-21')
  const dateRequest=page.waitForRequest(r=>r.url().includes('report=1'))
  await click('查询')
  const dates=new URL((await dateRequest).url()).searchParams
  assert.equal(Number(dates.get('from')),Date.UTC(2026,11,20,16))
  assert.equal(Number(dates.get('to')),Date.UTC(2026,11,21,16))
  await reports.locator('.trend canvas').first().waitFor()
  await page.setViewportSize({width:390,height:844})
  assert.ok(await reports.evaluate(el=>el.scrollWidth<=el.clientWidth+1))
  await page.setViewportSize({width:1440,height:900})
  await click('按整日')
  await reports.locator('input').first().fill('2027-01-01T00:00')
  assert.ok(await reports.getByText('导出完整区间 CSV').isDisabled())
  await click('查询')
  await reports.getByRole('alert').filter({hasText:'结束时间须晚于开始时间'}).waitFor()
  await click('返回详情')
  await click('返回首页')
  await page.locator('[data-id=S-02].selected').waitFor()
  await click('五级参考值')
  const fields=page.locator('.reference-form input')
  for (const [i,v] of [50,25,100,150,200].entries()) await fields.nth(i).fill(String(v))
  await click('应用')
  assert.equal(await page.locator('.live g[class^=level]').count(),5)
  assert.match(await page.innerText('.refrow'),/示警 50.*预警 25/s)
  await page.selectOption('[aria-label=本页时效]','offline')
  assert.equal(await page.locator('.smoke-card').count(),1)
  assert.match(await page.innerText('.smoke-card'),/上次值/)
  assert.match(await page.innerText('.live'),/设备离线，暂无实时曲线/)
  await click('查看上次趋势')
  await page.locator('.live circle').first().waitFor()
  await click('列表')
  assert.match(await page.innerText('.ledger'),/离线/)
  await click('卡片')
  await page.locator('.stat').first().click()
  await click('平面图')
  const panel=page.locator('.floor-panel')
  await panel.getByText('上传平面图',{exact:true}).click()
  await page.locator('input[type=file]').setInputFiles({
    name:'test.png',mimeType:'image/png',buffer:await page.screenshot()})
  await panel.getByText('确认上传',{exact:true}).click()
  await panel.getByText('平面图已上传',{exact:true}).waitFor()
  assert.equal(await panel.locator('.floor-list button').count(),16)
  assert.equal(await panel.getByLabel('标点图层').count(),0)
  await page.locator('.floor-list button').first().click()
  await page.locator('.floor-image img').click()
  await panel.getByText('保存定位',{exact:true}).click()
  await page.locator('.floor-image button').waitFor()
  assert.equal(layout.marks[0].deviceId,'S-01')
  await page.keyboard.press('Escape')
  await page.locator('[data-id=S-02]').dblclick()
  await page.locator('[data-block=S01]').waitFor()
  await click('返回首页')
  await page.locator('[data-id=S-02].selected').waitFor()
  await click('五级参考值')
  await click('清空参考线')
  await mkdir('../backend/target/dashboard-tests',{recursive:true})
  for (const n of [8,16,6,4,2]) {
    await page.selectOption('[aria-label=每页台数]',String(n))
    await page.waitForFunction(n=>document.querySelectorAll('.smoke-card').length===n,n)
    await page.locator('.live .muted[title*="355 个"]').waitFor()
    for(const [width,height] of [[1440,900],[1280,720],[1024,768],[390,844]]) {
      await page.setViewportSize({width,height})
      const overflow=await page.evaluate(()=>[document.documentElement,...document.querySelectorAll('.smoke-card,.smoke-card .readout')]
        .filter(el=>el.scrollWidth>el.clientWidth+2).map(el=>[el.className,el.scrollWidth,el.clientWidth]))
      assert.deepEqual(overflow,[],JSON.stringify({width,n,overflow}))
      if(width>=1280){
        const layout = () => page.locator('.smoke-grid').evaluate(grid=>{
          const style=getComputedStyle(grid)
          const rect=grid.firstElementChild.getBoundingClientRect()
          return {columns:style.gridTemplateColumns.split(' ').length,rows:style.gridTemplateRows.split(' ').length,
            width:Math.round(rect.width),height:Math.round(rect.height)}
        })
        const full=await layout()
        assert.equal(full.columns,n<=4 ? 2 : n===6 ? 3 : 4)
        assert.equal(full.rows,n/full.columns)
        if(n>2){
          await page.selectOption('[aria-label=本页时效]','offline')
          assert.equal(await page.locator('.smoke-card').count(),1)
          assert.deepEqual(await layout(),full,'筛选到一台设备后仍应保留每页台数对应的卡片尺寸')
          if(n===8 && width===1440) await page.screenshot({path:'../backend/target/dashboard-tests/one-of-eight.png'})
          await page.selectOption('[aria-label=本页时效]','')
          await page.locator('.live .muted[title*="355 个"]').waitFor()
        }
      }
      if(width===1440) await page.screenshot({path:'../backend/target/dashboard-tests/smoke-'+n+'.png'})
      if(width===1280 && n===8) await page.screenshot({path:'../backend/target/dashboard-tests/smoke-720.png'})
    }
  }
  await click('退出登录')
  await page.waitForSelector('#sign-in')
  await page.waitForSelector('[data-id]')
  assert.equal(await page.locator('#login').count(),0)
  assert.deepEqual(await page.evaluate(()=>Object.keys(localStorage)),[])
  await checkFieldScreen(page,station,devices)
  assert.deepEqual(errors,[])
  console.log('正式监测页的采样、筛选、地图、参考线、详情、响应式布局与退出通过')
} finally {
  await browser?.close()
  await server.close()
}
