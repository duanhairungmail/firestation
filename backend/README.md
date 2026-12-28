# 消防监测站后端

正式站安装请使用 [production 配置与现场切换步骤](docs/production.md)。正式站独占常驻库，初始无设备，默认仅建档和订阅核线。下文的模拟站安装脚本和测试账号仅用于开发测试。

[第三方取数协议与接口测试](docs/partner-v11.md) 按麒麟 V1.1 正文对外提供极早期接口，保留剩余电流扩展。22 条路径涵盖 23 项功能，其中四个设备写入口当前仅验证拒绝行为。

后端可选启用[模拟告警与设备控制](operations.md)。独立联调入口使用临时数据库和隔离的 MQTT 操作主题，下文默认启动流程仍为只读采集。

JAR 根路径已接入新版 Vue 前端。正式页面按站端能力启用模拟告警与控制。构建需要 Node 和 frontend 的锁定依赖。新版登录、历史、临时站启动和联合测试见 [前后端联调](../README.md)。正式入口为 `/`。默认 JAR 不发布旧的 prototype、smoke 和 current 页面。仅复现历史原型测试时在 Maven 构建命令追加 `-Plegacy-audit`，复现后重新执行默认构建。

Java 21 进程从单站安装配置生成读计划，使用本机 MQTT 服务和独立 MySQL 或 openGauss 站库。站点档案独立保存，登录、查询、编辑档案和退出都不会触发设备操作。

- [阶段 08 前端只读原型与集成测试验收](../../firestation_Base/后端验收与测试/08-前端只读原型与集成测试验收-验收与测试报告.md)
- [阶段 07 实时数据、历史数据与查询接口验收](../../firestation_Base/后端验收与测试/07-实时数据、历史数据与查询接口-验收与测试报告.md)
- [阶段 06 剩余电流六回路只读采集验收](../../firestation_Base/后端验收与测试/06-剩余电流六回路只读采集实现-验收与测试报告.md)
- [阶段 05 极早期只读采集验收](../../firestation_Base/后端验收与测试/05-极早期只读采集实现-验收与测试报告.md)
- [阶段 04 调度与解析验收](../../firestation_Base/后端验收与测试/04-总线调度与报文解析机制-验收与测试报告.md)
- [阶段 03 独立网关、EMQX、双线接线及复现步骤](simulator/README.md)
- [知识库验收与测试索引](../../firestation_Base/后端验收与测试/README.md)
- [环境和依赖](docs/dependencies.md)
- [阶段 01 原始验证记录](docs/verification.md)
- [麒麟 Chromium 与 Electron 三模式实测、openGauss D01～D07 与 MySQL 对照及复测](docs/kylin.md)
- [阶段 02 数据模型与原始 MySQL 实测](docs/database-02.md)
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

Windows 上旧站可能仍占用默认包。若已在 target 放置通过验证的 `firestation-0.1.0.next.jar`，启动脚本会在它比默认包更新时使用它。之后重新构建默认包就会恢复使用默认包。已运行的站点保持原版本。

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
2. 在隔离机器上将 FIRE_DB_USER、FIRE_DB_PASSWORD 和 FIRE_ADMIN_PASSWORD 注入后端进程环境。内置管理员账号为 admin，仓库中没有可核实的基线口令，不设置默认值。若模拟 Broker 需要认证，另设 FIRE_MQTT_USER 和 FIRE_MQTT_PASSWORD。
3. 使用下方 Java 命令启动。未开启 Broker 时可登录查历史。启动独立模拟 Broker 和模拟网关后，待全部订阅成功再发送读请求。退出用 Ctrl+C。

```sql
CREATE DATABASE firestation_sim_sc;
USE firestation_sim_sc;
SET NAMES utf8mb4;
SOURCE db/mysql/02.sql
SOURCE db/02-seed.sql
SOURCE db/05-station-profile.sql
SOURCE db/06-network.sql
SOURCE db/07-loop-profile.sql
```

