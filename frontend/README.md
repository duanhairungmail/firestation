# Firestation 站端前端

浏览器和 Electron 都访问站端根路径 `/`，加载同一份 [index.html](index.html)、脚本和样式，使用同源 `/api/v1` 接口。旧书签 `/vue.html` 自动跳转到首页。登录后按站点启用的模块展示极早期和剩余电流，`/#current` 可优先打开电流模块。启动本机临时站见 [前后端联调](../README.md)。独立演示只供浏览器开发和回归测试使用。

## 界面基准

两种运行方式共用 [站点标识](src/Brand.vue)、[站点插图](src/Substation.vue)、[图标](src/visuals.js)、[深蓝主题布局](src/dashboard.css) 和 [适配样式](src/full.css)。后续界面按 firestation_lt_demo 的导航、站点摘要、监测卡片、趋势和侧栏布局扩展。运行时无需访问外部 Demo 目录。

- [联网首页](src/monitor/Dashboard.vue) 的「系统管理 → 站点信息」通过[站点资料面板](src/monitor/ProfilePanel.vue)读取和保存站端档案。页头数字统计本页全部快照，时效筛选只过滤当前页的显示结果。选中设备或回路后，[趋势](src/monitor/LivePanel.vue) 在最近采集时刻之前的 10、30 或 60 分钟内显示最多 20 个实际采集点。总泄漏电流使用原始字。缺测不会补零。
- [独立演示首页](src/Dashboard.vue) 还可预览告警、参数、平面图和系统管理。单击卡片或回路联动右侧趋势，双击进入详情。演示保留原项目的权限边界与存储键。演示数据、模拟登录和本地操作不会打入站端 JAR。

## 启动和测试

在 `frontend` 目录运行。新环境先执行 `npm ci`，首次安装 Electron 需要下载当前平台的运行文件。已安装依赖并构建的 Windows 工作区可以双击根目录的 [网页端入口.cmd](../网页端入口.cmd) 或 [桌面端入口.cmd](../桌面端入口.cmd)。

| 命令 | 用途 |
| --- | --- |
| `npm run dev` | 启动本机 Vite 开发服务 |
| `npm run check` | 检查 Vue 和 TypeScript 类型 |
| `npm run build` | 类型检查并生成站端页面到 dist，不含独立演示 |
| `npm run preview` | 预览最近一次构建 |
| `npm start` | 使用 Electron 加载本机 JAR 首页，默认 18080，可设置 FIRE_HTTP_PORT |
| `npm run desktop` | 与 npm start 相同，启动 Electron 加载站端首页。正式页面随 Maven 构建更新 |
| `npm run build:demo` | 仅构建独立演示到 dist-demo |
| `npm run demo` | 单独构建演示，在浏览器中打开本机预览服务的 /demo.html |
| `npm test` | 构建后用本机 Chrome 测试首页、详情、参数、历史导出和三个角色。可用环境变量 `BROWSER_CHANNEL` 选择其他已安装的浏览器通道 |
| `npm run test:desktop` | 构建正式页面，用 Chrome 与 Electron 验证旧书签跳转和登录页 |

## 联网监测

[monitor](src/monitor) 负责同源会话、按模块查询、实时值、历史分页、当前页导出和原帧核对。自动刷新不会延长会话。失效、退出和其他标签页更换会话会清屏。采集查询失败后保留带时间的旧样本，暂停采集页面轮询并提示重试。管理员口令由后端 FIRE_ADMIN_PASSWORD 提供。

[系统管理](src/monitor/Management.vue) 使用 `GET /api/v1/station` 的站点信息、总线状态和采集计划。设备统计按模块和设备编号去重，采集动态只表示通信与采集状态。设备参数、平面图、电源、IO、日志和系统设置等仍保留只读预览。

