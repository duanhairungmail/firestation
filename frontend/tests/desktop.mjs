import assert from 'node:assert/strict'
import { mkdtemp, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { chromium, _electron as electron } from 'playwright-core'
import { preview } from 'vite'

// 预览同一份正式构建，仅检查登录页和旧书签。登录后的回归由临时站负责。
const profile = await mkdtemp(join(tmpdir(), 'firestation-qa-'))
const server = await preview({ preview: { host:'127.0.0.1', port:0 } })
let browser, app
try {
  const home = server.resolvedUrls.local[0]
  browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'chrome' })
  const page = await browser.newPage()
  await page.goto(home+'vue.html#current')
  await page.waitForSelector('#login')
  assert.equal(page.url(),home+'#current')
  app = await electron.launch({
    args: ['--user-data-dir='+profile, '.'],
    env: { ...process.env, FIRE_HTTP_PORT:new URL(home).port },
    timeout:15000
  })
  const desktop = await app.firstWindow()
  await desktop.waitForSelector('#login')
  assert.equal(desktop.url(),home)
  assert.equal(await desktop.innerText('#login'),await page.innerText('#login'))
  assert.match(await desktop.innerText('#login'),/站端登录/)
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
  app=await electron.launch({
    args:['--user-data-dir='+profile,entry],
    env:{...process.env,FIRE_HTTP_PORT:new URL(home).port},timeout:15000
  })
  const field=await app.firstWindow()
  await field.waitForFunction(()=>document.fullscreenElement===document.documentElement,null,{timeout:6000})
  await field.keyboard.press('Escape')
  await field.waitForFunction(()=>!document.fullscreenElement,null,{timeout:6000})
  console.log('模拟 1024×768 显示器，Electron 自动全屏和 Esc 退出通过')
  console.log('旧书签跳转及浏览器、Electron 正式登录页通过')
} finally {
  await app?.close()
  await browser?.close()
  await server.close()
}