手动建模拟库还要执行下文的设备 ID 迁移，再以运行账号启动。内置联调入口会在临时库就绪后自动完成换号。

```powershell
& "$env:JAVA_HOME/bin/java.exe" -jar target/firestation-0.1.0.jar --spring.profiles.active=w-sc
```

### 站点档案

临时站由 [lab.py](simulator/lab.py) 初始化。已有库升级时，在选定的站库单独执行一次 [05-station-profile.sql](db/05-station-profile.sql)，给对应运行账号授予该表的 SELECT、INSERT 权限，保留安装表只读权限。以 MySQL 双模块站为例，按实际库名和账号替换下列值。

```sql
USE firestation_sim_sc;
SOURCE db/05-station-profile.sql
GRANT SELECT, INSERT ON firestation_sim_sc.station_profile TO 'station_sc'@'localhost';
```

运行进程不会自动建表。启动时加载最新版本，尚未升级时使用站号显示，管理页提示档案不可用。每个站库使用一个站端进程，按站号和版本追加快照，记录时间、admin 账号及请求号。临时库释放时也会释放档案。

- 登录后 `GET /api/v1/station/profile` 返回 stationId、revision、fields、updatedAt 和 updatedBy。首次读取版本为 0。请求号和服务端时间取响应头。
- `PUT /api/v1/station/profile` 只提交原 stationId、原 revision 和完整 fields。name、code 必填，address、server、mqtt、user 未配置时传空字符串。平台地址可用主机和端口，服务器支持 HTTP(S)，MQTT 支持 tcp、ssl、mqtt、mqtts、ws、wss。禁止附带认证信息、查询串或片段。保存成功返回新版本，409 时重新读取并核对差异，503 时保留草稿并核实写入结果。
- 运行 `python -B -X utf8 tests/integration.py` 可验证网页与桌面端同步、重启、并发写入、站点隔离和档案故障。已用 MySQL 测试。openGauss 已核对档案保存、版本冲突和同库重启，完整双端测试待验。

### 通信档案

临时站自动创建 [06-network.sql](db/06-network.sql)。已有 MySQL 模拟库先备份并停站，核对站号及原始安装绑定，再在目标库执行一次建表和授权。新库若已执行上面的建表命令，只需追加授权。运行账号的其他权限见 [lab.py](simulator/lab.py) 中的 `_runtime_grants`。

```sql
USE firestation_sim_sc;
SOURCE db/06-network.sql
GRANT SELECT, INSERT ON firestation_sim_sc.network_change TO 'station_sc'@'localhost';
GRANT SELECT, INSERT, DELETE ON firestation_sim_sc.gateway TO 'station_sc'@'localhost';
GRANT SELECT, INSERT, UPDATE (port_no,timeout_ms,guard_ms), DELETE ON firestation_sim_sc.bus TO 'station_sc'@'localhost';
GRANT SELECT, INSERT, UPDATE (bus_id,gateway_id,slave_addr,name), DELETE ON firestation_sim_sc.device TO 'station_sc'@'localhost';
```

单库由一个站端进程独占。首次编辑前核对安装文件与物理表，之后启动时从物理表和最新档案重建两类设备的计划，安装文件仍限定站号、模块和 Broker。请勿直接改表或清空修订。旧库请先完成下方升级。已验证本机 MySQL，openGauss 待验证。

管理员登录后使用以下 `/api/v1` 接口。请求追踪号在响应头。配置写入与审计记录在同一事务内，写成功返回完整清单。保存前等待在途请求结束，变更采集计划时重建 MQTT 会话，经过隔离期后再轮询。

**已有站库升级**

