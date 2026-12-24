// 直连打包后的站端。两个客户端各自登录，只挂起一次真实请求以复现版本变更。
import { createRequire } from 'node:module'
import { readFileSync, writeFileSync, mkdtempSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { setTimeout as delay } from 'node:timers/promises'
import assert from 'node:assert/strict'

const require = createRequire(new URL('../../frontend/package.json', import.meta.url))
const { chromium, _electron } = require('playwright-core')
const {port, password} = JSON.parse(readFileSync(0, 'utf8'))
const folder = process.argv[2]
const base = 'http://127.0.0.1:' + port
const browser = await chromium.launch({channel:process.env.BROWSER_CHANNEL || 'chrome'})
const page = await browser.newPage({viewport:{width:1440,height:900}})
const writes = [], errors = [], requests = []
const content = page.locator('dialog.management .management-content')
const button = (root,name) => root.getByRole('button',{name,exact:true})
const field = key => content.locator('[name="'+key+'"]')
const capture = name => page.screenshot({path:join(folder,name+'.png')})

async function login(client) {
  client.setDefaultTimeout(14000)
  client.on('pageerror', e=>errors.push(e.message))
  client.on('response', res=>{
    const path = new URL(res.url()).pathname
    if (!path.startsWith('/api/v1/')) return
    const method = res.request().method(), trace = res.headers()['x-request-trace-id']
    requests.push({path, method, trace, status:res.status()})
    if (path.endsWith('/session')) return
    if (!trace || (!res.ok() && res.status()!==409)) errors.push(method+' '+path+' '+res.status())
    if (res.ok() && method!=='GET') writes.push(trace)
  })
  await client.click('#sign-in')
  await client.fill('#pass',password)
  await client.click('#login .enter')
  await client.waitForSelector('#logout')
  await client.waitForSelector('[data-id="S-A"]')
  await client.selectOption('[aria-label=刷新间隔]','1')
}

async function add(type,id,name,values) {
  await button(content,'新增'+type).click()
  await field('id').fill(id)
  await field('name').fill(name)
  for (const [key,value] of Object.entries(values)) {
    if (key==='gateway'||key==='bus') await field(key).selectOption(value)
    else await field(key).fill(value)
  }
  await button(content,'保存').click()
  await content.getByText(id+' 已保存').waitFor()
}

async function configure() {
  await page.click('#admin-nav')
  await button(content,'编辑站点').click()
  await content.locator('#profile-name').fill('双线模拟站')
  await button(content,'保存').click()
  await content.getByText('站点信息已保存').waitFor()
  const menu = name => page.locator('.management .sections').getByText(name,{exact:true}).click()
  await menu('网关管理')
  await add('网关','GW2','东楼网关',{key:'sim-b'})
  await button(content,'管理线路').click()
  await add('线路','L2','东楼线路',{gateway:'GW2',port:'2',guardMs:'40'})
  await menu('设备管理')
  await add('设备','S-B','东楼探测器',{bus:'L2',slave:'1',location:'东楼一层'})
  await button(page,'关闭').click()
  await page.locator('[data-id="S-B"] .values b').filter({hasText:/^777$/}).waitFor()
  assert.equal(await page.locator('[data-id="S-A"] .values b').first().innerText(),'0')
  await capture('smoke')
  await page.locator('[data-id="S-B"]').click()
  await page.locator('.live .charttitle b').filter({hasText:'东楼探测器'}).waitFor()
  await page.locator('.live circle').first().waitFor()
  assert.match(await page.innerText('.live .chartfoot'),/777/)
  await page.locator('.stat').filter({hasText:'本页有效'}).click()
  assert.equal(await page.inputValue('[aria-label=本页时效]'),'valid')
  await page.locator('.stat').filter({hasText:'本页设备'}).click()
  assert.equal(await page.inputValue('[aria-label=本页时效]'),'')
  await page.click('[data-module=current]')
  await page.click('#device-nav')
  await add('设备','C-B','东楼电流表',{bus:'L2',slave:'2',location:'东楼总柜'})
  await button(content,'六回路管理').click()
  await content.locator('[data-loop="3"]').click()
  await field('alias').fill('照明')
  await field('location').fill('原位置')
  await button(content,'保存六回路').click()
  await content.getByText('六回路资料已保存').waitFor()
  await button(page,'关闭').click()
  await page.locator('[data-id="C-B"] .loop-tile b').filter({hasText:/^203$/}).waitFor()
  await page.locator('[data-id="C-A"] .loop-tile b').filter({hasText:/^77$/}).waitFor()
  await capture('meters')
}

// 在站点计划已返回、设备快照尚未发出时切换版本。409 必须触发整页重读。
async function concurrent(desktop) {
  await desktop.click('[data-module=current]')
  await desktop.locator('[data-id="C-B"] .loop-tile').nth(2).click()
  await button(desktop,'安装位置').click()
  await desktop.locator('[data-position="C-B/3"].picked').waitFor()
  const location = desktop.locator('.management-content [name=location]')
  assert.equal(await location.inputValue(),'原位置')
  await location.fill('东楼三层')
  await page.bringToFront()
  let release
  const gate = new Promise(resolve=>{release=resolve})
  const path = base+'/api/v1/devices/C-B/latest'
  const hit = page.waitForRequest(path)
  await page.route(path,async route=>{
    await gate
    await route.continue()
  },{times:1})
  try {
    const revision = (await hit).headers()['x-network-revision']
    assert.equal(revision,'5')
    await button(desktop,'保存位置').click()
    await desktop.getByText('安装位置已保存').waitFor()
    const conflict = page.waitForResponse(r=>r.url()===path && r.status()===409)
    release()
    assert.equal((await (await conflict).json()).reason,'NETWORK_CONFLICT')
  } finally { release() }
  const tile = page.locator('[data-id="C-B"] .loop-tile').nth(2)
  await tile.locator('small[title="东楼三层"]').waitFor()
  for(const [version,status] of [['5',409],['wrong',400],['6',200]]) {
    const response=await page.request.get(base+'/api/v1/devices?module=current',{headers:{'X-Network-Revision':version}})
    assert.equal(response.status(),status)
  }
  await tile.click()
  await page.locator('.toolbar').getByText(/照明.*东楼三层/).waitFor()
  await capture('detail')
}

async function history() {
  const reply=page.waitForResponse(r=>r.url().includes('/devices/C-B/history?') &&
    new URL(r.url()).searchParams.get('loopNo')==='3')
  await page.click('[data-history=totalLeakage]')
  const response=await reply
  const {items,requestTraceId}=await response.json()
  assert.equal(response.headers()['x-request-trace-id'],requestTraceId)
  assert.ok(items.length && items.every(r=>r.points.length===1 && r.points[0].raw===203 && r.points[0].scopeNo===3))
  await page.locator('#records tbody tr').first().waitFor()
  const samples=await page.locator('#records tbody tr td:nth-child(6)').allInnerTexts()
  assert.deepEqual(samples,items.map(r=>r.sampleId))
  const download=page.waitForEvent('download')
  await button(page,'导出本页 CSV').click()
  await (await download).saveAs(join(folder,'history.csv'))
  await capture('history')
  await button(page,'返回详情').click()
  await button(page,'返回首页').click()
  return {samples,historyTrace:requestTraceId}
}

async function paging() {
  // 用真实接口补足分页边界。所有接线提前定义在独立模拟网关内，读取不注入样本。
  const api = base+'/api/v1/'
  let inventory = await (await page.request.get(api+'network')).json()
  for(let slave=3;slave<=22;slave++) {
    const {stationId,revision}=inventory
    const module=slave<18?'smoke':'current'
    const id=(slave<18?'S':'C')+'-X'+String(slave).padStart(2,'0')
    const res=await page.request.post(api+'devices',{data:{stationId,revision,id,name:'模拟设备'+slave,busId:'L2',module,slave}})
    assert.equal(res.status(),200)
    writes.push(res.headers()['x-request-trace-id'])
    inventory=await res.json()
    assert.equal(inventory.revision,revision+1)
  }
  // 等待每个从站的首个真实批次，不能把异步查询对象本身当成就绪信号。
  const deadline=Date.now()+30000
  while(true) {
    const res=await page.request.get(api+'station')
    assert.equal(res.status(),200)
    const state=await res.json()
    assert.equal(state.plans.length,48)
    if(state.plans.every(p=>p.freshSampleId)) break
    assert.ok(Date.now()<deadline,'仍有读块未获得新鲜批次')
    await delay(350)
  }
  await page.click('[data-module=smoke]')
  for(const n of [2,4,6,8,16]) {
    await page.selectOption('[aria-label=每页台数]',String(n))
    await page.waitForFunction(count=>document.querySelectorAll('.deck article').length===count,n)
    await capture('smoke-size-'+n)
  }
  await page.locator('.pager').getByText('下一页').click()
  await page.waitForSelector('[data-id="S-X17"]')
  assert.equal(await page.locator('[data-id]').count(),1)
  assert.equal(await page.locator('[data-id] .values b').first().innerText(),'777')
  await capture('smoke17')
  await page.click('[data-module=current]')
  await page.waitForFunction(()=>document.querySelectorAll('.loop-tile').length===36)
  await page.locator('.pager').getByText('下一页').click()
  await page.waitForSelector('[data-id="C-X22"]')
  assert.equal(await page.locator('.loop-tile').count(),6)
  assert.equal(await page.locator('.loop-tile b').first().innerText(),'2201')
  await page.locator('.loop-tile').first().click()
  await button(page,'六回路管理').click()
  assert.equal(await content.locator('[data-loop="1"].picked td').first().innerText(),'37')
  await capture('loop37')
}

let app
try {
  await page.goto(base)
  await login(page)
  await configure()
  const frontend=fileURLToPath(new URL('../../frontend', import.meta.url))
  app=await _electron.launch({executablePath:require('electron'),args:['--user-data-dir='+mkdtempSync(join(tmpdir(),'station-connected-')),frontend,'--simulation'],
    env:{...process.env,FIRE_HTTP_PORT:String(port)}})
  const desktop=await app.firstWindow()
  await login(desktop)
  await concurrent(desktop)
  await app.close()
  app=undefined
  const result=await history()
  await paging()
  assert.deepEqual(errors,[])
  assert.ok(writes.every(Boolean))
  writeFileSync(join(folder,'ui.json'),JSON.stringify({...result,writes,requests},null,2))
} catch(e) {
  await page.screenshot({path:join(folder,'failure.png')})
  console.error(errors)
  throw e
} finally {
  await app?.close()
  await browser.close()
}
