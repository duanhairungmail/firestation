
# 消防监测站 · 前后端联调

## 本机查看

在已完成构建的 Windows 工作区双击 [启动联调.cmd](启动联调.cmd)。脚本在随机回环端口启动独立 MySQL、Spring Boot 和固定帧 MQTT 测试对端，自动打开浏览器。使用控制台显示的 admin 和本次随机口令登录。首次采集需要几秒钟。按 Ctrl+C 停止，临时数据随实例释放。该模式适合单次本机核对，请勿同时启动多份夹具。

后端运行只读采集计划。极早期 S-A 包括零烟雾、负温度，剩余电流 C-A 包括 6 路和两个设备状态原字。点击设备或回路进入详情，再选指标历史。历史按 UTC+8 查询，含起点、不含终点。每页最多 20 批，趋势与 CSV 均限当前页。回路工程量和状态位还需实机核定。联调页没有告警确认、后台配置、设备控制或模拟角色入口。

## 构建与回归

1. 准备 Node、Java 21、Maven、Python 3、mysql、mysqld 和 Chrome。在 frontend 执行 `npm.cmd ci` 和 `npm.cmd test`。前端测试覆盖类型、构建和独立演示回归。
2. 在 backend 执行 `mvn verify`。本机离线工具和 Maven 缓存见 [后端说明](backend/README.md)。Maven 重新构建联网入口并打入 target/firestation-0.1.0.jar，不打包演示入口。修改联网页面后请重新构建 JAR。
3. 回到根目录执行 `.\启动联调.cmd --test`。脚本逐项验证双模块持续采集、离线历史、浏览器异常恢复和 Electron，再核对两个单模块的缺测与到期清屏。浏览器截图在 backend/target/online-*.png。测试端发送固定帧，读库错误提示由浏览器注入 503 验证。

## 开发与常驻服务

按 [后端说明](backend/README.md) 配置独立模拟库、MQTT 和管理员口令。常驻站默认地址为 `http://127.0.0.1:18080/`。浏览器和 Electron 都从 JAR 读取页面并使用同源 Cookie。开发时可运行 frontend 的 `npm.cmd run dev`，Vite 将 /api/v1 代理到该端口。临时脚本使用动态端口，请直接打开脚本给出的地址。Electron 也可在启动前设置 FIRE_HTTP_PORT 匹配实际端口。

原型核对页保留在 `/prototype.html`、`/smoke.html` 和 `/current.html`。独立离线演示见 [前端说明](frontend/README.md)。连接故障不会自动加载演示账号或生成读数。
