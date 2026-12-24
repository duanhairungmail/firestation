# 第三方取数与接口测试

第三方平台通过 HTTP 访问站端。极早期采用麒麟 V1.1 正文，剩余电流沿用项目扩展。总计 22 条独立路径，W05 有两种查询，共 23 项功能。设备复位、参数设置四条路径当前只测试拒绝行为。感温电缆不在本轮范围。

[完整映射与原编号](../../../firestation_Base/原系统130条接口与新版接口逐项映射表.md#external) · [协议原件](../../../firestation_Base/三方对接接口协议/极早期接口设计说明书_V1.1（kylin）.doc) · [控制器](../src/main/java/cn/firestation/query/PartnerController.java) · [自动化用例](../tests/partner.py)

## 从登录到获取数据

1. 在隔离环境打开项目根目录的“告警控制联调.cmd”。使用窗口显示的地址和临时管理员口令。协议默认端口为 8088，项目使用当前站端端口。本地站只监听回环地址，未对外联网开放。
2. 向 `POST /sys/login` 发送表单字段 `userName`、`password`。普通版使用明文表单，勿将凭据拼入 URL。取响应顶层的 `token`。其他请求使用 HTTP 请求头 `token: <令牌>`。站内 Cookie 不能代替令牌。令牌按本地配置默认 20 分钟过期，重启失效。
3. 用同一个令牌先查 `GET /device/deviceinfo/list`，从 `Data` 数组取设备 `id`。再查 `GET /api/getIndexDeviceSummaryList`。换令牌后重新查清单。汇总无参数，返回文本型 `comStatus`、`alarmType` 和 `smokeline`。
4. 获取设备最近一次采集值时使用 W04。仅在明确需要主动读取模拟设备时调用 W11。W04 不触发读写，W11 按设备串行读取七组参数，失败时不返回部分读取结果。读参成功后 W04 可带最近完整参数，站内写入尝试或采集计划重建会让缓存失效。
5. 历史、告警、外设查询按下表选择。GET 用查询参数，POST 用 URL 编码表单。所有路径按原大小写和拼写调用，均不附加站内前缀。

| 编号 | 方法与路径 | 请求及返回 |
|---|---|---|
| W01 | `POST /sys/login` | 两模块共享。凭据及令牌见上文 |
| W02 | `GET /device/deviceinfo/list` | 可选 deviceName、comAddress、pageSize、page。仅列本站启用的极早期设备 |
| W03 | `GET /api/getIndexDeviceSummaryList` | 首次须先 W02。截图中的 /index 同名入口未开放 |
| W04 | `GET /index/getDeviceLastData` | deviceId。读取 currentData，温度正负位 tempsign 单列，温度幅值、湿度、电压为原始百分位文本 |
| W05 | `GET /index/getDeviceHistoryDataByIdList` | 烟雾传 deviceId、paramName=smokeline、beginDate、endDate，返回按时间升序的 dt 和 paramValue 文本数组。电表传 deviceType=ac 或 dc，返回分页结果。两组参数不可混传 |
| W06 | `GET /index/getDeviceAlarmList` | 无参数。返回未确认告警，编码 modbus_smoke_1 至 modbus_smoke_5，已恢复且未确认的事件仍在清单 |
| W07 | `GET /index/getAlramHistoryList` | id 必填，时间和分页可选。alarmConfirm 为文本 0 或 1，reset_time 为确认时间。alarmData 取模拟告警发生时的烟雾原值 |
| W08 | `GET /index/getIOLastStatusData` | 两模块共享。ioStatus 是通信状态，ioStatus_0 至 ioStatus_3 为四路线圈读回，均为整数。无样本时线圈值为空 |
| W09 | `POST /index/resetAlarm` | id、address、deviceType=smoke、deviceProtocal=modbus、reset=1、resetPwd。设备复位关闭 |
| W10 | `POST /index/writeDeviceData` | id、address、deviceType=smoke、deviceProtocal=modbus 和设置项。设备写入关闭 |
| W11 | `POST /index/readDeviceData` | deviceId、startTime、deviceType=smoke。startTime 按正文校验格式，本次读参使用当前请求发起的模拟响应 |
| W12 | `GET /index/getMeterLastData` | ac、dc 分列。启动后无电表数据返回空对象，未绑定的表不返回 |
| W13 | `GET /index/getMeterAlramHistoryList` | deviceType=ac 或 dc，支持时间、排序及分页。保留 Alram 拼写 |
| W14 | `POST /index/resetMeterAlarm` | deviceType=ac 或 dc。仅确认所选表的未确认历史，重复确认保留原时间，成功返回 success=true、type=0。持续低压仍按实时状态显示 |
| C01 | `GET /current/device/list` | 剩余电流装置分页，loopNos 为装置下六个回路号 |
| C02 | `GET /current/getIndexDeviceSummaryList` | 装置通信状态及各回路启用标记 |
| C03 | `GET /current/getDeviceLastData` | deviceId，可选 loopNo。未筛选时返回 48 个回路点和两个装置状态字 |
| C04 | `GET /current/getDeviceHistoryDataByIdList` | deviceId、beginDate、endDate、paramName。回路指标需要 loopNo，装置状态字禁止带回路。保留原字和对照值 |
| C05 | `GET /current/getDeviceAlarmList` | 当前未确认的回路越限和装置故障。loopNo=0 表示装置级 |
| C06 | `GET /current/getAlarmHistoryList` | id 必填，时间和分页可选。此处用 Alarm |
| C07 | `POST /current/resetAlarm` | 同 W09 的目标参数，deviceType=current。设备复位关闭 |
| C08 | `POST /current/writeDeviceData` | 同 W10 的目标参数，deviceType=current。设备写入关闭 |

## 正文未明确的实现约定

- 分页统一用 `code`、`totalCount`、`Data`，默认 page=1、pageSize=20，本地每页最多 100 条。W05 电表分支和 W13 可选 sort=dataTime、dir=asc 或 desc，默认倒序。未使用截图中的 `/index/getDeviceReportCurrentMeter`。
- 时间为 UTC+8，格式 `yyyy-MM-dd HH:mm:ss`，含结束秒。测量历史内部使用快照游标分批读取，单次超过 100000 条明确报错。无分页告警使用相同上限。
- 安全检测版通过环境变量 FIRE_PARTNER_KEY 和 FIRE_PARTNER_IV 配置 32 字节密钥、16 字节初始向量。两个登录字段分别以 UTF-8 编码，使用 AES-256-CBC、PKCS5Padding 填充和 Base64，表单必须正确转义。配置后拒绝明文。仅用临时测试向量验证，未在代码中保存文档的密钥、口令或令牌。
- HTTP 400 表示参数错误，401 表示令牌或凭据无效，403 表示模块、绑定或写入未开放，404 表示设备不存在或归属不符，409 表示尚未取得清单或模拟通道未就绪，422 表示数据量过大，429 表示会话已满，503 表示数据源不可用。错误响应含 code=1、success=false、type=2 和 message。
- W09、W10、C07、C08 沿用第三阶段验收范围。对合法模拟目标返回 403，不发设备写命令、不确认告警。W14 属于数据库历史确认。W11、设备告警依赖模拟操作模块，电表和干接点依赖模拟外设及绑定。其余站点未开启对应模块时无法获得这些数据。
- 未建档的设备子型号、创建时间和更新时间，以及缺少采集来源的设置、管道、出厂信息等字段保持 null。剩余电流扩展未形成独立的第三方正式协议。真实设备、真实第三方客户端、麒麟和 openGauss 仍待联调。

## 复测

在 backend 目录使用 Java 21 和现有 Maven 缓存执行 [构建步骤](../README.md#在本机复现)。按[模拟器说明](../simulator/README.md)准备临时 MySQL、隔离 EMQX 和 Python 依赖后运行以下命令。

```powershell
$env:PYTHONPATH = "$PWD\target\py03"
python -B -X utf8 tests/partner.py
```

2026-12-22 本机模拟覆盖双模块、单极早期、单剩余电流。用例逐条检查 22 个入口，含 W05 两种查询、101 批跨页和时间边界、令牌隔离与过期、读参、未确认告警、外设停用、按表确认、重启后无电表新样本、四个写入口拒绝和模拟下行记录。安全检测版的加密凭据另由 PartnerSessionTest 验证。完整回归入口 `tests/simulation.py` 已包含 partner 组。

## 独立第三方客户端模拟

`tools/partner_client.py` 是一个不启动站端、不连接数据库和 MQTT 的外部客户端。它只使用本协议的 `/sys/login`、`token` 请求头、GET 查询参数和 POST 表单，适合在真实第三方平台尚未接入时对已经运行的联调站做手工验证。

在项目根目录双击 `第三方平台客户端模拟.cmd`，或在 `backend` 目录执行：

```powershell
python -X utf8 tools/partner_client.py --base-url http://127.0.0.1:18080 --password $env:FIRE_ADMIN_PASSWORD
python -X utf8 tools/partner_client.py --scenario smoke --device-id S-A --password $env:FIRE_ADMIN_PASSWORD
python -X utf8 tools/partner_client.py --scenario current --device-id C-A --loop-no 1 --password $env:FIRE_ADMIN_PASSWORD
python -X utf8 tools/partner_client.py --scenario watch --rounds 0 --interval 2 --password $env:FIRE_ADMIN_PASSWORD
python -X utf8 tools/partner_client.py --clipboard
```

未显式传 `--base-url` 时，脚本会优先读取联调入口发布的 `backend/target/operations.port`，否则使用 `http://127.0.0.1:18080`。`all` 会依次查询两个模块。模块未启用时默认显示跳过并继续，增加 `--strict` 后会以非零状态退出。`watch` 只读轮询摘要和最新值，`--rounds 0` 表示持续运行。设置 `FIRE_PARTNER_KEY` 和 `FIRE_PARTNER_IV` 时，脚本会使用 AES-256-CBC 加密登录字段，需要 Python 环境已安装 `cryptography`。

Windows 下复制联调窗口中的临时口令后，使用 `--clipboard` 可直接从系统剪贴板读取，不需要在隐藏口令提示符中粘贴。`--password`、`FIRE_ADMIN_PASSWORD` 和 `--clipboard` 三种方式只能选一种。

从项目根目录双击 `.cmd` 后，窗口会在客户端结束时停留并显示退出码。若在已有 PowerShell 窗口中执行 Python 命令，则不会额外暂停。
