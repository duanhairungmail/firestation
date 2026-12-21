# 消防监测站后端

后端可选启用[模拟告警与设备控制](operations.md)。独立联调入口使用临时数据库和隔离的 MQTT 操作主题，下文默认启动流程仍为只读采集。

JAR 根路径已接入新版 Vue 前端。正式页面按站端能力启用模拟告警与控制。构建需要 Node 和 frontend 的锁定依赖。新版登录、历史、临时站启动和联合测试见 [前后端联调](../README.md)。正式入口为 `/`。默认 JAR 不发布旧的 prototype、smoke 和 current 页面。仅复现历史原型测试时在 Maven 构建命令追加 `-Plegacy-audit`，复现后重新执行默认构建。

这里是单站只读原型。Java 21 进程从固定的站点配置生成读计划，使用独立 MQTT 服务和 MySQL 模拟库。登录、查询和退出都不会触发设备操作。

- [阶段 08 前端只读原型与集成测试验收](../../firestation_Base/后端验收与测试/08-前端只读原型与集成测试验收-验收与测试报告.md)
- [阶段 07 实时数据、历史数据与查询接口验收](../../firestation_Base/后端验收与测试/07-实时数据、历史数据与查询接口-验收与测试报告.md)
- [阶段 06 剩余电流六回路只读采集验收](../../firestation_Base/后端验收与测试/06-剩余电流六回路只读采集实现-验收与测试报告.md)
- [阶段 05 极早期只读采集验收](../../firestation_Base/后端验收与测试/05-极早期只读采集实现-验收与测试报告.md)
- [阶段 04 调度与解析验收](../../firestation_Base/后端验收与测试/04-总线调度与报文解析机制-验收与测试报告.md)
- [阶段 03 独立网关、EMQX、双线接线及复现步骤](simulator/README.md)
- [知识库验收与测试索引](../../firestation_Base/后端验收与测试/README.md)
- [环境和依赖](docs/dependencies.md)
- [阶段 01 原始验证记录](docs/verification.md)
- [阶段 02 数据模型、D01～D07 实测和麒麟待验清单](docs/database-02.md)
- [MySQL 结构](db/mysql/02.sql)、[openGauss 结构](db/opengauss/02.sql) 和 [公共模拟台账](db/02-seed.sql)

## 在本机复现

阶段 08 在构建时复用同一工作区 frontend 的锁定依赖。首次构建先在 frontend 执行 `npm.cmd ci`（已安装可跳过）。Maven 在 validate 检查 Vue 运行库和 LICENSE 的源文件，在 verify 核对可执行 JAR 内两个条目均非空。首次使用需缓存 maven-antrun-plugin 3.1.0 及其依赖。站端运行时不需要 Node 或 CDN。

在 backend 目录打开 PowerShell。以下命令使用本机 IntelliJ 附带的工具，环境变量只影响当前终端。首次在其他机器构建时可使用任意本地 Java 21 JDK 和 Maven 3.9.9，去掉离线参数并允许 Maven 解析依赖。

```powershell
$idea = 'E:\IntelliJ IDEA 2024.3.6'
$env:JAVA_HOME = Join-Path $idea 'jbr'
$maven = Join-Path $idea 'plugins\maven\lib\maven3\bin\mvn.cmd'
& $maven "-Dmaven.repo.local=$PWD/target/m2" -o verify
python tests/d02.py
python tests/p01.py
python -B -X utf8 tests/audit.py
```

回归需要 PATH 上的 python、mysql 和 mysqld。本次使用 Python 3.14.7 标准库。脚本启动临时 MySQL、测试 MQTT 对端及打包后的 Java 进程，选择本机临时端口和随机测试口令，完成后停止进程、释放临时库。不会使用原站的配置、常驻 MySQL 或 EMQX。测试日志在 target 下。d02.py 包含预期的请求号冲突 ERROR 日志，以最终断言和进程退出码判断结果。运行时请保留 Python 断言。

本机可离线复用的缓存放在 target/m2。清理 target 会删除此缓存。有网络时也可在常规 Maven 环境直接执行 `mvn verify`。

审计专项 `tests/audit.py` 还使用 Node、Chrome 和 frontend 已安装的 playwright-core。它在回环测试库注入慢事件、持续写入失败和损坏明细，并用 8 秒临时会话检查页面到期清屏。测试夹具保留建库、故障注入与关闭实例权限，JAR 只拿到对应站点的运行账号。每次初始化都核对授权清单。

## 三个独立模拟站

