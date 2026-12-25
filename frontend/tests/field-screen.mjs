import assert from 'node:assert/strict'

// 复用两套采集样本，在登录前切到现场分辨率，同时打开告警和三种外设。
export async function checkFieldScreen(page,station,devices) {
  const module=devices[0].module
  const out='../backend/target/dashboard-tests/field-'+module
  const shot=name=>page.screenshot({path:out+'-'+name+'.png'})
  const click=name=>page.getByRole('button',{name,exact:true}).click()
  const deviceId=devices[0].deviceId
  const items=[1,2,3].map((n)=>({alarmId:String(n),deviceId,module,firstAt:station.serverTime-n*1000,
    type:n>1?'FAULT_'+n:module==='current'?'CURRENT_LIMIT':'SMOKE_LEVEL_2',loopNo:module==='current'&&n===1?3:0}))
  const responses={
    station:{...station,modules:['smoke','current'],operationsEnabled:true,peripheralsEnabled:true,
      display:{smokeSize:8,currentSize:6,refreshSeconds:2,view:'cards'}},
    'station/profile':{stationId:station.stationId,revision:1,fields:{name:station.name,code:'A',address:'',user:'',server:'',mqtt:''}},
    peripherals:['ac','dc','io'].map((type,i)=>({type,view:'bound',deviceId:'P-'+i,quality:'FRESH',remainingMs:60000,
      batch:{receivedAt:station.serverTime,values:{voltage:i?110:220},channels:[],sampleId:'B-'+i},links:[]})),
    'alarms/snapshot':{simulation:true,data:{active:items,unconfirmed:3,status:devices.map((d,i)=>({deviceId:d.deviceId,state:i===1?'OFFLINE':'VALID'}))}},
    'operations/status':{simulation:true,data:devices.map((d,i)=>({deviceId:d.deviceId,state:i===1?'OFFLINE':'VALID'}))},
    'alarms/stats':{simulation:true,data:[{deviceId,active:3,unconfirmed:3,total:3}]},
    'alarms/active':{simulation:true,data:{items,hasMore:false}}
  }
  await page.route('**/api/v1/**',route=>{
    const url=new URL(route.request().url())
    const path=url.pathname.split('/api/v1/')[1]
    let json=responses[path]
    if(path==='devices'){
      const start=Number(url.searchParams.get('cursor')),end=start+Number(url.searchParams.get('limit'))
      json={items:devices.slice(start,end),nextCursor:end<devices.length?String(end):null}
    }
    return json?route.fulfill({json,headers:{'X-Session-Remaining-Ms':'300000'}}):route.fallback()
  })
  await page.setViewportSize({width:1024,height:768})
  await page.evaluate(module=>location.hash=module,module)
  await page.reload()
  await page.waitForSelector('[data-id]')
  assert.equal(await page.locator('#login').count(),0)
  await page.click('#sign-in')
  await page.fill('#pass','fixture')
  await page.click('#login .enter')
  await page.waitForSelector('#logout')
  await page.locator('.device-card').nth(3).waitFor()
  await page.locator('.event').nth(2).waitFor()
  await page.locator('[data-power=io]').waitFor()
  await page.locator('.live circle').first().waitFor()
  await shot('home')
  assert.equal(await page.inputValue('[aria-label=每页台数]'),'4')
  assert.equal(await page.locator('.device-card').count(),4)
  const issues=await page.evaluate(()=>[document.documentElement,...document.querySelectorAll(
    '.summary,.tools,.deck,.device-card,.loop-tile,.live,.alarms,.pager,footer'
  )].filter(el=>el.scrollWidth>el.clientWidth+1 || el.scrollHeight>el.clientHeight+1 ||
    el.getBoundingClientRect().bottom>innerHeight+1).map(el=>[el.className,el.clientWidth,el.scrollWidth,el.clientHeight,el.scrollHeight]))
  assert.deepEqual(issues,[],module+' 首页溢出 '+JSON.stringify(issues))
  await click('下一页')
  await page.locator('[data-id="'+devices[4].deviceId+'"]').waitFor()
  await click('上一页')
  await page.locator('[data-id="'+deviceId+'"]').waitFor()
  for(const button of ['告警中心','系统管理','平面图']){
    await click(button)
    const dialog=page.locator('dialog[open]')
    await dialog.waitFor()
    if(button==='平面图') await dialog.locator('.floor-panel').waitFor()
    await shot(button)
    assert.ok(await dialog.evaluate(el=>el.getBoundingClientRect().bottom<=innerHeight && el.scrollHeight<=el.clientHeight+1))
    await dialog.getByRole('button',{name:'关闭',exact:true}).first().click()
  }
  await click('列表')
  await shot('list')
  await click('卡片')
  await click('查看所选设备详情')
  await page.locator('.detail-layout .live').waitFor()
  await shot('detail')
  assert.ok(await page.locator('.live').evaluate(el=>el.getBoundingClientRect().bottom<=innerHeight))
  await click('查历史')
  await page.locator('#records tbody td').first().waitFor()
  await page.locator('.trend canvas').first().waitFor()
  await shot('history')
  assert.ok(await page.locator('#records').evaluate(el=>el.scrollWidth<=el.clientWidth+1))
  await click('返回详情')
  await click('返回首页')
  await page.setViewportSize({width:1024,height:660})
  await page.selectOption('[aria-label=每页台数]','8')
  await page.locator('.device-card').nth(7).waitFor()
  await shot('window')
  assert.ok(await page.locator('.pager').evaluate(el=>el.getBoundingClientRect().bottom<=innerHeight))
  await click('退出登录')
  console.log(module+' 1024×768 首页、翻页、弹窗、详情和报表通过')
}
