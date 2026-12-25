import assert from 'node:assert/strict'
import { checkFieldScreen } from './field-screen.mjs'
import { chromium } from 'playwright-core'
import { preview } from 'vite'
import { mkdir } from 'node:fs/promises'

const server=await preview({preview:{host:'127.0.0.1',port:0}})
let browser
try {
  const out='../backend/target/dashboard-tests'
  await mkdir(out,{recursive:true})
  browser=await chromium.launch({channel:process.env.BROWSER_CHANNEL||'chrome'})
  const page=await browser.newPage({viewport:{width:1440,height:900}})
  page.setDefaultTimeout(6000)
  const errors=[], overflow=[]
  page.on('pageerror',e=>errors.push(e.message))
  const now=Date.UTC(2026,11,22,1)
  const loops=['进线柜','照明','风机','消防水泵','空调','备用电源'].map((alias,i)=>({
    loopNo:i+1,alias,location:'东区 '+(i+1)+' 号柜',enabled:i!==4
  }))
  const metrics=['totalLeakage','resistiveLeakage','powerFactor','fundamental','h3','h5','h7','h9']
  const devices=Array.from({length:16},(_,i)=>({module:'current',deviceId:'C-'+(i+1),
    name:['配电室','开关室','电缆夹层','蓄电池室'][i%4]+'监测仪 '+(i+1),busId:'L1',
    location:'东楼 '+(i+1)+' 层',slaveAddr:i+1,loops,expiryMs:15000}))
  const station={stationId:'A',runId:'r',name:'测试站',serverTime:now,modules:['current'],simulation:true,
    operationsEnabled:true,brokerState:'SUBSCRIBED',storageState:'OK',networkRevision:1,profileRevision:1,
    plans:devices.flatMap(d=>['C72','C00'].map(block=>({...d,block,loops:[1,2,3,4,5,6]})))}
  const active=[6,3,0].map((loopNo,i)=>({deviceId:'C-1',alarmId:String(i),module:'current',loopNo,
    type:loopNo?'CURRENT_LIMIT':'FAULT_1',firstAt:now-15000}))
  function reading(d,block,i=0){
    const missing=d.slaveAddr===4 && block==='C72'
    const points=block==='C72'?loops.flatMap(({loopNo,enabled})=>metrics.map((metric,j)=>({
      scopeNo:loopNo,enabled,metric,raw:missing?null:j?loopNo*100+j:
        loopNo===1?0:loopNo===6?65535:loopNo*100+Math.round(7*Math.sin(i/4)),quality:'RAW_ONLY',source:'倍率待核'
    }))):[4,5].map((v,j)=>({metric:'statusWord'+v,scopeNo:0,raw:j,hex:'0x000'+j}))
    return {block,points,diagnostics:[],sampleId:missing?null:d.deviceId+'-'+block+'-'+i,receivedAt:missing?null:now-i*10000}
  }
  await page.route('**/api/v1/**',async route=>{
    const url=new URL(route.request().url()),q=url.searchParams
    if(url.pathname==='/api/v1/live/station') return route.fulfill({json:station})
    if(url.pathname==='/api/v1/live/alerts') return route.fulfill({json:{active,unconfirmed:active.length,
      status:devices.map(d=>({deviceId:d.deviceId,state:d.slaveAddr===2?'OFFLINE':'VALID'}))}})
    url.pathname=url.pathname.replace('/api/v1/live/devices','/api/v1/devices')
    const path=url.pathname.split('/api/v1/')[1]
    const headers={'X-Session-Remaining-Ms':'300000'}
    if(path==='session') return route.fulfill({status:204,headers:{...headers,'X-Station-Role':'admin','X-Station-Account':'admin'}})
    const d=devices.find(d=>path.split('/')[1]===d.deviceId)
    let json
    if(path==='station') json=station
    else if(path==='floor/current/layout') json={stationId:'A',module:'current',revision:6,networkRevision:1,
      devices:devices.map(d=>({...d,id:d.deviceId,enabled:true})),areas:[{id:0,parentId:0,name:'A'}],
      plans:loops.map(l=>({id:l.loopNo,version:l.loopNo,areaId:0,name:'图纸'+l.loopNo,width:200,height:100})),
      marks:loops.map(l=>({deviceId:'C-1',scope:l.loopNo,planId:l.loopNo,version:l.loopNo,x:.5,y:.5}))}
    else if(path==='floor/current/image') return route.fulfill({contentType:'image/png',headers,
      body:Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=','base64')})
    else if(path==='devices') json={items:devices.slice(0,Number(q.get('limit'))),nextCursor:null}
    else if(path.endsWith('/latest')) json={...d,blocks:['C72','C00'].map(block=>({
      block,line:{task:'RUNNING',storage:'OK'},reading:reading(d,block),remainingMs:60000,
      reason:d.slaveAddr===2?'OFFLINE':null,freshness:d.slaveAddr===2?'LAST_KNOWN':
        d.slaveAddr===4 && block==='C72'?'UNKNOWN':d.slaveAddr===3&&block==='C00'?'STALE':'FRESH'
    }))}
    else if(path.endsWith('/history')) {
      const items=Array.from({length:20},(_,i)=>reading(d,q.get('block'),i))
      for(const r of items) r.points=r.points.filter(p=>(!q.has('loopNo')||p.scopeNo===Number(q.get('loopNo')))&&(!q.has('metric')||p.metric===q.get('metric')))
      json={items,nextCursor:null,totalBatches:20,firstCursor:'0',requestTraceId:'fixture'}
    } else {
      const status=devices.map(d=>({deviceId:d.deviceId,state:d.slaveAddr===2?'OFFLINE':'VALID'}))
      const data=path==='alarms/snapshot'?{status,active,unconfirmed:active.length}:path==='operations/status'?status:
        path==='alarms/stats'?[{deviceId:'C-1',active:3,unconfirmed:3}]:{items:active,hasMore:false}
      json={simulation:true,data}
    }
    return route.fulfill({json,headers})
  })
  const click=name=>page.getByRole('button',{name,exact:true}).click()
  await page.goto(server.resolvedUrls.local[0])
  await page.waitForSelector('[data-id]')
  assert.equal(await page.locator('#login').count(),0)
  await page.locator('.loop-tile.red').first().waitFor()
  assert.equal(await page.inputValue('[aria-label=趋势回路]'),'3')
  await page.click('#sign-in')
  await page.fill('#pass','fixture')
  await page.click('#login .enter')
  await page.waitForSelector('#logout')
  await page.locator('.loop-tile.red').first().waitFor()
  assert.equal(await page.inputValue('[aria-label=每页台数]'),'6')
  assert.equal(await page.inputValue('[aria-label=趋势回路]'),'3')
  await click('平面图')
  const map=page.locator('.floor-panel')
  await map.getByLabel('定位筛选').selectOption('alarm')
  assert.equal(await map.locator('.floor-list button').count(),3)
  assert.match(await map.innerText(),/告警 1 台 · 2 路/)
  await map.getByLabel('标点图层').selectOption('loop')
  assert.equal(await map.locator('.floor-list button').count(),2)
  await map.getByLabel('区域图纸').selectOption('6')
  await map.locator('.floor-image button.alarm').click()
  assert.match(await map.locator('.chosen').innerText(),/第 6 路.*回路越限/s)
  await map.getByLabel('定位筛选').selectOption('plan')
  assert.match(await map.innerText(),/告警 1 台 · 1 路/)
  await page.keyboard.press('Escape')
  await page.locator('[data-id=C-1] [data-loop="6"]').hover()
  assert.equal(await page.inputValue('[aria-label=趋势回路]'),'3')
  assert.match(await page.innerText('[data-id=C-4] .stamps'),/C72 缺测.*C00 有效/s)
  assert.match(await page.innerText('[data-id=C-3] .stamps'),/C72 有效.*C00 已过期/s)
  await page.selectOption('[aria-label=本页时效]','offline')
  await click('查看上次趋势')
  await page.locator('.live circle').first().waitFor()
  for(const status of ['limit','fault']){
    await page.selectOption('[aria-label=本页时效]',status)
    assert.equal(await page.locator('.current-card').count(),1)
  }
  await page.selectOption('[aria-label=本页时效]','')
  await page.selectOption('[aria-label=趋势回路]','1')
  assert.equal(await page.innerText('.chartfoot b'),'0')
  await page.locator('[data-id=C-1]').press('Enter')
  await page.locator('.current-overview').waitFor()
  await page.locator('[data-loop="6"]').click()
  await page.selectOption('[aria-label=趋势指标]','h3')
  assert.equal(await page.innerText('.chartfoot b'),'604')
  await page.locator('.live circle').first().waitFor()
  await page.screenshot({path:out+'/current-detail.png'})
  await click('查历史')
  await page.locator('#records tbody td').first().waitFor()
  assert.match(await page.innerText('#records'),/三次谐波.*6 路.*604/s)
  await click('返回详情')
  await click('返回首页')
  await page.locator('[data-loop="6"].selected').waitFor()
  await click('列表')
  await page.locator('.ledger-loops button').nth(4).click()
  assert.equal(await page.inputValue('[aria-label=趋势回路]'),'5')
  await click('卡片')
  for(const n of [6,8,16,4,2]){
    await page.selectOption('[aria-label=每页台数]',String(n))
    await page.waitForFunction(n=>document.querySelectorAll('.current-card').length===n,n)
    for(const [width,height] of [[1440,900],[1920,1080],[1280,720],[1200,780],[1024,768],[390,844]]){
      await page.setViewportSize({width,height})
      const issues=await page.evaluate(()=>[document.documentElement,...document.querySelectorAll('.current-card,.loop-tile,.live')]
        .filter(el=>el.scrollWidth>el.clientWidth+2 || el!==document.documentElement && el.scrollHeight>el.clientHeight+2)
        .map(el=>[el.className,el.clientWidth,el.scrollWidth,el.clientHeight,el.scrollHeight]))
      if(issues.length) overflow.push({n,width,issues:issues.slice(0,3)})
      if(n===6||width===1440) await page.screenshot({path:out+'/current-'+n+'-'+width+'.png'})
    }
  }
  await checkFieldScreen(page,station,devices)
  assert.deepEqual(errors,[])
  assert.deepEqual(overflow,[],JSON.stringify(overflow))
  console.log('剩余电流五种分页布局、六路与状态字、异常状态、趋势和历史联动通过')
} finally {
  await browser?.close()
  await server.close()
}