1. 先停站，备份并核对目标库。仅适用于本项目旧站库。检查 `SELECT gateway_id,COUNT(*) FROM bus GROUP BY gateway_id HAVING COUNT(*)>1`，若有结果先核实物理接线，不能自动合并。新建库已含下面的字段与约束，不重复执行。
2. 已有 `network_change` 但缺少 `business_code` 列时，执行一次 [13-network-code.sql](db/13-network-code.sql)。若缺少 `device.gateway_id`，按实际引擎执行一次 [MySQL 14](db/mysql/14-device-gateway.sql) 或 [openGauss 14](db/opengauss/14-device-gateway.sql)。MySQL 的 DDL 可能分步提交，遇错立即停止，核查已完成步骤后再恢复。
3. 给原运行账号补充设备网关字段的更新权限，例如 MySQL 双模块模拟库使用 `GRANT UPDATE (gateway_id) ON firestation_sim_sc.device TO 'station_sc'@'localhost'`。正式站按实际库名、运行账号和[安装模板](tools/prepare_station.py)核对。确认 `SELECT COUNT(*) FROM device d JOIN bus b ON b.bus_id=d.bus_id WHERE d.gateway_id<>b.gateway_id OR d.gateway_id IS NULL` 返回 0，再按下面步骤完成设备换号后启动新版。核对旧主题、串口、设备地址和历史。旧网关未绑定串口时，在网关管理补齐后保存。

网关和设备的业务编号 `code` 可修改，限 1～32 位大写字母、数字、下划线和短横线，首位为字母或数字。同站同类唯一，设备跨模块校验，停用仍占号。新增网关、极早期设备和剩余电流设备均由站端生成 32 位小写 UUID v4，去掉短横线。修改编号不换 ID，删除后复用编号也会分配新 ID。关联字段、接口路径、历史和外部协议使用内部 ID。设备通过 `device.gateway_id` 直接关联网关。`bus` 用于保存每个网关的串口参数和维持历史外键，`busCodes` 将采集通道 ID 映射到网关编号。

#### 设备 ID 迁移

仅限本项目单站库。先完成上面的结构升级和 06、07 表安装，停止站端及其他写入，备份并验证能恢复。保留数据库服务运行。用有权读写本站全部表的维护账号临时提供 `FIRE_DB_USER`、`FIRE_DB_PASSWORD`，不要扩展站端运行账号的权限。工具只连接本机，按引擎、数据库端口和站号确定库名并校验站点。以下示例在 backend 目录预检 MySQL 模拟站，正式站应替换为对应端口及站号。

```powershell
& "$env:JAVA_HOME/bin/java.exe" "-Dloader.main=cn.firestation.storage.DeviceIdMigration" -cp target/firestation-0.1.0.jar org.springframework.boot.loader.launch.PropertiesLauncher mysql 3306 W-SC
```

- 默认只读，核对库名、站号、设备总数 `total` 和待迁移数 `pending`。确认后在同一命令末尾追加 `--apply`。openGauss 用 `opengauss 端口 站号`，另在 `-cp` 前传入 `-Dloader.path=/实际驱动目录/`，须先在目标版本隔离库验证。
- 已生成的标准 UUID 不重复换号。其余设备含停用设备一起更新，保留业务编号、网关、地址、采样、最新指针、回路、平面图、告警、控制记录及干接点关联。工具在单个事务中暂存关联，历史批次会写两次，请预留足够事务日志空间。失败时回滚，按提示排查后重新预检。
- 再次预检应显示 `pending=0`。恢复运行账号后启动站端，用 `GET /api/v1/network` 核对 `devices[].code` 与 `devices[].id`，同步外部系统。旧 ID 无别名，原有审计日志文本不改写。需要回退时停站恢复整库备份与原版程序。

首页先读取 GET /station，将 networkRevision 作为 `X-Network-Revision` 请求头传给本轮 GET /devices 与 GET /devices/{id}/latest。站端在同一个读锁内核对版本并查询，旧版返回 409 NETWORK_CONFLICT，格式错误返回 400。页面收到版本冲突后丢弃本轮清单、快照和游标，重新取得站点计划。其他客户端可省略此请求头。写入继续用请求体的 stationId 和 revision。

