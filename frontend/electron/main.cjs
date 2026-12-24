const {app,BrowserWindow,dialog,screen}=require('electron')
app.whenReady().then(async()=>{
  const window=new BrowserWindow({width:1440,height:900,minWidth:1000,minHeight:700,backgroundColor:'#070b20',autoHideMenuBar:true,webPreferences:{sandbox:true,contextIsolation:true,nodeIntegration:false}})
  window.removeMenu()
  window.webContents.setWindowOpenHandler(()=>({action:'deny'}))
  window.webContents.on('will-navigate',event=>event.preventDefault())
  // Electron 只提供窗口，页面和 API 都由同一个站端服务提供。
  const port = Number(process.env.FIRE_HTTP_PORT || 18080)
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw Error('FIRE_HTTP_PORT 无效')
  window.webContents.on('will-redirect',event=>event.preventDefault())
  try {
    await window.loadURL('http://127.0.0.1:' + port + '/')
  } catch {
    dialog.showErrorBox('无法连接消防监测站', '请检查本机后端服务和端口 ' + port + '，然后重新启动。')
    return app.quit()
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
