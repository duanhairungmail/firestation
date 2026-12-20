const {app,BrowserWindow,dialog}=require('electron')
const path=require('node:path')
app.whenReady().then(async()=>{
  const window=new BrowserWindow({width:1440,height:900,minWidth:1000,minHeight:700,backgroundColor:'#070b20',autoHideMenuBar:true,webPreferences:{sandbox:true,contextIsolation:true,nodeIntegration:false}})
  window.removeMenu()
  window.webContents.setWindowOpenHandler(()=>({action:'deny'}))
  window.webContents.on('will-navigate',event=>event.preventDefault())
  if (process.argv.includes('--demo')) {
    await window.loadFile(path.join(__dirname,'../dist-demo/demo.html'))
  } else {
    // 直接使用站端同源页面。连接失败时不能自动切到演示读数。
    const port = Number(process.env.FIRE_HTTP_PORT || 18080)
    if (!Number.isInteger(port) || port < 1 || port > 65535) throw Error('FIRE_HTTP_PORT 无效')
    window.webContents.on('will-redirect',event=>event.preventDefault())
    try {
      await window.loadURL('http://127.0.0.1:' + port + '/')
    } catch {
      dialog.showErrorBox('无法连接消防监测站', '请检查本机后端服务和端口 ' + port + '，然后重新启动。')
      return app.quit()
    }
  }
  window.maximize()
}).catch(error=>{console.error(error);app.exit(1)})
app.on('window-all-closed',()=>app.quit())