| 路径 | 用途 |
| --- | --- |
| GET /network | 返回 stationId、revision、默认计时、网关列表和设备列表，包含停用设备。GET /station 的 networkRevision 用于检查是否需要重载 |
| GET /gateways | 查询网关和串口参数。网关和设备均支持 GET /集合名/{id} |
| POST /gateways、/devices | 新增，JSON 包含 stationId、revision、code、name 和对应配置字段。仅设备新增仍允许旧客户端传 id 作为初始编号 |
| PUT /集合名/{id} | 完整替换可编辑字段，传 code 改号，省略 code 保留当前编号。省略选填资料会清空，省略 enabled 沿用对应站型的新增默认值 |
| DELETE /集合名/{id} | JSON 仅含 stationId 和 revision。网关存在关联设备或采集事件时拒绝。已有历史的设备改为停用，活动告警阻止停用 |

网关填写 port、timeoutMs、guardMs。新增时不接受 id、key 或主题。新网关使用去掉短横线的小写 UUID，网关订阅 `firetopic/{id}/down`、发布 `firetopic/{id}/up`。旧网关沿用历史主题，均以返回的 down、up 为准。旧版独立线路接口已移除，前后端需一起升级。设备填写 gatewayId 和 slave，选填 enabled、location、manufacturer、model、owner、phone、siteAddress、remarks、sort。极早期使用 SMOKE-V15-R1，剩余电流使用 CURRENT-RAW-R1，禁止上传原帧或修改 Broker。配置版本过期、物理归属冲突或在途请求未结束均返回 409，核对最新状态后再提交。

### 六回路和文字位置

临时站自动创建 [07-loop-profile.sql](db/07-loop-profile.sql)。已有 MySQL 模拟库先备份并停站，完成上面的 06 升级后执行下列 SQL。新建库已经建表时只执行授权。单模块站按实际库名和账号替换。

```sql
USE firestation_sim_sc;
SOURCE db/07-loop-profile.sql
GRANT SELECT, INSERT ON firestation_sim_sc.loop_profile TO 'station_sc'@'localhost';
GRANT SELECT, INSERT, UPDATE (location,enabled), DELETE ON firestation_sim_sc.device_loop TO 'station_sc'@'localhost';
```

沿用管理员会话和 `/api/v1`。新增设备传 `module: "current"`，其余整机字段同极早期，省略 module 的新增请求沿用极早期。已有设备不能换模块。剩余电流按 SIM-C6、CURRENT-RAW-R1 读取 C72 和 C00，资料中的型号只供登记。省略 loops 时新增自动初始化六路，整机编辑保留原六路。

| 接口 | 操作 |
| --- | --- |
| GET /devices/{id}/loops | 读取本机 1～6 路。在路径后追加 /3 可只读第 3 路 |
| GET /current/loops | 包含停用档案。可选 deviceId 和 location，按设备内部 ID 和回路位置片段筛选 |
| PUT /devices/{id}/loops | JSON 携带 stationId、revision 及完整 loops 数组。每项包含整数 loopNo、布尔 enabled 和字符串 alias、location、startPoint、endPoint、model、specification。编号须恰好覆盖 1～6，顺序不限 |
| PATCH /devices/{id}/position | JSON 携带 stationId、revision、location。整机可另传 siteAddress，省略则保留原地址。单路另传 loopNo，不能同时传 siteAddress。空字符串清除对应字段 |

比如 `PATCH /api/v1/devices/{电流设备ID}/position` 提交 `{"stationId":"W-SC","revision":3,"loopNo":3,"location":"三层东柜"}`。站号和版本取自当前 GET /network。整机位置和地址各限 100 字，单路位置 128 字，别名及线缆型号各 64 字，起点、终点、规格各 100 字。修改与审计共用配置版本。每次电流档案提交都把对应六路追加到 loop_profile，整机物理删除仍保留审计。设备 createdRevision 可区分同号重建，初始安装设备为 0。

使用 `python -B -X utf8 tests/network.py` 检查跨线路同址采集、六路一致性、资料回滚、位置清除、历史与重启。浏览器及 Electron 回归使用 `python -B -X utf8 tests/integration.py`。使用 `python -B -X utf8 tests/connected.py` 单独复现独立 EMQX 在线配置、分页和导出对账，先把 PYTHONPATH 设为 target/py03。

