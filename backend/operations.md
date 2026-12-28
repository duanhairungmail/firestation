# 告警与设备控制联调

使用项目根目录的 [告警控制联调.cmd](../告警控制联调.cmd)。启动的是一套临时 W-SC 模拟站，含两条探测器总线、两条外设专线、临时 MySQL、回环 EMQX、Java 后端和设备面板。账号、临时口令和随机 HTTP 端口显示在启动终端。面板运行期间重复启动会复用同一站，关闭面板会停止该站并释放临时数据库。

双击后同时打开网页和桌面端，未安装 Electron 时仅打开网页与模拟面板。两端可直接查看实时监控，受限操作需要分别登录。终端显示三个账号各自的随机口令，详见[登录与权限](../README.md#登录与权限)。请在右上角核对「模拟站 · 联调」。页面最小化或切到后台时可能暂停轮询，重新可见后会复查。

面板进程持有本机文件锁，`target/operations.port` 只记录联调端口。正式入口不使用此文件，联调脚本也不会使用正式站端口。关闭面板将释放临时数据库。

联调脚本传入 `--simulation.operations-enabled=true`。前端只在站点接口的 simulation 和 operationsEnabled 均为 true 时显示联调操作。联调站支持[站点档案](README.md#站点档案)与[通信档案](README.md#通信档案)编辑。S-A、S-B、C-A 是面板标签和初始业务编号。每次新建临时站都会生成新的设备 UUID，调用接口前请从 `GET /api/v1/network` 读取设备的 `id` 和当前 `revision`。面板只模拟这三台设备，新增档案不会自动生成面板硬件，未接入的从站会超时。活动告警阻止设备停用，已发生的告警保留当时记录的安装位置。

## 共享外设

临时站自动安装 [09-peripherals.sql](db/09-peripherals.sql) 并传入 `--simulation.peripherals-enabled=true`。已有常驻模拟库需要在对应站库一次性执行该脚本，按 [lab.py](simulator/lab.py) 的 `_runtime_grants` 给运行账号分配五张新表的最小权限，并给测试 Broker 增加专线主题，最后开启此参数并重启。安装开关默认为关闭，旧库未升级时仍可运行原采集计划。运行账号只读并追加原始采样与通信异常，不能修改原始批次。

| 设备 | 模拟网关主题前缀 | 固定读计划 | 换算 |
|---|---|---|---|
| DC:1 · DJSU2108 | firetopic/sim_meter | 从站 1，03，起点 0，17 字 | 字 0 为电压，字 7～14 为尖峰平谷 |
| AC:2 · DDSU2108 | firetopic/sim_meter | 从站 2，03，起点 0，14 字 | 字 6 为电压，字 11～12 为功率因数、频率 |
| IO:1 · JY-DAM0404 | firetopic/sim_io | 从站 1，01，起点 0，4 位 | 低四位按通道 1～4 排列，未使用位必须为零 |

每条专线用前缀加 `/down` 发请求，加 `/up` 接收。QoS 0，禁用保留消息。共用原采集调度、线路隔离、会话校验及存储故障恢复。公共表计独立于模块引用，改引用不改读计划。固定网关名、地址和专线仅用于回环模拟网关，不连接现场串口。

模拟规则 SIM-U32-1 以 0.1 V 为一计数。双字量按无符号高字在前演算，另留有符号首字乘 256 加次字的旧算法对照。电流、功率、电量分别除以 1000、10000、100。实际表显、旧接口、倍率和字序待核。两表独立低压计数，交流 198 V / 2 次，直流 21 V / 4 次。等于或超过限值即清零并恢复，超时只记中断。重启保留原计数与历史，必须有本会话的新有效批次才能显示在线。确认仅记站内管理员和时间。阈值与恢复口径均待实机确认。

站内接口前缀为 `/api/v1`，沿用管理员登录会话。

| 请求 | 说明 |
|---|---|
| GET /peripherals、/meters/latest、/io/latest | 传 module=smoke 或 current。查询全部外设、两表或四路线圈，读取结果包含引用状态、最后有效批次和通信质量 |
| PUT /peripherals/{ac、dc 或 io} | module、revision 和 view，支持 bound、unbound、off |
| GET /reports/meters、/meters/alarms/history | type=ac 或 dc。from、to 为含起不含末的毫秒时间。page 从 1 开始，limit 默认 20，最大 100。order 为 asc 或 desc。续页传首批 ceiling |
| POST /meters/{type}/alarms/confirm | 仅传 alarmId。按物理表核对，重复确认返回首次确认结果 |
| GET /devices/{id}/io | loop 默认为 0 表示整机。具体回路传 1～6，links 为匹配的关系 |
| GET /io/bindings | 查询全站关系和 revision |
| POST /io/bindings/preview、PUT /io/bindings | 传 revision、networkRevision、channel、signal 和 targets。signal 为 alarm 或 fault。每个目标传 deviceId 和 loop。仅替换选定通道同类事件的关系。冲突或版本过期返回 409 |

在 backend 下设置 JAVA_HOME 和 `$env:PYTHONPATH="$PWD/target/py03"` 后，执行 `python -B -X utf8 tests/power.py --ui`。专项测试使用独立 MySQL、EMQX、联调网关和 Chrome。查看 `target/power-c07.json` 的读帧、计数、绑定和事件记录，以及 `target/c07-*.png` 页面截图。运行完整回归时此项已包含在 `tests/simulation.py` 中。

## 启动条件

按 [后端构建](README.md) 生成 JAR，并准备 [模拟器依赖](simulator/README.md) 中的 EMQX 压缩包、paho、MySQL、Python 和 tkinter。联调入口使用 backend/target 下的本机缓存，不修改常驻服务。测试时使用 `.\告警控制联调.cmd --test`，不打开面板。

若使用自建模拟库，先选定对应库，在原有建表和种子脚本之后执行一次 [04-simulation.sql](db/04-simulation.sql)。两线站另需 [03-line2.sql](db/03-line2.sql)。安装档案和回路表后完成[设备 ID 迁移](README.md#设备-id-迁移)。运行账号的逐表授权见 [lab.py](simulator/lab.py) 的 _runtime_grants。一个站库只运行一个后端实例。启动不会自动升级已有库。MySQL 已联调，[openGauss 三模式验证](docs/kylin.md)已覆盖新库建表及只读采集，完整告警控制仍待联调。

## 自动化回归

在项目根目录运行 `.\告警控制联调.cmd --test-ui`，还需安装 Chrome 及 frontend 的锁定依赖。该命令在独立临时站运行 [Playwright 测试](tests/operations-ui.mjs)，浏览器与 Electron 加载正式 JAR 页面。测试通过本机管道改变模拟器输入，检查告警统计、恢复、确认、回路灯态、声音、CSV、控制与流水。部分异常用例在浏览器损坏 HTTP 响应，验证保留上次告警、查询原请求及禁止自动重发。截图保存在 backend/target/ops-*.png。音频测试检查浏览器音频节点，扬声器需人工试听。

## 试用顺序

1. 登录后点击「试听」，按需「启用本机声音」。仅当前可见页面对规则允许、活动且未确认的事件发声。本机静音保留视觉提示，也不会下发设备指令。在面板选 S-A，选择火警1并勾选风扇故障。在 C-A 勾选第1、6路越限。「告警中心 → 活动告警」应出现四条独立事件。持续异常只增加次数。
2. 点击「详情与确认 → 确认此告警」，该条退出未确认列表，仍留在活动列表。断线、重连或下发复位都不能直接解除事件。取消对应选项后，下一次有效状态才会结束该条事件。先恢复后确认也可以。历史和统计按首次发生时间查询，页面与导出使用 UTC+8。
3. 在 S-B 下拉框选「已执行·丢回执」并点「用于下次 MQTT 控制」，再进入 S-B 的「设备详情 → 设备控制 → 设备消音 → 确认发送」。面板已静音，页面显示回执超时。点「查询此请求」或流水中的请求号核对记录，查询不会重发。面板自带的本地控制按钮仅操作内存设备，不经过后端控制流水。
4. 选 C-A「旧系统回放」，状态应变为 PROFILE_MISMATCH，现有告警保留。回到简易模式后恢复有效采集。切换本身不代表恢复。

## 站端告警配置

临时站自动初始化。常驻模拟库在停站备份后，先完成[通信档案及六回路升级](README.md#六回路和文字位置)，在对应站库执行一次 [08-alarm-config.sql](db/08-alarm-config.sql)。以下是 MySQL 的最小授权示例，将库名和账号替换为本站实际值，授权后重启。每个库只运行一个站端实例。未升级的站库仍使用内置提示和本次会话参考线。

```sql
GRANT SELECT, UPDATE (level_values,revision,updated_at)
  ON firestation_sim_sc.alarm_reference TO 'station_sc'@'localhost';
GRANT SELECT, INSERT, UPDATE (threshold,template_id,sound_enabled,enabled,revision,updated_at,removed)
  ON firestation_sim_sc.alarm_rule TO 'station_sc'@'localhost';
GRANT SELECT, INSERT, UPDATE (content,revision,updated_at,removed)
  ON firestation_sim_sc.alarm_template TO 'station_sc'@'localhost';
GRANT SELECT, INSERT ON firestation_sim_sc.alarm_snapshot TO 'station_sc'@'localhost';
```

登录后访问以下接口，统一加 `/api/v1`。配置接口直接返回对象或列表。所有写请求使用 JSON。创建传 revision 0，修改和删除传读取到的版本。遇到 409 应重新读取核对，避免覆盖其他客户端的更改。

| 路径 | 方法和字段 |
| --- | --- |
| `/alarm-references` | GET、PUT。revision 和 levels，按示警至火警 2 的固定顺序传 5 个 0～65535 整数，空数组清除。单位为万颗/cc |
| `/alarm-templates` | GET 可筛选 module、type。POST 传 module、type、revision、content |
| `/alarm-rules` | GET 可筛选 module、deviceId、type。POST 字段见下例 |
| `/alarm-templates/{id}`、`/alarm-rules/{id}` | GET 详情，PUT 更新，DELETE 只传 revision。规则作用对象、模板模块及类型不可修改 |
| `/alarm-rules/preview` | POST 在规则字段上增加 words 数组。极早期 4 字，剩余电流 6 字。正常或其他信号返回空 signal，命中时返回 signal 和 policy |

```json
{
  "revision": 0, "networkRevision": 3, "module": "smoke", "deviceId": "4ce7718c62f6430dbff47e75a959d736",
  "type": "SMOKE_LEVEL", "loopNo": 0, "threshold": 4, "enabled": true,
  "sound": true, "templateId": null, "templateRevision": 0
}
```

示例中的 deviceId、networkRevision 和规则版本需按当前站点返回值替换。

networkRevision 使用当前设备档案版本。绑定模板时同时传入模板编号和版本。模板为 1～200 字单行纯文本，可替换 `{设备}`、`{范围}`、`{信号}`（原始信号代码）和报警级别专用的 `{级别}`，共最多 4 次。

- smoke 支持 SMOKE_LEVEL、WORK_ABNORMAL。报警级别按设备上报的 1～5 与 threshold 比较，大于等于时应用模板及声音选择。其余信号均为状态判定，threshold 固定为 1。current 的 CURRENT_LIMIT 绑定本机 1～6 路。两模块各支持 FAULT_0 至 FAULT_15，整机 loopNo 为 0。未知位及旧系统回放不参与判定。
- 活动事件重复采样只更新次数和证据，首次触发时的文案、编号、阈值及声音策略随事件同事务保存。规则版本的 R 和 T 分别是规则和模板的版本，T0 表示内置文案。未命中级别门槛仍记录事件并沿用原始类型，声音关闭。禁用自定义规则则回到内置提示。
- 同一设备、回路和类型只保留一条未删除规则。删除前需先停用，历史引用禁止删除。模板在规则或历史中被引用时也不可删除。设备仍绑定规则时按有历史的设备保护。已停用回路不会生成新越限事件。
- 用 `告警控制联调.cmd --test` 核对接口及同库重启，用 `--test-ui` 核对浏览器和 Electron。两种测试只连接隔离模拟环境。

## 参数读写

新版临时站使用 [04-simulation.sql](db/04-simulation.sql) 建表。已有联调库需要在更新程序前扩展 `sim_control.request_frame`，保留原流水。12 字参数组的 RTU 请求转为十六进制后占 66 个字符。选择对应模拟库后执行匹配数据库的语句。以下升级不适用于固定帧站。

```sql
-- MySQL
ALTER TABLE sim_control MODIFY COLUMN request_frame VARCHAR(96) NOT NULL;
-- openGauss（未联调）
ALTER TABLE sim_control ALTER COLUMN request_frame TYPE VARCHAR(96);
```

在已登录的联调站调用以下两个 POST 接口，路径均加 `/api/v1`。访问需要有效的模拟设备状态和当前站点的 networkRevision。切换设备或组后重新读取。只接受下表列出的组，地址、功能码、换算和写入长度由 [ParameterPlan](src/main/java/cn/firestation/acquisition/ParameterPlan.java) 选择。

| 设备 | 组 | 读取及设置范围 |
| --- | --- | --- |
| V1.5 | DAY、NIGHT | 8～17、18～27，火警 2 至示警，阈值和延时成对，整组写 |
| V1.5 | SWITCH | 01 读线圈，05 单写管道 1～4、使能 5～6 或场景辅助 9 |
| V1.5 | SCHEDULE、CLOCK | 28～31 昼夜起始时间、1～7 模拟时钟，整组写。时钟保存静态值供回读 |
| V1.5 | OPTIONS、COMM | 06 单写 34～37、39。32、33 只读。测试及复位仍使用设备控制 |
| C-A 简易模式 | UNDER、OVER | 128～133、134～139。三相阈值先列，三相延时后列 |
| C-A 简易模式 | I0、IR、OPEN | 140～151、152～163、164～175。六路阈值先列，六路延时后列 |
| C-A 简易模式 | ENV、MODEL | 176～177 温湿度上限。0～3 型号及版本只读 |

- `POST /devices/{id}/reads` 提交 `group` 和 `revision`。返回 fields、words、readAt、writeFunction 等。fields 与 words 按相同索引对应，writeFunction 为 0 表示只读。界面值等于原字减 offset 后除以 scale。剩余电流的电压和湿度按 10 倍编码，温度按 10 倍加 500 编码。湿度的 0～100% 为模拟输入约束。电流阈值、延时均保留原字。通信写入和剩余电流校时编码待核。
- `POST /devices/{id}/settings` 另传小写 UUID `requestId`、原始整数数组 `expected` 和按字段顺序排列的十进制字符串数组 `values`。单写组也需提交完整数组，限一处变化。整组写使用功能码 0x10。站端在同一线路锁中先重新读取，档案或原值冲突返回 409。写入前登记请求，写入后独立读取。返回 receipt 和可获得的 readback。
- 只有正确回执和整组一致才记 VERIFIED。已应答但回读不一致记 MISMATCH，无法回读记 READBACK_FAILED。丢回执保留 TIMEOUT，读到目标值也不提升为 VERIFIED。重复的相同请求只返回首次流水，不再次操作设备。结果不明时用 `GET /controls/{requestId}` 查单笔流水，或从设备控制查看历史。

## 接口

以下路径均加 `/api/v1`。先用现有 POST /session 登录，后续请求复用管理员会话。写请求使用 application/json。成功响应包含 simulation、requestTraceId、serverTime 和 data。时间为 UTC 毫秒。设备按本站台账校验，回路号为 1–6，事件中的 0 表示整机。

| 方法和路径 | 用途 |
| --- | --- |
| GET /operations/status | 每台设备的采样结果、最近尝试和有效时间、上次有效原帧。状态未验证时不能把空列表当作设备正常 |
| GET /alarms/snapshot | 管理员首页只读快照，无参数。data.status 为设备状态，data.active 为全部活动事件，data.unconfirmed 为未确认总数（含已恢复）。后两者来自同一可重复读事务。公共屏继续使用脱敏的 GET /live/alerts |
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
$network = Invoke-RestMethod "$base/network" -WebSession $station
$smoke = @($network.devices | Where-Object { $_.code -eq 'S-A' -and $_.module -eq 'smoke' -and $_.gatewayId -eq 'GW1' -and $_.slave -eq 1 })
if ($network.stationId -ne 'W-SC' -or $smoke.Count -ne 1) { throw '请核对模拟站及 S-A 接线' }
$deviceId = $smoke[0].id
$body = @{requestId=[guid]::NewGuid().ToString();action='TEST_FAULT'} | ConvertTo-Json
(Invoke-RestMethod "$base/devices/$deviceId/controls" -Method Post -ContentType application/json -Body $body -WebSession $station).data
Start-Sleep -Seconds 2
(Invoke-RestMethod "$base/alarms/active" -WebSession $station).data.items
$body = @{requestId=[guid]::NewGuid().ToString();action='TEST_STOP'} | ConvertTo-Json
(Invoke-RestMethod "$base/devices/$deviceId/controls" -Method Post -ContentType application/json -Body $body -WebSession $station).data
```

## 平面图与区域

新临时站自动建表。已有单站模拟库需先核对 02～10 表及原有授权，备份后在目标库依次执行 [11-floor.sql](db/11-floor.sql) 和对应的 [MySQL 图片列](db/mysql/11-image.sql) 或 [openGauss 图片列](db/opengauss/11-image.sql)，再追加权限。双模块 MySQL 示例见下，单模块替换为对应库和账号。openGauss 采用 public 模式及本站运行账号，逐表授权见 [lab.py](simulator/lab.py)。

```sql
GRANT SELECT, UPDATE (revision) ON firestation_sim_sc.floor_state TO 'station_sc'@'localhost';
GRANT SELECT, INSERT, UPDATE (parent_id,area_name), DELETE ON firestation_sim_sc.floor_area TO 'station_sc'@'localhost';
GRANT SELECT, INSERT, UPDATE (plan_name,image_version,mime_type,width_px,height_px,image_data), DELETE ON firestation_sim_sc.floor_plan TO 'station_sc'@'localhost';
GRANT SELECT, INSERT, DELETE ON firestation_sim_sc.floor_mark TO 'station_sc'@'localhost';
```

所有路径前缀为 `/api/v1/floor/{module}`，module 为 smoke 或 current。需本站管理员会话。图纸共用，设备和回路严格按模块查询。保存携带 stationId、revision、networkRevision，地图操作与站端操作日志同事务，冲突返回 409。地图变更不触发采集重启。标点引用的设备保留原档，先解除定位才能物理删除无历史设备。

| 请求 | 内容 |
| --- | --- |
| GET /layout | 区域树、图纸元数据、当前模块设备、回路和已保存点位 |
| POST /plans | 查询参数含版本、areaId、id 和 name，正文为 image/png 或 image/jpeg 原图。id 为 0 新建，否则替换本区指定图纸 |
| GET /image | 按 stationId、id 和 version 读取当前图版，失效图版返回 404 |
| PUT /layout | JSON 含版本和 action。area 传 id、parentId、name，id 为 0 新增。deleteArea、deletePlan 传 id |
| PUT /layout | mark 传 deviceId、planId、version 和相对左上角的 x、y 比例，范围各为 0～1。unmark 仅传 deviceId 和版本上下文。两者定位单路时追加 loopNo 1～6，整机省略该字段 |

在 backend 目录设置 JAVA_HOME 后执行 `python -B -X utf8 tests/floor.py` 测试接口及同库重启。附加 `--ui` 测试 Chrome，加上 `--ui --desktop` 还验证 Electron 与网页互读。截图写入 target/floor-*.png。测试只使用临时实例。

## 站端运维

临时站由 `simulator/lab.py` 初始化。升级已有常驻模拟库时，请先核对目标站和已有 02～09 表，保存原库副本。在本站库运行一次 [10-maintenance.sql](db/10-maintenance.sql)，给运行账号追加两张表的查询和插入权限。以下为双模块 MySQL 模拟库示例，单模块请换成本库及对应账号。

```sql
GRANT SELECT, INSERT ON firestation_sim_sc.station_settings TO 'station_sc'@'localhost';
GRANT SELECT, INSERT ON firestation_sim_sc.station_log TO 'station_sc'@'localhost';
```

重启站端后核对「系统设置」及「日志查询 → 运行 → 站端启动」。未安装增量表时监测页仍用默认展示参数，运维页会报告存储异常。新版不会自动升级旧库、删除历史或执行备份还原。

所有接口均需本站管理员会话，路径前缀为 `/api/v1`。首页和保留策略共享版本，每次提交追加一行，并在同一事务记录操作。另一窗口先保存时返回 409，须重读后核对。

| 方法与路径 | 字段与行为 |
| --- | --- |
| GET /settings 或 /retention | 返回 stationId、version、display、policy、updatedAt、periodMs、expiryMs。后两项来自启动参数，单位毫秒 |
| PUT /settings | stationId、version、refreshSeconds（1、2、5、10、30）、smokeSize、currentSize（2、4、6、8、16）、view（cards 或 list） |
| POST /retention/preview | stationId、version、measurements、alarms、logs。三个值均为 1～1200 的整数月。返回基准日、分项统计和 proof |
| PUT /retention | 原预览字段和 proof。只接受同一会话、同一天和相同版本及月数，写入后客户端重读核对 |
| GET /logs | 可选 type（运行或操作）、keyword（最多 80 字符）、from、to、cursor、limit（1～100）。时间为 UTC 毫秒，含起点不含终点。按时间及来源编号倒序，下一页沿用原筛选和 nextCursor |

以站端 UTC+8 当天零时回推整月，月末超出目标月时取该月最后一天。影响区间包含较早边界，排除较晚边界。测量按探测器与外设接收批次计数，告警按探测器和电表首次发生时间计数，日志包括站端记录和两类采集异常。预览反映查询时的数据量，延长策略不能补回缺失记录。

操作日志从安装后开始记录。成功的普通轮询不入站库，设备异常沿用采集事件汇总。除系统设置和保留策略外，既有接口在响应结束时另记日志，写入故障时在本地日志中按 requestTraceId 核对，不自动补录。HTTP 成功不能证明设备写入成功。

## 协议和数据边界

- 专用模拟主题为 `firetopic/{模拟网关}/ops/down` 和 `.../ops/up`，使用 QoS 0、非保留消息。载荷由 ASCII 标记 FS1、16 字节随机关联号和 RTU 帧组成。模式不匹配时用 PROFILE 标记代替 RTU。与原始测量主题隔离，不能把此通道透传到串口。
- 每条模拟操作线路按序处理，只接收当前会话、主题、关联号、地址、功能码、长度和 CRC 匹配的响应。写操作还核对回显地址与值或数量。通道关联号每次生成，区别于 API 去重用的 requestId。重连、超时、异常和坏帧不作为正常状态入库。
- 极早期采用 V1.5 的 04 起点 1 连读四字。报警级别 1–5 分别为示警、预警、巡警、火警1、火警2。变化时结束上一级并生成新事件。16 个故障位分别判定。工作异常与汇总故障重叠时只记录独立故障。站端申弘、南瑞怡和的对外点表不参与这条采集路径。
- 剩余电流按简易台架 03 起点 0 连读六字，字 4 为模拟故障，字 5 低六位为模拟回路越限。停用单路保留整机采样，该路不新建越限事件。已有活动告警的回路须等待恢复才能停用。整机故障记录整机位置，回路越限只取该设备对应回路的位置，未填写时留空。旧系统 28 个候选分支不生成此处事件。清警值、静音极性和故障位解释仅供模拟，现场定义待核对。
- 每条事件记录首次、末次、发生次数、最后原始帧、规则版本以及确认和恢复时间。事件和动作流水同事务提交。无效采样保留原事件。仅支持本机瞬时状态轮询，停机或断库期间发生又结束的异常无法补采。