[通信档案面板](src/monitor/NetworkPanel.vue) 和[编辑表单](src/monitor/NetworkEdit.vue) 共用于网页和桌面。网关、线路共用本站配置，两类设备均可维护档案和导出筛选后的全量清单。切换档案前检查未保存草稿。检测到其他窗口保存时，可对照原值与最新值，保留本地改动继续编辑。接口和授权见[通信档案](../backend/README.md#通信档案)。

[六回路和位置面板](src/monitor/InstallationPanel.vue) 按设备编号和本机回路号定位。六路切换保留草稿，整组提交。位置页可筛选未定位对象，单独修改整机或单路位置。详情入口自动选中当前设备和回路。列表导出已保存的资料。字段和升级步骤见[六回路和文字位置](../backend/README.md#六回路和文字位置)。

通信档案统一经 [inventory](src/monitor/network.ts) 校验站号、版本和回路结构。站端若返回缺失回路，页面保留上次有效资料并提示重读。首页查询携带当前配置版本，跨窗口保存导致的版本冲突会触发整页重读。跨端并发和实际采集对账见[在线联调测试](../backend/tests/connected.mjs)。

[联调站](../backend/operations.md) 额外启用全站告警、确认、统计、设备控制和回执流水。告警每两秒独立查询，切换模块或查看历史不影响全站计数。页面隐藏时暂停，重新可见时复查。失联保留上次事件，状态无效时禁止发送指令。声音默认关闭。正式页面只对启用模拟操作接口的模拟站开放这些功能。

## 独立演示的使用范围

首页直接展示模拟读数，进入后台或请求写入时再登录。内置模拟账号为管理员 `admin`、操作员 `oper` 和审计员 `audit`，演示密码均为 `demo`。请勿输入真实凭据。

**业务写入仅限管理员。** 未登录用户可查看首页、详情和告警。操作员只读，可查报表及极早期电源状态。审计员只读，可查日志。单条或整机告警确认、回路编辑、消音、复位、自检、电源复位和后台配置均需要管理员。系统初始化、模拟采样及自动记录日志独立于业务权限。操作日志在两个模块间共用，最多保留 500 条，记录账号、模块、操作、目标及结果。

配置、图片、模拟记录和备份保存在本地。浏览器和桌面端各自保存，变更浏览器地址或用户目录可能看到不同的数据。历史样本按设备、指标、适用回路和时间生成，同一已结束区间可重复查询。告警记录和 CSV 保留事件发生时的名称及位置，旧数据缺失资料时显示设备编号。消音、复位、自检、参数下发、IO 和升级均为演示操作。

切换模块不会写回旧模块。保存时比较加载时的原始快照和本地现值，检测到冲突会保留当前草稿。请先复制需要保留的内容，再刷新并重新编辑。支持 Web Locks 的环境还会串行执行同源标签页的站点读写及日志追加。缺少 Web Locks 时，同时提交仍可能发生竞争。旧版数据和备份按所在存储键判断模块，新记录还会校验模块标记。已被旧版本混写且没有模块标记的数据需要人工核对。

演示入口不使用站端会话或现场设备。

## 审计回归

`npm run test:browser` 构建独立演示并运行浏览器冒烟测试和 [审计回归](tests/audit.mjs)。回归测试使用独立上下文，覆盖跨页冲突、单次存储故障、登录与权限、跨页签校验、还原与删除、历史曲线和 CSV 内容。桌面测试使用独立的临时用户目录。站端入口与 API 联调在根目录运行 `网页端入口.cmd --test`。

## 代码入口

- 联网入口 [monitor/main.ts](src/monitor/main.ts) 使用 [api.ts](src/monitor/api.ts) 和 [Monitor.vue](src/monitor/Monitor.vue) 管理站端会话。
- 独立演示 [demo.ts](src/demo.ts) 注册 Vue 3 和 Pinia，载入 Element Plus 样式、详情、报表、后台样式及共享主题。
- [App.vue](src/App.vue) 与 [store.ts](src/store.ts) 负责首页、页面切换、登录和角色分流。[station.ts](src/station.ts) 定义数据模型与模拟数据源。
- [Detail.vue](src/Detail.vue)、[Parameters.vue](src/Parameters.vue) 和 [Trend.vue](src/Trend.vue) 负责详情、设备参数和 ECharts 趋势。
- [Admin.vue](src/Admin.vue)、[StationTools.vue](src/StationTools.vue)、[IoPanel.vue](src/IoPanel.vue) 和 [DeviceMedia.vue](src/DeviceMedia.vue) 负责后台配置。
- [Records.vue](src/Records.vue) 和 [RolePanel.vue](src/RolePanel.vue) 提供查询、统计、导出及角色页面。
- [electron/main.cjs](electron/main.cjs) 只加载站端根路径。连接失败时提示检查后端服务及端口。