需要保留已运行的默认站时，可用 Maven 参数 `-Psimulation-check` 构建 target/firestation-check.jar，并在单项测试进程中设置 `FIRE_SIM_CHECK=1`。历史原型回归使用 `-Psimulation-check,legacy-audit`。测试完毕清除该变量。正式入口组合测试 tests/simulation.py 按启动脚本的选包规则检查 JAR，并在报告中记录文件名和校验值。

### 阶段 08 统一监测页面

启动后打开 [站端监测页](http://127.0.0.1:18080/)，默认直接显示监测数据，可切换模块或按名称和编号筛选设备。需要操作时再登录。列表、详情默认 2 秒刷新，可选 1、2、5、10 或 30 秒。查询失败时保留带时间的旧值。公共监测页自动重试，管理员页面可点“重试”。

各角色会话默认最长 20 分钟，可通过 `admin.session-lifetime` 调整。自动刷新不会延长该时限，响应头 `X-Session-Remaining-Ms` 给出剩余时间。登录连续失败 5 次后，本进程暂停接受新登录 30 秒。冷却期间不延长等待，已登录的读取不受影响。

列表和详情的每个区块都带 `remainingMs` 与 `line`。页面从请求发起时保守计时，到期或转入后台后撤销“有效”，保留原值与采集时间，收到新证明后才能恢复。缺少单调计时且墙钟异常时返回 `CLOCK_ANOMALY` 和空年龄。工程量历史先按整批分页、核对原帧与明细，最后按回路和指标裁剪。

- 详情按区块核对规则、原始字和 sampleId。电流表点回路号后展开对照栏，设备级状态字始终单列。latest 返回整机 location、siteAddress 和 loops 资料，保留按回路号索引的 loopLocations。空位置不猜测。
- 从测点打开历史。站点时间为 UTC+8，查询含起点、不含终点。每页样本按采集时间倒序，趋势可看本页或完整区间的正序散点。切换条件后重新取首页，历史不定时轮询。
- 阶段 08 复现需要与 05 相同的 Chrome、Node、playwright-core 和本地隔离环境。执行下方命令，结果在 target/b08-年月日-时分秒。分组重跑可在命令尾追加 single、B01、S01、B02、C02、B05、S05、C05、B06、dual、B08、S08、C08、Q1、Q3、Q12、Qmix。B02 组包含 B03、B04。B06 的等长计划另见 Maven verify 中 RequestSlotTest 的 T04，正式下行仍限四块。

```powershell
python -X utf8 tests/b08.py
```

## 站端账号与权限

站端每进程独占一个站库。内置 admin 由 FIRE_ADMIN_PASSWORD 初始化，用户表不保存此口令。新增用户由管理员在界面维护，登录名为小写字母开头的 1～16 位小写字母、数字、下划线或短横线。个人口令长度为 10～128 个字符，采用独立随机盐和 PBKDF2-HMAC-SHA256 保存验证值。管理接口只返回登录名、姓名、角色和版本。新增、更新和删除与操作日志同事务提交。修改任一用户后，该进程内该用户的旧会话下次请求返回 401。

新临时站由 lab.py 自动建表、授权和生成 oper、audit 各自的随机口令。常驻站库只预置内置管理员。升级前请备份并停站，确认已安装 10-maintenance.sql，执行一次 [12-users.sql](db/12-users.sql)，再给本站运行账号增加下列权限。MySQL 双模块站示例如下，单模块替换库名和账号。openGauss 使用当前库的 public 模式，授权模板见 [lab.py](simulator/lab.py)。

```sql
GRANT SELECT, INSERT, UPDATE (display_name, role_code, salt_hex, verifier, revision), DELETE
ON firestation_sim_sc.station_user TO 'station_sc'@'localhost';
```

| /api/v1 下的接口 | 使用范围 |
| --- | --- |
| POST /session、DELETE /session | 登录成功返回 204、会话 Cookie 和 X-Station-Role、X-Station-Account。三角色均可注销 |
| GET /workspace | 操作员获取站点、模块和设备清单，审计员只获取站号和站名 |
| GET、POST、PUT、DELETE /users | 管理员查、新增、修改、删除。新增传 account、name、role、password，修改携带 revision，省略 password 保留原口令，删除传 account 和 revision |
| GET /devices/{id}/history、GET /alarms/stats | 管理员及操作员。统计要求已启用模拟告警 |
| GET /operator/meters、GET /reports/meters、GET /meters/alarms/history、POST /meters/{type}/alarms/confirm | 管理员及启用极早期模块的操作员，仅限已启用模拟电表的站。电表由双模块共用，确认在站内生效 |
| GET /logs | 管理员和审计员 |

其余站内配置、原帧、告警确认和设备操作仅限管理员。第三方协议登录独立。临时站和独立站默认开启本机只读监测。无需会话即可通过 `GET /live/station`、`/live/devices`、`/live/devices/{id}/latest` 和联调站的 `/live/alerts` 查看设备实时值、位置和活动告警。服务仍仅监听本机回环地址。显式设置 `--simulation.public-monitor=false` 可关闭公开监测，首页显示关闭提示，可手动登录。

构建后在 backend 执行 `python -B -X utf8 tests/roles.py --ui` 可使用临时 MySQL、站端和 Chrome 验证三角色权限、用户变更、日志和旧会话失效。

### 阶段 07 站内只读接口

所有路径均以 `/api/v1` 开头。使用 admin 和环境变量注入的口令，原型仅监听回环地址。登录、退出和原帧数组使用响应头 `X-Request-Trace-Id`、`X-Server-Time`，其余业务响应还包含 `requestTraceId` 和 `serverTime`。会话失效后重新登录。查询不会发出设备指令。

| 请求 | 说明 |
| --- | --- |
| POST /session | JSON 正文传 account 和 password。成功返回 204，后续请求携带会话 Cookie |
| DELETE /session | 注销当前登录会话，返回 204 |
| GET /station | name 和 profileRevision 取已提交档案快照，初始名称为站号。timeZone 为 Asia/Shanghai。modules 限定模块，brokerState 反映订阅。pausedBuses 包含尚未关闭存储缺口的线路，lines 按线路返回任务状态、进度时间、退出原因及存储状态 |
| GET /devices | 可传 module（smoke 或 current）、keyword（编号或名称的字面子串）、cursor、limit。按设备内部 ID 升序，附区块时效摘要 |
| GET /devices/{id}/latest | 每块独立的时效、通信记录和 reading。可传 loopNo=1～6 筛选 C72，C00 保留设备级两字 |
| GET /devices/{id}/history | 必传 block。可传 from、to、metric、loopNo、cursor、limit，报表首页可加 report=1。例如 `/api/v1/devices/{极早期设备ID}/history?block=S14&metric=temperature&report=1` |
| GET /devices/{id}/frames | 原阶段 01 无参历史数组迁至此处，最近 50 批原帧，rawFrame 为 Base64 |

- 设备列表、历史均返回 `items` 和 `nextCursor`，默认每页 20，允许 1～100。下一页原样带回筛选条件及 cursor。末页游标为 null，换条件或服务重启后重取首页。历史按 receivedAt、blockSeq、sampleId 降序，时间窗使用 UTC 毫秒 [from,to)，省略时默认下界 0、上界 Long.MAX_VALUE。按整批分页。
- 历史首页传 `report=1` 时，在同一读事务内返回整批总数 `totalBatches` 和可重读首页的 `firstCursor`。返回首页、区间统计和完整导出都保留原查询条件，去掉 report，以 firstCursor 作为 cursor 开始，随后按 nextCursor 续页。统计与导出须核对批次总数，游标只固定已提交序号上界，不延长数据保留期。普通实时趋势请求不计总数。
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
