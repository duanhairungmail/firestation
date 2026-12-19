# Firestation 站端前端

本目录采用 firestation_kylin_demo 的 Vue 3 桌面版。浏览器根路径和 `/vue.html` 都加载同一套应用。默认打开极早期首页，底部可切换剩余电流。也可以直接访问 `/#current`。

## 启动和测试

在 `frontend` 目录运行。新环境先执行 `npm ci`，首次安装 Electron 需要下载当前平台的运行文件。已安装依赖并构建的 Windows 工作区可以双击 [启动新版.cmd](启动新版.cmd) 打开桌面端。

| 命令 | 用途 |
| --- | --- |
| `npm run dev` | 启动本机 Vite 开发服务 |
| `npm run check` | 检查 Vue 和 TypeScript 类型 |
| `npm run build` | 类型检查并生成浏览器和桌面入口 |
| `npm run preview` | 预览最近一次构建 |
| `npm start` | 使用 Electron 加载本地构建 |
| `npm run desktop` | 重新构建并启动 Electron |
| `npm test` | 构建后用本机 Chrome 测试首页、详情、参数、历史导出和三个角色。可用环境变量 `BROWSER_CHANNEL` 选择其他已安装的浏览器通道 |
| `npm run test:desktop` | 在临时用户目录启动 Electron，验证已有构建的离线加载、模式切换和第 09 路定位 |

## 使用范围

首页直接展示模拟读数，进入后台或设备参数时再登录。内置模拟账号为管理员 `admin`、操作员 `oper` 和审计员 `audit`，演示密码均为 `demo`。请勿输入真实凭据。

配置、图片、模拟记录和备份保存在本地。浏览器和桌面端各自保存，变更浏览器地址或用户目录可能看到不同的数据。历史数据按时间窗口生成。消音、复位、自检、参数下发、IO 和升级均为演示操作。

本版未连接现场设备或服务端鉴权。此前前端的 `/api/v1` 客户端、安装范围环境变量和 Vue Router 深层链接已退出当前运行路径。

## 代码入口

- [main.ts](src/main.ts) 注册 Vue 3 和 Pinia，载入 Element Plus 样式、四份页面样式及主题。组件直接从 Element Plus 导入。
- [App.vue](src/App.vue) 与 [store.ts](src/store.ts) 负责首页、页面切换、登录和角色分流。[station.ts](src/station.ts) 定义数据模型与模拟数据源。
- [Detail.vue](src/Detail.vue)、[Parameters.vue](src/Parameters.vue) 和 [Trend.vue](src/Trend.vue) 负责详情、设备参数和 ECharts 趋势。
- [Admin.vue](src/Admin.vue)、[StationTools.vue](src/StationTools.vue)、[IoPanel.vue](src/IoPanel.vue) 和 [DeviceMedia.vue](src/DeviceMedia.vue) 负责后台配置。
- [Records.vue](src/Records.vue) 和 [RolePanel.vue](src/RolePanel.vue) 提供查询、统计、导出及角色页面。
- [electron/main.cjs](electron/main.cjs) 加载 `dist/vue.html`。运行时所需的源码与静态素材都在本项目内。
