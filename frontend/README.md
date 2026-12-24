# Firestation 站端前端

浏览器和 Electron 都访问站端根路径 `/`，加载同一份 [index.html](index.html)、脚本和样式，使用同源 `/api/v1` 接口。旧书签 `/vue.html` 自动跳转到首页。登录后按站点启用的模块展示极早期和剩余电流，`/#current` 可优先打开电流模块。启动本机临时站见 [前后端联调](../README.md)。

## 界面基准

15 寸 1024×768 现场屏建议使用系统与浏览器 100% 缩放。桌面端识别到 1024×768 时自动全屏，浏览器可点右上角的「切换全屏」。按 Esc 退出。窗口宽度在 981 至 1100 像素时使用[现场屏布局](src/monitor/field-screen.css)，登录时两个模块每页最多 4 台，原先设置为 2 台的保留 2 台。不会写回站端设置。手动选择更多台数、窗口高度不足或提示较多时，可在卡片区域滚动，翻页按钮留在区域外。

两种运行方式共用 [站点标识](src/Brand.vue)、[站点插图](src/Substation.vue)、[图标](src/visuals.js)、[深蓝主题布局](src/dashboard.css) 和 [适配样式](src/full.css)。后续界面按 firestation_lt_demo 的导航、站点摘要、监测卡片、趋势和侧栏布局扩展。运行时无需访问外部 Demo 目录。

