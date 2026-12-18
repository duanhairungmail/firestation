# firestation_kylin

极早期火灾预警与剩余电流监测系统。单站部署，Windows 10 使用 MySQL，银河麒麟桌面 V10 SP1 2503 x86_64 使用 openGauss。每个平台可选择极早期、剩余电流或同时启用。

当前为第四阶段基础工程。已提供启动诊断、安装清单核对和空站页面。尚未实现账号权限、安装器、设备接入、采集、告警和联动，请仅用于本机开发验证。

## 构建与验证

使用 JDK 21、Maven 3.9.4、Node.js 24 和 npm 12。在仓库根目录使用 PowerShell 7.4 或以上运行以下命令。首次构建需下载依赖，每条命令成功后再继续。

```powershell
Set-Location frontend
npm.cmd ci
npm.cmd test
npm.cmd run build
Set-Location ../backend
mvn -Pwindows package
mvn -Pkylin package
Set-Location ..
./scripts/verify-packages.ps1
```

每次只选一个平台。后端打包时复制已有 frontend/dist，修改页面后需重新构建前端。检查脚本核对两个 JAR 的平台资源、驱动、入口类字节码和静态页面。数据库脚本和部署示例位于 database 与 deploy 下，按平台单独取用。

## 本机启动

```powershell
java -jar backend/target/windows/firestation-windows.jar
```

默认监听 http://127.0.0.1:8088 。前端开发可在 frontend 下使用 `npm.cmd run dev`，Vite 将 /api 转发至本机后端。页面刷新重新获取最近一次启动检查的结果，修正安装配置后需重启后端。

- `GET /api/v1/station` 返回平台、启动状态、说明和已核对的模块。
- `GET /api/v1/modules/{module}` 返回本站已启用模块的状态，未开放时返回 404。

默认读取进程工作目录的 station.properties，也可用参数 `--station.manifest=安装清单路径` 指定。deploy 下的示例仅演示双模块，modules 允许 smoke、current 或 smoke,current。缺少清单时为 CONFIG_INVALID，合法清单缺少数据库时为 DATABASE_UNAVAILABLE。均不开通业务入口。

## 数据库边界

应用不自动执行 SQL。两套 001_schema.sql 只供已确认的空测试库评审。建站需要写入 id 为 1 的 station、对应 station_module 非空集合和 station_runtime 初值。当前版本只读核对结构版本 1、站点和模块，不递增运行批次。核对通过后显示 UNCONFIGURED。

经授权使用独立测试库时，通过进程环境提供 STATION_JDBC_URL、STATION_JDBC_USERNAME、STATION_JDBC_PASSWORD。不要将凭据写入仓库。连接配置不完整或驱动前缀错误时启动失败。

| 平台 | 驱动构件 | URL 形式 |
|---|---|---|
| Windows | com.mysql:mysql-connector-j | jdbc:mysql://主机:端口/库名 |
| 麒麟 | org.opengauss:opengauss-jdbc:6.0.0-b041 | jdbc:postgresql://主机:端口/库名 |

该版本 openGauss 构件内驱动类为 org.postgresql.Driver。该名称不能证明 PostgreSQL 可替代目标库。真实连接、事务、建站持久化、目标系统服务和监听端口需要单独验收。

## 第三方接入兼容要求

Windows 和银河麒麟均按《极早期预警系统平台接口设计说明书_Windows.doc》保留 10 个 HTTP 路径，另设 8 个剩余电流路径。现阶段为本机开发版，尚未通过第三方程序验收。

对外保留原始路径、请求方法、认证、字段拼写、类型和分页。本站界面的 /api/v1 独立演进。麒麟同样保留 /index/getIndexDeviceSummaryList，数据库隔离要求不变。仅剩余电流站也保留全部接口并允许登录。

站点模块核对成功后，通过进程环境变量 LEGACY_USERNAME 和 LEGACY_PASSWORD 配置单个第三方专用账号。无默认凭据，缺少配置时登录返回 503。POST /sys/login 接收 userName、password 表单参数，后续请求使用 token 请求头。令牌保存在内存中，重启失效，LEGACY_TOKEN_TTL 默认 PT8H，最多同时保存 256 个有效令牌。请勿把凭据写入 URL、源码或日志。该账号只用于本机接口联调，尚无现场权限管理。

| 功能 | 极早期 | 剩余电流 |
|---|---|---|
| 设备列表 GET | /device/deviceinfo/list | /current/device/list |
| 汇总 GET | /index/getIndexDeviceSummaryList | /current/getIndexDeviceSummaryList |
| 即时数据 GET | /index/getDeviceLastData | /current/getDeviceLastData |
| 历史数据 GET | /index/getDeviceHistoryDataByIdList | /current/getDeviceHistoryDataByIdList |
| 未确认告警 GET | /index/getDeviceAlarmList | /current/getDeviceAlarmList |
| 历史告警 GET | /index/getAlramHistoryList | /current/getAlarmHistoryList |
| 复位 POST | /index/resetAlarm | /current/resetAlarm |
| 设置 POST | /index/writeDeviceData | /current/writeDeviceData |

共用 GET /index/getIOLastStatusData。缺少有效令牌返回 401，已登录访问停用模块的专属业务返回 404。列表及告警历史使用 page、pageSize，默认 1、20，返回 code、totalCount、Data。读数使用 deviceId，历史告警使用 id。时间格式暂定 yyyy-MM-dd HH:mm:ss，起止时间包含边界。剩余电流可传 loopNo（1–6），读数省略时查询装置级测点，历史告警省略时查询该装置全部事件。

生产数据源当前仅实现空站，列表为空，无最新读数返回 404，无干接点状态返回 503。测试样本不进入生产包。复位和设置当前统一返回 HTTP 503、success=false、type=2，不发送命令。方案 B 的复位确认规则已单独测试，只有目标设备明确回复本次复位成功后才允许确认历史告警，尚未接入调度与持久化。

接口清单和验收要点见项目知识库 `接口文件/legacy-api.md`。