| Spring profile | 站号 | MySQL 空库名 | 主题中间段 | 设备和读计划 |
| --- | --- | --- | --- | --- |
| w-s | W-S | firestation_sim_s | sim-s | S-A 从站 1，S01、S14 |
| w-c | W-C | firestation_sim_c | sim-c | C-A 从站 2，C72、C00 |
| w-sc | W-SC | firestation_sim_sc | sim-a | L1 共线，S01 → S14 → C72 → C00 |

每个进程只选一站，每条物理线只由一个进程负责。配置在 src/main/resources/application-w-*.yml。公共参数在 application.yml，默认周期 5000 ms、超时 1200 ms、保护窗口 500 ms、有效期 15000 ms。只连接回环地址，MySQL 默认 13306，独立测试 Broker 默认 11883，HTTP 默认 18080。站端订阅 `firetopic/sim-a/up`，发布 `firetopic/sim-a/down`。单模块站按表替换中间段。使用干净会话、QoS 0、非保留二进制 RTU 帧。

### 需要持续运行时

1. 准备独立 MySQL 模拟实例。以 W-SC 为例，在 backend 目录启动连接该实例的 mysql 客户端，在同一会话执行下方 SQL。另两个站替换库名。仅对新空库执行一次。运行账号需要模拟库各表的 SELECT，四张运行表的 INSERT，以及 latest_block 的 UPDATE。旧版 01 库保留原样，不自动迁移，另用独立实例准备 02 库。
2. 在隔离机器上将 FIRE_DB_USER、FIRE_DB_PASSWORD 和 FIRE_ADMIN_PASSWORD 注入后端进程环境。唯一账号为 admin，仓库中没有可核实的基线口令，不设置默认值。若模拟 Broker 需要认证，另设 FIRE_MQTT_USER 和 FIRE_MQTT_PASSWORD。
3. 使用下方 Java 命令启动。未开启 Broker 时可登录查历史。启动独立模拟 Broker 和模拟网关后，待全部订阅成功再发送读请求。退出用 Ctrl+C。

```sql
CREATE DATABASE firestation_sim_sc;
USE firestation_sim_sc;
SET NAMES utf8mb4;
SOURCE db/mysql/02.sql
SOURCE db/02-seed.sql
```

```powershell
& "$env:JAVA_HOME/bin/java.exe" -jar target/firestation-0.1.0.jar --spring.profiles.active=w-sc
```

### 阶段 08 统一只读页面