- [联网首页](src/monitor/Dashboard.vue) 的极早期默认每页 8 台，剩余电流默认每页 6 台。两模块各自保留本次会话的分页选择。常规宽屏下，2、4、6、8、16 台分别使用 2×1、2×2、3×2、4×2、4×4 的列行布局。末页或筛选后设备不足一页时，卡片保留相应尺寸。窄屏自动减少列数，空间不足时可滚动查看。状态筛选与设备统计卡只作用于当前页，联调站的活动事件和待确认数覆盖全站。
- 单击卡片或列表行查看右侧[实时趋势](src/monitor/LivePanel.vue)，双击卡片或按 Enter 进入设备详情。两个采集区块分别显示时效及采集时间。离线保留带时间的上次读数，点击「查看上次趋势」可核对旧样本。
- 剩余电流卡片按整机显示六路总泄漏电流（C72）和两个状态原字（C00）。在右侧下拉框或台账中选路查看趋势，点击卡片内的回路直接进入该路详情。未手动选择时优先展示越限回路，其次为首个启用回路。停用回路保留读数和历史。联调站的越限与故障取自活动事件，原始字不参与前端告警判断。
- 设备详情顶部可切换回路，右侧趋势可选总泄漏电流、阻性泄漏电流、功率因数、基波及三、五、七、九次谐波。「查历史」沿用所选回路和指标。整机状态字始终独立查询。倍率和单位仍待核定，旧版值和协议对照仅供核对。
- [趋势数据](src/monitor/trends.ts) 以最近采集时刻为终点，默认近 30 分钟，支持 15 和 60 分钟。卡片展示最近 60 批，选中设备按需补查历史，最多 3600 批。实际样本按批次去重，超过站端有效期的间隔断线。总泄漏电流使用原始字。
- [告警配置](src/monitor/AlarmConfigPanel.vue) 按模块管理规则、模板和样本预览。五级参考值默认未设置，有站库支持时跨端保存，每 10 秒及页面恢复可见时复查，旧库沿用会话参考线。参考值不会修改设备阈值、触发告警或下发指令。
- [平面图](src/monitor/FloorPanel.vue) 共享站端区域和图纸，以设备编号和本机回路号维护点位。[图纸画布](src/monitor/FloorCanvas.vue) 按实际图片边界换算坐标，支持缩放、重叠选择、同点定位及换图复核。首页当前页状态筛选可清除，完整列表包含未定位对象。[操作步骤](../README.md#平面图上传区域管理与设备定位)

## 启动和测试

在 `frontend` 目录运行。新环境先执行 `npm ci`，首次安装 Electron 需要下载当前平台的运行文件。已安装依赖并构建的 Windows 工作区可以双击根目录的 [网页端入口.cmd](../网页端入口.cmd) 或 [桌面端入口.cmd](../桌面端入口.cmd)。

| 命令 | 用途 |
| --- | --- |
| `npm run dev` | 启动本机 Vite 开发服务 |
| `npm run check` | 检查 Vue 和 TypeScript 类型 |
| `npm run build` | 类型检查并生成站端页面到 dist |
| `npm run preview` | 预览最近一次构建 |
| `npm start` | 使用 Electron 加载本机 JAR 首页，默认 18080，可设置 FIRE_HTTP_PORT |
| `npm run desktop` | 与 npm start 相同，启动 Electron 加载站端首页。正式页面随 Maven 构建更新 |
| `npm test` 或 `npm run test:browser` | 构建正式入口，在本机 Chrome 中使用测试响应检查监测首页，可通过 `BROWSER_CHANNEL` 切换已安装的浏览器通道 |
| `npm run test:desktop` | 构建正式页面，用 Chrome 与 Electron 验证旧书签跳转和登录页 |

## 联网监测

[monitor](src/monitor) 负责同源会话、按模块查询、实时值、历史分页、报表导出和原帧核对。自动刷新不会延长会话。失效、退出和其他标签页更换会话会清屏。采集查询失败后保留带时间的旧样本，暂停采集页面轮询并提示重试。管理员口令由后端 FIRE_ADMIN_PASSWORD 提供。

[历史报表](src/monitor/history.ts) 复用站端首页游标和批次总数，每次最多重读 100 批。整段统计按点位和回路分开，均值展示最多六位小数。超过 3000 批时趋势等间隔抽取批次并保留首尾，明细、统计与导出仍逐批处理。CSV 分页编码，完整性检查通过后才触发下载。浏览器仍需保存文件内容和批次编号，超长区间可拆成相邻时间窗。[操作步骤](../README.md#历史查询与报表导出)

[系统管理](src/monitor/Management.vue) 使用 `GET /api/v1/station` 的站点信息、总线状态和采集计划。设备统计按模块和设备编号去重，采集动态只表示通信与采集状态。图纸、设备、告警及运维面板各自按站端能力和会话读取。

[设备参数面板](src/monitor/ParameterPanel.vue) 在模拟联调站按设备、组和通信档案版本读取。六路界面按回路并列阈值及延时，提交时沿用站端字段顺序。改动须预览确认，状态过期或档案变化后需重读。回执可从设备控制流水核对。参见[参数读写](../backend/operations.md#参数读写)。

[通信档案面板](src/monitor/NetworkPanel.vue) 和[编辑表单](src/monitor/NetworkEdit.vue) 共用于网页和桌面。网关、线路共用本站配置，两类设备均可维护档案和导出筛选后的全量清单。切换档案前检查未保存草稿。检测到其他窗口保存时，可对照原值与最新值，保留本地改动继续编辑。接口和授权见[通信档案](../backend/README.md#通信档案)。

[六回路和位置面板](src/monitor/InstallationPanel.vue) 按设备编号和本机回路号定位。六路切换保留草稿，整组提交。位置页可筛选未定位对象，单独修改整机或单路位置。详情入口自动选中当前设备和回路。列表导出已保存的资料。字段和升级步骤见[六回路和文字位置](../backend/README.md#六回路和文字位置)。

通信档案统一经 [inventory](src/monitor/network.ts) 校验站号、版本和回路结构。站端若返回缺失回路，页面保留上次有效资料并提示重读。首页查询携带当前配置版本，跨窗口保存导致的版本冲突会触发整页重读。跨端并发和实际采集对账见[在线联调测试](../backend/tests/connected.mjs)。

[联调站](../backend/operations.md) 额外启用全站告警、确认、统计、设备控制和回执流水。告警每两秒独立查询，切换模块或查看历史不影响全站计数。页面隐藏时暂停，重新可见时复查。失联保留上次事件，状态无效时禁止发送指令。声音默认关闭。正式页面只对启用模拟操作接口的模拟站开放这些功能。

## 代码入口和回归

- [monitor/main.ts](src/monitor/main.ts) 使用 [api.ts](src/monitor/api.ts) 和 [Monitor.vue](src/monitor/Monitor.vue) 管理站端会话。两类设备共用 [DeviceCard.vue](src/monitor/DeviceCard.vue) 和[状态判断](src/monitor/deviceStatus.ts)。[CurrentLoops.vue](src/monitor/CurrentLoops.vue) 展示六回路，[SamplePlot.vue](src/monitor/SamplePlot.vue) 绘制采样曲线。[Records.vue](src/monitor/Records.vue) 和 [Trend.vue](src/Trend.vue) 负责历史查询、导出和 ECharts 图表。
- [浏览器测试](tests/browser.mjs) 通过 Playwright 在浏览器中拦截接口。覆盖默认每页 8 台、五种布局、筛选前后卡片尺寸、跨页曲线、空档、零值、负温度、状态筛选、参考线、临时标点、返回详情和退出。测试响应不进入发布包。
- 实际站端接口、双模块和 Electron 回归见 [联调说明](../README.md)。
- [electron/main.cjs](electron/main.cjs) 只加载站端根路径。连接失败时提示检查后端服务及端口。
