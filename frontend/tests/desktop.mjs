import assert from 'node:assert/strict'
import { mkdtemp, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { chromium, _electron as electron } from 'playwright-core'
import { preview } from 'vite'
import { stationUrl } from '../electron/station.cjs'

// 两端共用同一个只读站点，模拟站端晚于大屏启动。真实设备快照由临时站回归。
const profile = await mkdtemp(join(tmpdir(), 'firestation-qa-'))
let online = false
const station = {modules:['smoke','current'],stationId:'A',runId:'r',networkRevision:1,profileRevision:1,
  name:'测试站',simulation:true,serverTime:Date.now(),brokerState:'SUBSCRIBED',storageState:'OK',pausedBuses:[],plans:[]}
const server = await preview({ preview: { host:'127.0.0.1', port:0 }, plugins:[{
  name:'public-monitor-test',
  configurePreviewServer(server) {
    server.middlewares.use('/api/v1/live',(req,res)=>{
      res.setHeader('Content-Type','application/json')
      if(!online) res.statusCode=503
      res.end(JSON.stringify(req.url==='/station'?station:{items:[],nextCursor:null}))
    })
  }
}] })
async function checkHome(client,module) {
  await client.waitForSelector('[data-module="'+module+'"].active',{timeout:9000})
  assert.equal(await client.locator('#login').count(),0)
  await client.click('#admin-nav')
  await client.waitForSelector('#login')
}
let browser, app
try {
  const home = server.resolvedUrls.local[0]
  const port = new URL(home).port
  await assert.rejects(stationUrl(port, false), /无法核验/)
  for (const invalid of ['0', '65536', '1e3', 'abc', '']) {
    await assert.rejects(stationUrl(invalid, false), /FIRE_HTTP_PORT/)
  }
  await assert.rejects(stationUrl(undefined, true), /FIRE_HTTP_PORT/)
  browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'chrome' })
  const page = await browser.newPage()
  await page.goto(home+'vue.html#current')
  await page.getByText(/自动重试/).waitFor()
  assert.equal(await page.locator('#login').count(),0)
  online=true
  await checkHome(page,'current')
  assert.equal(page.url(),home+'#current')
  // 使用本机测试响应验证正式入口，第二个窗口再验证联调分支。
  await assert.rejects(stationUrl(port, false), /模拟站/)
  station.simulation = 'false'
  await assert.rejects(stationUrl(port, false), /运行类型/)
  station.simulation = false
  await assert.rejects(stationUrl(port, true), /正式站/)
  console.log('正式入口拒绝模拟站、异常响应和非法端口，联调入口拒绝正式站')
  app = await electron.launch({
    args: ['--user-data-dir='+profile, '.'],
    env: { ...process.env, FIRE_HTTP_PORT:new URL(home).port },
    timeout:15000
  })
  const desktop = await app.firstWindow()
  await checkHome(desktop,'smoke')
  assert.equal(desktop.url(),home)
  assert.deepEqual(await desktop.locator('#login .choices b').allTextContents(),['管理员','操作员','审计员'])
  assert.deepEqual(await page.locator('#login .choices b').allTextContents(),['管理员','操作员','审计员'])
  assert.match(await page.innerText('#login'),/报表查询/)
  assert.match(await desktop.innerText('#login'),/报表与电源/)
  assert.match(await desktop.innerText('#login'),/站端登录/)
  await desktop.keyboard.press('Escape')
  await desktop.locator('#login').waitFor({state:'detached'})
  await desktop.waitForSelector('#sign-in')
  await app.close()
  // 仅替换测试进程的显示器尺寸报告，不改宿主机的分辨率。实际页面尺寸由浏览器用例验证。
  const entry=join(profile,'field-screen.cjs')
  await writeFile(entry,`
    const {app,screen}=require('electron')
    app.whenReady().then(()=>{
      screen.getDisplayMatching=()=>({size:{width:1024,height:768}})
    })
    require(${JSON.stringify(join(process.cwd(),'electron/main.cjs'))})
  `)
  station.simulation = true
  app=await electron.launch({
    args:['--user-data-dir='+profile,entry,'--simulation'],
    env:{...process.env,FIRE_HTTP_PORT:new URL(home).port},timeout:15000
  })
  const field=await app.firstWindow()
  await field.waitForFunction(()=>document.fullscreenElement===document.documentElement,null,{timeout:6000})
  await checkHome(field,'smoke')
  await field.keyboard.press('Escape')
  await field.locator('#login').waitFor({state:'detached'})
  assert.ok(await field.evaluate(()=>!!document.fullscreenElement))
  await field.keyboard.press('Escape')
  await field.waitForFunction(()=>!document.fullscreenElement,null,{timeout:6000})
  console.log('模拟 1024×768 显示器，Electron 自动全屏和 Esc 退出通过')
  console.log('断线自动重连、旧书签、浏览器及 Electron 公开监测与按需登录通过')
} finally {
  await app?.close()
  await browser?.close()
  await server.close()
}
