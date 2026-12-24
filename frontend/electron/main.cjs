const {app,BrowserWindow,dialog,screen}=require('electron')
const {stationUrl} = require('./station.cjs')
app.whenReady().then(async()=>{
  const simulation = process.argv.includes('--simulation')
  let base
  try {
    base = await stationUrl(process.env.FIRE_HTTP_PORT, simulation)
  } catch (error) {
    dialog.showErrorBox('消防监测站启动失败', error.message)
    return app.exit(1)
  }
  // 分开保存窗口会话，联调的临时登录状态不会进入正式窗口。
  const partition = simulation ? 'simulation' : 'persist:production'
  const window=new BrowserWindow({width:1440,height:900,minWidth:1000,minHeight:700,backgroundColor:'#070b20',autoHideMenuBar:true,webPreferences:{partition,sandbox:true,contextIsolation:true,nodeIntegration:false}})
  window.removeMenu()
  window.webContents.setWindowOpenHandler(()=>({action:'deny'}))
  window.webContents.on('will-navigate',event=>event.preventDefault())
  window.webContents.on('will-redirect',event=>event.preventDefault())
  try {
    await window.loadURL(base)
  } catch {
    dialog.showErrorBox('无法连接消防监测站', '无法加载 ' + base + '，请检查本机站端服务。')
    return app.exit(1)
  }
  window.maximize()
  // 使用页面的全屏状态，右上角的切换按钮和 Esc 都能退出。
  const {width,height}=screen.getDisplayMatching(window.getBounds()).size
  if (width===1024 && height===768) {
    try {
      await window.webContents.executeJavaScript('document.documentElement.requestFullscreen()',true)
    } catch (error) {
      console.warn('无法进入全屏，保持窗口最大化',error)
    }
  }
}).catch(error=>{console.error(error);app.exit(1)})
app.on('window-all-closed',()=>app.quit())
