import {createRequire} from 'node:module'
import {readFileSync,mkdtempSync} from 'node:fs'
import {fileURLToPath} from 'node:url'
import {join} from 'node:path'
import assert from 'node:assert/strict'

const require=createRequire(new URL('../../frontend/package.json',import.meta.url))
const {chromium,_electron}=require('playwright-core')
const {port,password}=JSON.parse(readFileSync(0,'utf8'))
const browser=await chromium.launch({channel:process.env.BROWSER_CHANNEL||'chrome'})
const page=await browser.newPage({viewport:{width:1366,height:768}})
const errors=[]
page.setDefaultTimeout(8000)
page.on('pageerror',e=>errors.push(e.message))
page.on('dialog',d=>d.accept())
const panel=page.locator('.floor-panel')
const click=name=>panel.getByRole('button',{name,exact:true}).click()
const label=name=>panel.getByLabel(name,{exact:true})
const object=n=>panel.locator('[data-object="C-A/'+n+'"]')
const shot=name=>page.screenshot({path:'target/floor-'+name+'.png'})
const saved=()=>panel.getByRole('status').filter({hasText:'已保存'}).waitFor()
const img=panel.locator('.floor-image img')
const path='/api/v1/floor/current/layout'
const layout=async()=>await (await page.request.get('http://127.0.0.1:'+port+path)).json()