启动后打开 [站端监测页](http://127.0.0.1:18080/)，使用 admin 和本次配置的管理员口令。登录后从站点接口加载模块，按名称或编号筛选设备。列表、详情默认 2 秒刷新，可选 1、2、5、10 或 30 秒。查询失败时保留带时间的旧值并停止刷新。恢复后点“重试”。

管理员会话最长 20 分钟，可通过 `admin.session-lifetime` 调整。自动刷新不会延长该时限，响应头 `X-Session-Remaining-Ms` 给出剩余时间。登录连续失败 5 次后，本进程暂停接受新登录 30 秒。冷却期间不延长等待，已登录的读取不受影响。

列表和详情的每个区块都带 `remainingMs` 与 `line`。页面从请求发起时保守计时，到期或转入后台后撤销“有效”，保留原值与采集时间，收到新证明后才能恢复。缺少单调计时且墙钟异常时返回 `CLOCK_ANOMALY` 和空年龄。工程量历史先按整批分页、核对原帧与明细，最后按回路和指标裁剪。

- 详情按区块核对规则、原始字和 sampleId。电流表点回路号后展开对照栏，设备级状态字始终单列。latest 新增 loopLocations，按回路号提供查询时的台账位置，空位置不猜测。
- 从测点打开历史。站点时间为 UTC+8，查询含起点、不含终点。每页样本按采集时间倒序，趋势为本页正序散点。切换条件后重新取首页，历史不定时轮询。
- 阶段 08 复现需要与 05 相同的 Chrome、Node、playwright-core 和本地隔离环境。执行下方命令，结果在 target/b08-年月日-时分秒。分组重跑可在命令尾追加 single、B01、S01、B02、C02、B05、S05、C05、B06、dual、B08、S08、C08、Q1、Q3、Q12、Qmix。B02 组包含 B03、B04。B06 的等长计划另见 Maven verify 中 RequestSlotTest 的 T04，正式下行仍限四块。

```powershell
python -X utf8 tests/b08.py
```

### 阶段 07 站内只读接口

所有路径均以 `/api/v1` 开头。使用 admin 和环境变量注入的口令，原型仅监听回环地址。登录、退出和原帧数组使用响应头 `X-Request-Trace-Id`、`X-Server-Time`，其余业务响应还包含 `requestTraceId` 和 `serverTime`。会话失效后重新登录。查询不会发出设备指令。

| 请求 | 说明 |
| --- | --- |
| POST /session | JSON 正文传 account 和 password。成功返回 204，后续请求携带会话 Cookie |
| DELETE /session | 注销当前登录会话，返回 204 |
| GET /station | name 沿用站号，timeZone 为 Asia/Shanghai。modules 限定模块，brokerState 反映订阅。pausedBuses 包含尚未关闭存储缺口的线路，lines 按线路返回任务状态、进度时间、退出原因及存储状态 |
| GET /devices | 可传 module（smoke 或 current）、keyword（编号或名称的字面子串）、cursor、limit。按设备编号升序，附区块时效摘要 |
| GET /devices/{id}/latest | 每块独立的时效、通信记录和 reading。可传 loopNo=1～6 筛选 C72，C00 保留设备级两字 |
| GET /devices/{id}/history | 必传 block。可传 from、to、metric、loopNo、cursor、limit。例如 `/api/v1/devices/S-A/history?block=S14&metric=temperature` |
| GET /devices/{id}/frames | 原阶段 01 无参历史数组迁至此处，最近 50 批原帧，rawFrame 为 Base64 |

- 设备列表、历史均返回 `items` 和 `nextCursor`，默认每页 20，允许 1～100。下一页原样带回筛选条件及 cursor。末页游标为 null，换条件或服务重启后重取首页。历史按 receivedAt、blockSeq、sampleId 降序，时间窗使用 UTC 毫秒 [from,to)，省略时默认下界 0、上界 Long.MAX_VALUE。按整批分页。
- S01 支持 smokeline。S14 支持 temperature、humidity、voltage，单查 tempsign 时只返回诊断字。C72 支持 totalLeakage、resistiveLeakage、powerFactor、fundamental、h3、h5、h7、h9，只有该区块的历史允许传 loopNo。C00 支持 statusWord4、statusWord5。
- `blocks[].freshness` 用于展示四态。站点 plans 的 freshSampleId 保留阶段 04 的提交证明语义。按 sampleId、requestId 核对原帧，按 requestTraceId 核对 HTTP 访问日志。三者各自独立。
- 错误响应含 reason 与 message。无效参数 400，未登录 401，停用模块 403，未知设备 404，读库或批次复核失败 503。正常空窗返回 200 和空 items。
- 完成 Maven 构建后，在 backend 运行 `python -X utf8 tests/q07.py`。它仅对临时 MySQL 和本机 JAR 操作，在 target/q07-年月日-时分秒 下保存证据。Q-T08 使用启动参数 `--simulation.polling-enabled=false` 保留订阅并暂停定时任务，默认启用轮询。

## 代码边界

| 位置 | 职责 |
| --- | --- |
| FirestationApplication | 启动、限定单个站点 profile、装配配置和台账 |
| station | 校验模式、模拟库、物理线路、主题、从站、设备标识、计时与模块，编译不可变计划 |
| smoke、current | 绑定各自点表版本、回路和只读区块，不持有网络或数据库连接 |
| acquisition | PollCoordinator 为每条物理线创建一个 BusWorker。RequestSlot 串行裁决，MqttTransport 核对会话与精确主题，FrameValidator 校验并生成 UINT16 字数组 |
| storage | MyBatis 负责台账核验、区块批次与测点、最新指针事务、异常事件及快照分页。失败进入 PAUSED，每 2 秒探测，核对后进入 TRIAL。新采样完整提交后记录恢复时间，缺口事件写入成功后解除故障 |
| query | 管理员会话、本站菜单范围、状态和历史。只读接口没有向调度器下发命令的路径 |
| simulator | 独立 Python 网关、真实 EMQX 启动器、场景表、双线配置和离线核对，不进入 JAR |
| tests | 保留阶段 01、02 的固定帧和简化 MQTT 对端回归 |

## 阶段 04 调度与归属

- 启动时从已启用模块的 ReadPlan 生成 PollPlan，按从站和模块区块顺序执行。每条线仅保留一轮到期机会。超时或发送结果未知时，本轮跳过同设备后续区块。确定的异常码仅结束当前块。
- 发布前登记 RequestContext。接收器以入口单调时间判定，达到截止点即超时。槽在提交期间保持占用。异常、噪声、重复和过期帧不更新有效时间，原有成功样本按原接收时间自然过期。断线或存储暂停会使查询失去当前有效证明。
- 默认模拟台架约定旧帧在 G 内消失。同站同功能码的不同长度请求之间也保留 G，因为异常帧不带数量。开启 `--simulation.bounded-residual=false` 后，已发送特征在进程内持续受阻，重连不会解除。只有独立的 B06 测试通道可提供整线清空证明，应用没有人工放行或任意地址读取接口。
- 仅在隔离试验打开 `--logging.level.cn.firestation.acquisition=DEBUG`。BUS_BEGIN、BUS_END 用 request 关联，BUS_ROUND 记录轮耗时、延迟及合并数。utc 为 UTC 毫秒，start、deadline、received、end、wait、duration 和 delay 为单调纳秒。复现见[模拟器说明](simulator/README.md)。

无法从响应中检测突破残留约定的同形旧包。现场接入前仍需确认通道残留上界、清空机制及 CRC 格式。

## 阶段 05 极早期采集与复现

仅在历史回归构建中，启动 W-S 或 W-SC 后，在站端访问 [极早期只读核对页](http://127.0.0.1:18080/smoke.html)，用环境变量配置的管理员口令登录。页面每两秒查询一次，设备选择来自当前站点台账。页面由后端 JAR 提供，独立于 frontend 桌面项目。

- `blocks[].reading` 与指定区块的历史元素共用结构。用 sampleId 对照采集批次，requestId 对照请求。points 返回原值 raw、十进制 value、单位和来源。diagnostics 保留同批所有原始字和规则版本。地址 14 的符号只参与温度计算和诊断。
- S01 地址 1 原值 0～1000，万颗/cc 沿用旧页标注。S14 从地址 14 起依次为符号 0 或 1、温度幅值、湿度、电压，后三项范围 0～9999，按百分之一换算。任一字越界，整块拒收，事件码为 `SMOKE_RANGE_地址`。协议状态、阈值、故障、报警和控制均未增加。
- 详情以每块 freshness 为准。UNKNOWN 缺测，LAST_KNOWN 保留上次值及原因，STALE 达到有效期，FRESH 为本次会话成功且最近尝试未失败。站点摘要的 freshSampleId 沿用阶段 04 语义。历史不回填当前时效。带区块的接口按本站设备的模块和点表限定范围。

完成上述 Maven 构建后，在 backend 目录运行 `python -X utf8 tests/s05.py`。除前述 MySQL、Python 和 Java 外，还需 Node、Chrome 和 frontend 已安装的 playwright-core。测试通过回环 MQTT 短包对端逐笔核对请求，临时启动 MySQL、JAR 和无头浏览器。结果目录为 `target/s05-年月日-时分秒`，含原帧轨迹、逐字 TSV 与六张截图。测试不依赖常驻站端或 EMQX。

## 阶段 06 剩余电流六回路

仅在历史回归构建中，启动 W-C 或 W-SC 后，访问 [六回路只读核对页](http://127.0.0.1:18080/current.html)。登录后点“刷新数据”读取最新值与历史，按设备、区块、回路查看最近 50 批。翻批沿用本次查询结果，刷新回到第一批。页面由后端 JAR 提供。

- 本期使用模拟型号 `SIM-C6` 和版本 `CURRENT-RAW-R1`。自定义站点 YAML 的 current 设备也需增加 `model: SIM-C6`，列齐回路 1～6。数据库沿用版本 2，无需迁移。enabled 反映查询时的 device_loop 配置，停用回路仍有全部原始字。
- C72 一次读取 72～136，保留完整帧，仅 75～122 写入业务明细。C00 一次读取 0～5，仅保存地址 4、5，scopeNo 为 0。查询按地址升序返回 points，使用 scopeNo 和 metric 定位。raw 始终为无符号字，缺测为 null，状态字另给 hex。
- legacyShort 复原旧有符号解释。legacyValue 仅按旧页口径计算，legacyUnit 为旧页单位。只有频谱项提供 protocolValue，使用 UINT16 × 0.01，协议单位待核。source 说明依据。没有合并的工程值、位告警、控制或上送。
- 有残留上界的模拟台架中，C72 收到本从站 03 少一字或完整坏 CRC 帧后仍等待有效响应。到截止点仍未成功记 DAMAGED_C72，整线隔离 G 后可继续 C00。完全无响应、无界条件下坏帧超时和发送结果未知均沿用阶段 04 跳站策略。

使用与阶段 05 相同的构建和浏览器环境，在 backend 运行 `python -X utf8 tests/c06.py`。脚本从回环 MQTT 端逐笔比对下行，自动启动临时 MySQL、JAR 和无头 Chrome，输出 `target/c06-年月日-时分秒` 下的原帧、逐点表、浏览器文本和截图。
