# 消防监测站后端 · 第二阶段 04

这里是单站只读原型。Java 21 进程从固定的站点配置生成读计划，使用独立 MQTT 服务和 MySQL 模拟库。登录、查询和退出都不会触发设备操作。

- [阶段 04 调度与解析验收](../../firestation_Base/后端验收与测试/04-总线调度与报文解析机制-验收与测试报告.md)
- [阶段 03 独立网关、EMQX、双线接线及复现步骤](simulator/README.md)
- [知识库验收与测试索引](../../firestation_Base/后端验收与测试/README.md)
- [环境和依赖](docs/dependencies.md)
- [阶段 01 原始验证记录](docs/verification.md)
- [阶段 02 数据模型、D01～D07 实测和麒麟待验清单](docs/database-02.md)
- [MySQL 结构](db/mysql/02.sql)、[openGauss 结构](db/opengauss/02.sql) 和 [公共模拟台账](db/02-seed.sql)

## 在本机复现

在 backend 目录打开 PowerShell。以下命令使用本机 IntelliJ 附带的工具，环境变量只影响当前终端。首次在其他机器构建时可使用任意本地 Java 21 JDK 和 Maven 3.9.9，去掉离线参数并允许 Maven 解析依赖。

```powershell
$idea = 'E:\IntelliJ IDEA 2024.3.6'
$env:JAVA_HOME = Join-Path $idea 'jbr'
$maven = Join-Path $idea 'plugins\maven\lib\maven3\bin\mvn.cmd'
& $maven "-Dmaven.repo.local=$PWD/target/m2" -o verify
python tests/d02.py
python tests/p01.py
```

回归需要 PATH 上的 python、mysql 和 mysqld。本次使用 Python 3.14.7 标准库。脚本启动临时 MySQL、测试 MQTT 对端及打包后的 Java 进程，选择本机临时端口和随机测试口令，完成后停止进程、释放临时库。不会使用原站的配置、常驻 MySQL 或 EMQX。测试日志在 target 下。d02.py 包含预期的请求号冲突 ERROR 日志，以最终断言和进程退出码判断结果。运行时请保留 Python 断言。

本机为避免改动用户级 Maven 仓库，将本次可离线复用的缓存放在 target/m2。清理 target 会删除此缓存。有网络时也可在常规 Maven 环境直接执行 `mvn verify`。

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

### 站内接口

| 请求 | 说明 |
| --- | --- |
| POST /api/v1/session | JSON 正文使用 account 和 password。成功返回 204，后续请求携带会话 Cookie |
| GET /api/v1/station | modules 是菜单可见范围。plans 是核准的设备、区块和回路。brokerState 为 OFFLINE 或 SUBSCRIBED，pausedBuses 标记存储异常线路 |
| GET /api/v1/devices/S-A/history | 按设备查最近 50 批原始响应。rawFrame 为 Base64。设备不在本站范围内返回 404，存储不可用返回 503 |
| DELETE /api/v1/session | 当前会话失效，返回 204 |

区块 freshSampleId 仅在本会话收到、通过帧校验且成功提交、未过期时存在。历史帧不用于恢复设备正常状态。该字段不表达业务量程、告警结论或设备健康。页面接入和正式分页契约留给后续工作包。

## 代码边界

| 位置 | 职责 |
| --- | --- |
| FirestationApplication | 启动、限定单个站点 profile、装配配置和台账 |
| station | 校验模式、模拟库、物理线路、主题、从站、设备标识、计时与模块，编译不可变计划 |
| smoke、current | 绑定各自点表版本、回路和只读区块，不持有网络或数据库连接 |
| acquisition | PollCoordinator 为每条物理线创建一个 BusWorker。RequestSlot 串行裁决，MqttTransport 核对会话与精确主题，FrameValidator 校验并生成 UINT16 字数组 |
| storage | MyBatis 负责台账核验、区块批次与测点、最新指针事务、异常事件及快照分页。失败时暂停受影响线路，探测恢复后重新轮询 |
| query | 管理员会话、本站菜单范围、状态和历史。只读接口没有向调度器下发命令的路径 |
| simulator | 独立 Python 网关、真实 EMQX 启动器、场景表、双线配置和离线核对，不进入 JAR |
| tests | 保留阶段 01、02 的固定帧和简化 MQTT 对端回归 |

## 阶段 04 调度与归属

- 启动时从已启用模块的 ReadPlan 生成 PollPlan，按从站和模块区块顺序执行。每条线仅保留一轮到期机会。超时或发送结果未知时，本轮跳过同设备后续区块。确定的异常码仅结束当前块。
- 发布前登记 RequestContext。接收器以入口单调时间判定，达到截止点即超时。槽在提交期间保持占用。异常、噪声、重复和过期帧不更新有效时间，原有成功样本按原接收时间自然过期。断线或存储暂停会使查询失去当前有效证明。
- 默认模拟台架约定旧帧在 G 内消失。同站同功能码的不同长度请求之间也保留 G，因为异常帧不带数量。开启 `--simulation.bounded-residual=false` 后，已发送特征在进程内持续受阻，重连不会解除。只有独立的 B06 测试通道可提供整线清空证明，应用没有人工放行或任意地址读取接口。
- 仅在隔离试验打开 `--logging.level.cn.firestation.acquisition=DEBUG`。BUS_BEGIN、BUS_END 用 request 关联，BUS_ROUND 记录轮耗时、延迟及合并数。utc 为 UTC 毫秒，start、deadline、received、end、wait、duration 和 delay 为单调纳秒。复现见[模拟器说明](simulator/README.md)。

无法从响应中检测突破残留约定的同形旧包。现场接入前仍需确认通道残留上界、清空机制及 CRC 格式。业务倍率、实机对照和页面联调留给后续阶段。