// 用明确尺寸的测试图检查比例，同时验证 JPEG 文件和中文名称。
async function drawing(){
  const url=await page.evaluate(()=>{
    const canvas=document.createElement('canvas')
    canvas.width=1000
    canvas.height=500
    const c=canvas.getContext('2d')
    c.fillStyle='#e6f0f5'
    c.fillRect(0,0,1000,500)
    c.strokeStyle='#9ebdd133'
    for(let x=0;x<1000;x+=20)for(let y=0;y<500;y+=20)c.strokeRect(x,y,20,20)
    c.fillStyle='#385674'
    c.font='bold 22px sans-serif'
    c.fillText('联调站   /   1F     配电区域',44,46)
    c.strokeStyle='#55728b'
    c.lineWidth=6
    for(const [x,y,w,h,title] of [[48,75,400,220,'高压室'],[448,75,260,220,'低压室'],[708,75,244,220,'值班室'],
      [48,350,280,105,'备件库'],[328,350,380,105,'电缆间'],[708,350,244,105,'消防泵房']]){
      c.strokeRect(x,y,w,h)
      c.fillText(title,x+20,y+36)
      c.clearRect(x+w-90,y===75?y+h-4:y-4,60,8)
    }
    return canvas.toDataURL('image/jpeg')
  })
  return {name:'配电区域.jpg',mimeType:'image/jpeg',buffer:Buffer.from(url.split(',')[1],'base64')}
}
async function place(x,y){
  await img.evaluate(i=>i.decode())
  await img.scrollIntoViewIfNeeded()
  const rect=await img.boundingBox()
  await page.mouse.click(rect.x+x*rect.width,rect.y+y*rect.height)
  await panel.locator('.draft-pin').waitFor()
}
try {
  await page.goto('http://127.0.0.1:'+port+'/#current')
  await page.click('#sign-in')
  await page.fill('#pass',password)
  await page.click('#login .enter')
  await page.waitForSelector('#logout')
  await page.locator('[data-id=C-A]').waitFor()
  await page.getByRole('button',{name:'平面图',exact:true}).click()
  await object(0).getByText(/待复核/).waitFor()
  await object(0).click()
  await click('确认原位置')
  await saved()
  await click('新增区域')
  await label('区域名称').fill('配电楼')
  await click('保存区域')
  await panel.getByText('区域已保存').waitFor()
  await click('修改区域')
  await label('区域名称').fill('配电楼一层')
  await click('保存区域')
  await panel.getByText('区域已保存').waitFor()
  await click('上传平面图')
  const file=await drawing()
  await label('选择平面图').setInputFiles(file)
  await click('确认上传')
  await panel.getByText('平面图已上传').waitFor()
  await object(3).click()
  await place(.25,.4)
  assert.equal((await layout()).marks.length,1)
  await click('保存定位')
  await saved()
  const before=await layout()
  const mark=before.marks.find(m=>m.scope===3)
  assert.ok(Math.abs(mark.x-.25)<.005 && Math.abs(mark.y-.4)<.005)
  await click('缩小')
  await click('缩小')
  const pin=await panel.locator('.floor-image button').boundingBox()
  const rect=await img.boundingBox()
  assert.ok(Math.abs(pin.x+pin.width/2-rect.x-rect.width*mark.x)<1)
  assert.ok(Math.abs(pin.y+pin.height/2-rect.y-rect.height*mark.y)<1)
  await click('50%')
  await place(.6,.4)
  await click('取消移点')
  assert.deepEqual(await layout(),before)
  await place(.6,.4)
  // 同一站库另一次合法提交使原草稿失效，冲突不得发布预览点。
  const {stationId,revision,networkRevision}=before
  const response=await page.request.put('http://127.0.0.1:'+port+path,{data:{stationId,revision,networkRevision,
    action:'area',id:0,parentId:0,name:'测试楼'}})
  assert.ok(response.ok())
  await click('保存定位')
  await panel.getByRole('alert').filter({hasText:'版本已更新'}).waitFor()
  assert.deepEqual((await layout()).marks,before.marks)
  assert.equal(await panel.locator('.draft-pin').count(),1)
  await shot('conflict')
  await click('重新读取')
  await panel.locator('.draft-pin').waitFor({state:'detached'})
  await object(6).click()
  await click('同点定位')
  await panel.locator('.floor-image button').click()
  await panel.locator('.draft-pin').waitFor()
  await click('保存定位')
  await saved()
  await panel.locator('.floor-image button').click()
  await panel.locator('.overlap button').first().click()
  assert.match(await panel.locator('.chosen').innerText(),/第 3 路/)
  await label('标点图层').selectOption('loop')
  await label('定位筛选').selectOption('plan')
  assert.equal(await panel.locator('.floor-list button').count(),2)
  await shot('current')
  await click('设备详情')
  await page.locator('.current-overview').waitFor()
  assert.equal(await page.inputValue('[aria-label=趋势回路]'),'3')
  await page.getByRole('button',{name:'返回平面图'}).click()
  await object(3).waitFor()
  assert.equal(await object(3).getAttribute('aria-pressed'),'true')
  assert.equal(await label('定位筛选').inputValue(),'plan')
  assert.equal(await label('标点图层').inputValue(),'loop')
  await click('替换图纸')
  await label('选择平面图').setInputFiles(file)
  await click('确认替换')
  await panel.getByText(/图纸已替换/).waitFor()
  await panel.locator('.floor-image .review').waitFor()
  await click('确认原位置')
  await saved()
  assert.match(await object(6).innerText(),/待复核/)
  assert.doesNotMatch(await object(3).innerText(),/待复核/)
  await click('删除图纸')
  await panel.getByRole('alert').filter({hasText:'图纸仍有标点'}).waitFor()
  await click('重置筛选')
  await object(2).click()
  await place(.57,.4)
  await click('保存定位')
  await saved()
  await shot('layout')
  for(const [width,height] of [[1280,720],[390,844]]){
    await page.setViewportSize({width,height})
    assert.ok(await page.locator('.management-content').evaluate(el=>el.scrollWidth<=el.clientWidth+2))
  }
  await page.setViewportSize({width:1366,height:768})
  await page.keyboard.press('Escape')
  await page.getByRole('button',{name:'返回首页'}).click()
  await page.locator('[data-module=smoke]').click()
  await page.click('#admin-nav')
  await page.locator('.sections').getByText('平面图',{exact:true}).click()
  await panel.locator('[data-object="S-A/0"]').click()
  assert.equal(await label('标点图层').count(),0)
  assert.equal(await panel.locator('.floor-list button').count(),1)
  assert.equal(await panel.locator('.floor-image button').count(),0)
  await label('区域树').selectOption({index:2})
  await img.evaluate(i=>i.decode())
  await place(.83,.42)
  await click('保存定位')
  await saved()
  await shot('smoke')
  await page.reload()
  await page.click('#sign-in')
  await page.fill('#pass',password)
  await page.click('#login .enter')
  await page.waitForSelector('#logout')
  await page.locator('[data-id=S-A]').waitFor()
  await page.getByRole('button',{name:'平面图',exact:true}).click()
  await panel.locator('.floor-image button.picked').waitFor()
  if(process.argv.includes('--desktop')){
    // 独立桌面配置，沿用同一临时站核对另一端提交的图纸并反向保存。
    const profile=mkdtempSync(join('target','floor-desktop-'))
    const frontend=fileURLToPath(new URL('../../frontend',import.meta.url))
    const app=await _electron.launch({executablePath:require('electron'),
      args:['--user-data-dir='+fileURLToPath(new URL('../'+profile.replaceAll('\\\\','/'),import.meta.url)),frontend,'--simulation'],
      env:{...process.env,FIRE_HTTP_PORT:String(port)},timeout:15000})
    try{
      const desktop=await app.firstWindow()
      desktop.setDefaultTimeout(10000)
      desktop.on('pageerror',e=>errors.push(e.message))
      await desktop.click('#sign-in')
      await desktop.fill('#pass',password)
      await desktop.click('#login .enter')
      await desktop.waitForSelector('#logout')
      await desktop.locator('[data-id=S-A]').waitFor()
      await desktop.getByRole('button',{name:'平面图',exact:true}).click()
      const map=desktop.locator('.floor-panel')
      await map.locator('.floor-image button.picked').waitFor()
      assert.match(await map.locator('.chosen').innerText(),/S-A/)
      await map.locator('img').click({position:{x:45,y:60}})
      await map.getByText('保存定位',{exact:true}).click()
      await map.getByRole('status').filter({hasText:'已保存'}).waitFor()
      await desktop.screenshot({path:'target/floor-desktop.png'})
      await click('重新读取')
      await page.waitForFunction(()=>parseFloat(document.querySelector('.floor-image button')?.style.left)<25)
      console.log('PASS Electron 读取网页定位、移点保存和网页端重新读取')
    }finally{await app.close()}
  }
  assert.deepEqual(errors,[])
  console.log('PASS Chrome 站库上传、区域、缩放、取消、冲突、重叠、详情返回、复核、双模块与刷新')
} catch(e){
  console.error(await panel.innerText({timeout:1200}).catch(()=>''),errors)
  await shot('error')
  throw e
} finally {await browser.close()}
