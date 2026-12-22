# 告警与设备控制联调

使用项目根目录的 [告警控制联调.cmd](../告警控制联调.cmd)。启动的是一套临时 W-SC 模拟站，含两条总线、三台内存设备、临时 MySQL、回环 EMQX、Java 后端和设备面板。账号、临时口令和随机 HTTP 端口显示在启动终端。面板运行期间重复启动会复用同一站，关闭面板会停止该站并释放临时数据库。

双击联调入口同时打开网页与桌面端。只打开一端时使用 `.\告警控制联调.cmd --desktop` 或 `.\告警控制联调.cmd --browser`。两端分别登录，使用同一个联调窗口的临时口令。先前已打开的「采集只读」窗口仍连接原站，请在新开的「模拟站 · 联调」窗口中查看。页面最小化或切到后台时可能暂停轮询，重新可见后会复查。

普通的网页和桌面入口在未设置 `FIRE_HTTP_PORT` 时也会优先接入当前联调站。面板进程持有本机文件锁，`target/operations.port` 只记录端口，不保存口令。关闭面板后可以再次通过普通入口连接之前的只读站。[设备模拟器](../设备模拟器.cmd) 默认独立离线运行。

联调脚本会传入 `--simulation.operations-enabled=true`。前端只在站点接口的 simulation 和 operationsEnabled 均为 true 时显示联调操作。固定帧站的设备采集仍为只读。两种站均支持[站点档案](README.md#站点档案)编辑。

两种入口也支持[通信档案](README.md#通信档案)。本面板只模拟预设的 S-A、S-B、C-A，新增档案不会自动生成面板硬件，未接入的从站会超时。如需使用固定帧只读站，先关闭联调面板再打开「网页端入口」。活动告警阻止设备停用，已发生的告警保留当时记录的安装位置。

## 启动条件

按 [后端构建](README.md) 生成 JAR，并准备 [模拟器依赖](simulator/README.md) 中的 EMQX 压缩包、paho、MySQL、Python 和 tkinter。联调入口使用 backend/target 下的本机缓存，不修改常驻服务。测试时使用 `.\告警控制联调.cmd --test`，不打开面板。

若使用自建模拟库，先选定对应库，在原有建表和种子脚本之后执行一次 [04-simulation.sql](db/04-simulation.sql)。两线站另需 [03-line2.sql](db/03-line2.sql)。运行账号的逐表授权见 [lab.py](simulator/lab.py) 的 _runtime_grants。一个站库只运行一个后端实例。启动不会自动升级已有库。MySQL 已联调，openGauss 未运行验证。

## 自动化回归

在项目根目录运行 `.\告警控制联调.cmd --test-ui`，还需安装 Chrome 及 frontend 的锁定依赖。该命令在独立临时站运行 [Playwright 测试](tests/operations-ui.mjs)，浏览器与 Electron 加载正式 JAR 页面。测试通过本机管道改变模拟器输入，检查告警统计、恢复、确认、回路灯态、声音、CSV、控制与流水。部分异常用例在浏览器损坏 HTTP 响应，验证保留上次告警、查询原请求及禁止自动重发。截图保存在 backend/target/ops-*.png。音频测试检查浏览器音频节点，扬声器需人工试听。

## 试用顺序

1. 登录后点击「试听」，按需「启用本机声音」。仅当前可见页面对活动且未确认事件发声。本机静音保留视觉提示，也不会下发设备指令。在面板选 S-A，选择火警1并勾选风扇故障。在 C-A 勾选第1、6路越限。「告警中心 → 活动告警」应出现四条独立事件。持续异常只增加次数。
2. 点击「详情与确认 → 确认此告警」，该条退出未确认列表，仍留在活动列表。断线、重连或下发复位都不能直接解除事件。取消对应选项后，下一次有效状态才会结束该条事件。先恢复后确认也可以。历史和统计按首次发生时间查询，页面与导出使用 UTC+8。
3. 在 S-B 下拉框选「已执行·丢回执」并点「用于下次 MQTT 控制」，再进入 S-B 的「设备详情 → 设备控制 → 设备消音 → 确认发送」。面板已静音，页面显示回执超时。点「查询此请求」或流水中的请求号核对记录，查询不会重发。面板自带的本地控制按钮仅操作内存设备，不经过后端控制流水。
4. 选 C-A「旧系统回放」，状态应变为 PROFILE_MISMATCH，现有告警保留。回到简易模式后恢复有效采集。切换本身不代表恢复。

## 接口

以下路径均加 `/api/v1`。先用现有 POST /session 登录，后续请求复用管理员会话。写请求使用 application/json。成功响应包含 simulation、requestTraceId、serverTime 和 data。时间为 UTC 毫秒。设备按本站台账校验，回路号为 1–6，事件中的 0 表示整机。

| 方法和路径 | 用途 |
| --- | --- |
| GET /operations/status | 每台设备的采样结果、最近尝试和有效时间、上次有效原帧。状态未验证时不能把空列表当作设备正常 |
| GET /alarms/active | 尚未恢复的事件 |
| GET /alarms/unconfirmed | 尚未确认的事件，含已恢复未确认 |
| GET /alarms/history | 全部历史。列表按首次发生时间倒序，支持 deviceId、loopNo、from、to、limit、offset |
| GET /alarms/stats | 按设备汇总事件总数、活动数、未确认数。支持相同的设备、回路和时段条件。无匹配记录的设备不返回统计行 |
| GET /alarms/{alarmId} | 事件详情和 OPEN、CONFIRM、RECOVER 流水，保留触发、恢复原帧 |
| POST /alarms/{alarmId}/confirm | 请求体为 `{}`，重复确认返回首次确认信息，不触发设备控制 |
| POST /devices/{id}/controls | 请求体包含 requestId 和 action |
| POST /devices/{id}/reset | 只传 requestId，极早期执行 RESET，剩余电流执行 CLEAR |
| GET /controls/{requestId} | 查询单个控制的动作、操作者、时间、状态、请求帧和响应帧 |
| GET /devices/{id}/controls | 按设备查询操作流水，可传 limit、offset |

三种告警列表均按首次发生时间筛选，含 from 不含 to。分页返回 items、offset、hasMore，默认 20 行、最大 100 行。持续有新事件时按偏移量翻页可能发生移动，固定 to 可缩小影响。对于 HTTP 401 先登录，400 检查参数，404 检查设备或记录，409 检查请求号、设备有效状态及线路，503 检查存储和服务。

控制请求号由调用端生成小写 UUID，同设备同动作重用该号只返回原流水。不同设备或动作不允许共用。S-A、S-B 支持 RESET、MUTE、UNMUTE、TEST_FIRE、TEST_FAULT、TEST_STOP。C-A 支持 CLEAR。没有任意写寄存器接口。回执结果 ACKNOWLEDGED 只证明收到了匹配的模拟设备回复，REJECTED 为明确拒绝，OFFLINE 为无可用会话，INVALID_REPLY、TIMEOUT、UNKNOWN 表示无法确认结果。PENDING 说明已登记但结果尚未写入。重启把遗留 PENDING 记为 UNKNOWN。

### PowerShell 调用示例

先在启动终端取得端口和临时口令。以下示例仅向本机模拟站发出故障测试和结束测试命令。

```powershell
$port = [int](Read-Host '联调端口')
$base = "http://127.0.0.1:$port/api/v1"
$credential = Get-Credential -UserName admin -Message '输入临时站口令'
$login = @{account='admin';password=$credential.GetNetworkCredential().Password} | ConvertTo-Json
Invoke-RestMethod "$base/session" -Method Post -ContentType application/json -Body $login -SessionVariable station
(Invoke-RestMethod "$base/operations/status" -WebSession $station).data
$body = @{requestId=[guid]::NewGuid().ToString();action='TEST_FAULT'} | ConvertTo-Json
(Invoke-RestMethod "$base/devices/S-A/controls" -Method Post -ContentType application/json -Body $body -WebSession $station).data
Start-Sleep -Seconds 2
(Invoke-RestMethod "$base/alarms/active" -WebSession $station).data.items
$body = @{requestId=[guid]::NewGuid().ToString();action='TEST_STOP'} | ConvertTo-Json
(Invoke-RestMethod "$base/devices/S-A/controls" -Method Post -ContentType application/json -Body $body -WebSession $station).data
```

## 协议和数据边界

- 专用模拟主题为 `firetopic/{模拟网关}/ops/down` 和 `.../ops/up`，使用 QoS 0、非保留消息。载荷由 ASCII 标记 FS1、16 字节随机关联号和 RTU 帧组成。模式不匹配时用 PROFILE 标记代替 RTU。与原始测量主题隔离，不能把此通道透传到串口。
- 每条模拟操作线路按序处理，只接收当前会话、主题、关联号、地址、功能码、长度和 CRC 匹配的响应。写操作还核对回显地址与值或数量。通道关联号每次生成，区别于 API 去重用的 requestId。重连、超时、异常和坏帧不作为正常状态入库。
- 极早期采用 V1.5 的 04 起点 1 连读四字。报警级别 1–5 分别为示警、预警、巡警、火警1、火警2。变化时结束上一级并生成新事件。16 个故障位分别判定。工作异常与汇总故障重叠时只记录独立故障。站端申弘、南瑞怡和的对外点表不参与这条采集路径。
- 剩余电流按简易台架 03 起点 0 连读六字，字 4 为模拟故障，字 5 低六位为模拟回路越限。停用单路保留整机采样，该路不新建越限事件。已有活动告警的回路须等待恢复才能停用。整机故障记录整机位置，回路越限只取该设备对应回路的位置，未填写时留空。旧系统 28 个候选分支不生成此处事件。清警值、静音极性和故障位解释仅供模拟，现场定义待核对。
- 每条事件记录首次、末次、发生次数、最后原始帧、规则版本以及确认和恢复时间。事件和动作流水同事务提交。无效采样保留原事件。仅支持本机瞬时状态轮询，停机或断库期间发生又结束的异常无法补采。
