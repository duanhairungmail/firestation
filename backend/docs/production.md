# 正式站端安装与实机切换

正式站和联调站共用一个 Java 21 程序，各用独立的配置、数据库和 MQTT 身份。先把现场台账建在空库中，再按设备逐步启用只读轮询。运行账号、历史、平面图、站点设置随站库保留。切换时不要改模拟库的 simulation 字段，也不要导入联调样本、账号或设备地址。

**使用范围**　本阶段用于核实设备通信和读数。正式站没有启用设备写入、复位、消音、模拟告警判定、电表或干接点。请保留现场原有消防报警和联动保护。未完成逐型号实测前，不能用本站替代在役消防系统。

## 1. 准备本站文件

先按[后端构建说明](../README.md#在本机复现)生成 JAR。下面用 N001 双模块举例。站号须以大写字母开头，最多 8 个大写字母或数字。安装模式 S 只接极早期，C 只接剩余电流，SC 同时支持两种。请用实际站号和安装模式替换示例。

### Windows 独立常驻站

适合本机单用户值守。站端与独立 MySQL 在该用户登录后运行，锁屏不影响运行。注销会结束用户进程。无人登录也必须持续运行的场所需另行部署系统服务。已安装常驻站可直接进入第 2 节。

首次安装需要 Python 3.13 及以上、Java 21、已构建的 JAR，以及 PATH 上同一目录中的 MySQL 8.0 服务端和客户端。本机验证使用 Python 3.14、MySQL 8.0.42。在项目根目录执行，按实际位置修改 JDK 路径。

```powershell
python.exe -B -X utf8 backend/tools/windows_station.py install N001 SC --java-home 'E:\IntelliJ IDEA 2024.3.6\jbr'
.\正式站端.cmd
.\backend\tools\station_autostart.ps1
```

安装器只在新目录生成数据，拒绝覆盖已有安装或使用已占用端口。首次初始化仅开独立共享内存通道，在开启 TCP 前设置随机口令，按表授权并核对空库。运行账号 `station_prod_n001` 不负责建表或停库。独立实例只监听 `127.0.0.1:23306`，HTTP 默认监听 `127.0.0.1:18080`。可在安装时用 `--port`、`--http-port` 指定其他端口。自定义 HTTP 端口时，客户端设置同值的 `FIRE_HTTP_PORT`。原有 MySQL80 保持独立。

常驻目录为 `%LOCALAPPDATA%\Firestation\production`。管理程序和 JAR 都是安装时的独立副本，清理或重建项目不会更换运行版本。

| 文件或目录 | 用途 |
| --- | --- |
| `instance.json`、`station.properties` | 前者记录安装身份、可执行文件路径和托管端口。后者设置 MQTT 端口、计时、型号与采集状态。托管的数据库端口以安装值为准 |
| `data\`、`install.sql` | 持久化站库与安装用建表脚本。不要在已有库上重放脚本 |
| `credentials.dpapi` | Windows 当前用户加密保管的数据库、站端管理员和 MQTT 口令。请保护该 Windows 账户，避免多人共用 |
| `supervisor.log`、`mysql.log`、`java.log`、`logs\` | 查看后台启停、数据库、Java 启动与站端运行情况 |

**日常操作**　打开[正式站管理.cmd](../../正式站管理.cmd)，按 1 查看状态，2 启动，3 重启，4 停止，5 仅在本机终端显示 admin 口令。停站后可按 6 修改 admin 口令，按 7 设置本站连接 Broker 的口令，随后按 2 启动。停止时先关闭站端，再正常关闭专用数据库。后台管理进程在运行期间会尝试恢复退出的 Java 或 MySQL 进程。配置校验失败时检查日志，修复后手动启动。不要重复安装。

**登录启动**　注册脚本将 `Firestation-Production.lnk` 写入当前用户启动目录。可按 Win+R 输入 `shell:startup` 查看，将该快捷方式移出启动目录即可取消登录自启。手动停止只影响本次运行。重新启动同一站点会复用管理进程。

**MQTT**　内置服务默认关闭，升级不会自动开放端口。直连 ZLAN 在「站点信息」配置共用账号，见下文。旧安装使用外部 Broker 时仍连接本机 1883，预留账号 `station_n001`。管理菜单 7 只修改外部 Broker 的站端口令。空站没有线路时不会订阅，采集 MQTT 显示离线属预期。

**备份和更新**　停站后确认 `mysql.log` 记录正常关库，完整备份常驻目录，并按现场要求另做可恢复的数据库备份。加密凭据依赖原 Windows 用户环境，跨机恢复需另行配置凭据。升级前核对结构兼容性，保留旧版 `station.jar`，将通过验证的构建包复制为常驻目录的 `station.jar`，启动后核对站号、模式和历史记录。不要删除 `data` 或用临时库替换。

### 手动部署到指定数据库

自行管理 MySQL 或在麒麟使用 openGauss 时，按本节手工建库。Windows 独立常驻站已完成以下步骤。在项目根目录运行一次生成器。最后一个参数必须是新目录，命令不会连接数据库。

```powershell
python -B -X utf8 backend/tools/prepare_station.py mysql N001 SC backend/production
```

麒麟使用 `python3 backend/tools/prepare_station.py opengauss N001 SC backend/production`。生成的 `install.sql` 和 `station.properties` 放在本机，目录已排除出 Git。修改已有站点时保留原站库和配置，切换采集状态无需重新生成。

1. 数据库管理员在本机预建独立空库 `firestation_prod_n001` 和独立运行账号。MySQL 使用 `'station_prod_n001'@'localhost'`，openGauss 使用 `station_prod_n001` 并允许连接本站库、使用 public 模式。账号口令由部署环境保管。不要把运行账号设为库所有者。
2. 以建表账号打开目标库，核对站号、库名和账号后，执行生成的 `install.sql` 一次。MySQL 客户端使用 UTF-8、遇错停止，可在交互终端运行 `SOURCE E:/A_Project/firestation/backend/production/install.sql`。openGauss 使用 `gsql -d firestation_prod_n001 -v ON_ERROR_STOP=1 -f backend/production/install.sql`。脚本包含逐表授权，未装模拟操作表。若安装中断，先核对残留结构，避免在半成品库上重复执行。
3. 检查 `SELECT station_id,mode,simulation,schema_version FROM station` 仅有一行，示例值为 N001、SC、0、2。初次安装 gateway、bus、device、sample_batch 均为空。
4. 在 `station.properties` 核对本机数据库和 MQTT 端口，二者均连接 127.0.0.1。轮询周期、超时、隔离时间、样本有效期均以毫秒为单位。模板值用于初建档案，逐线核对后再采集。线路保存后以库内计时为准。
5. 为站端进程注入 `FIRE_DB_USER`、`FIRE_DB_PASSWORD`、`FIRE_ADMIN_PASSWORD`、`FIRE_MQTT_USER`、`FIRE_MQTT_PASSWORD`。管理员登录名为 admin，个人账号从用户管理新建。不要在命令行、仓库或站点资料中保存口令。HTTP 仅监听 127.0.0.1，默认端口 18080。改端口时为站端与客户端设置相同的 `FIRE_HTTP_PORT`。

## 2. 建档停采

保留 `production.acquisition=commissioning`。Windows 常驻站启动后直接打开 [程序入口.cmd](../../程序入口.cmd)，也可访问 `http://127.0.0.1:18080/`。手动部署的 Windows 站点需将 JAVA_HOME 指向 JDK 21，运行根目录的 [正式站端.cmd](../../正式站端.cmd) 并保持窗口运行。每站只运行一个实例。

麒麟以 `backend/production` 为工作目录，使用本机已验证的 openGauss 驱动目录替换示例路径。

```sh
java -Dloader.path=/opt/firestation/drivers -cp ../target/firestation-0.1.0.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  --spring.profiles.active=production --spring.config.location=classpath:/ \
  --spring.config.import=file:./station.properties
```

页面右上角应显示「正式站 · 建档停采」。空站尚无线可订阅。管理员登录后在「系统管理」按以下顺序建档。

| 入口 | 现场核对内容 |
| --- | --- |
| 网关管理 | 对照网关配置逐个登记串口的逻辑标识。每个串口一组独立主题，标识区分大小写，禁用 sim- 和 sim_ 前缀。 |
| 通信线路 | 绑定网关、串口号、响应超时与隔离时间。一个逻辑网关只绑定一条线路，串口号只用于核对物理接线。 |
| 设备管理 | 在对应模块填写设备编号、线路、1～247 从站地址和铭牌型号。把固件版本和点表依据记入备注。新增默认停用，先仅启用一台待核设备。 |
| 六回路管理 | 每台剩余电流设备只有一个从站，六路共用读块。逐路记录现场位置，回路显示开关不改变整块读取。 |

### 站端内置 MQTT 服务与 ZLAN

1. 用管理员身份打开「系统管理 → 站点信息 → 配置 MQTT」。在建档停采时选择网关能访问的站端私网 IPv4。127.0.0.1 只用于同机测试。端口沿用 `station.broker-port`，默认 1883。服务只监听选定地址，不改变 HTTP 监听或防火墙规则。使用隔离设备网，按现场要求仅允许指定网关访问该 TCP 端口。MQTT 通道为明文。
2. 设置共用用户名（1～64 位，首尾无空白）和密码（1～128 个字符，无复杂度规则，保留空格），点击「保存并启用」。密码保存后不回显，再次编辑留空沿用原密码。改密会断开已有连接，需同步更新所有网关。关闭服务会清除内置账号并恢复外部 Broker 模式。
3. 登记网关并绑定线路。在「站点信息」逐行核对主题。例如网关标识为 `East_01`，ZLAN 订阅 `firetopic/East_01/down`，发布 `firetopic/East_01/up`。填选定的站端 IP、端口和同一组账号，每台网关使用独立客户端 ID，避开站端的 `firestation-站号`。使用 MQTT 3.1.1、清洁会话、QoS 0、无遗嘱、无保留、二进制透传，开启断线重连。
4. 「监听中」表示站端服务已启动。表格「已订阅」表示网关已订阅对应下行主题，只有此时才接收该线路上行。一条下行只接一台网关。监测页「MQTT 已订阅」表示站端已订阅上行。设备是否响应还要在「网关管理 → 核对上行」和只读采集的原帧中确认。改动线路会重新建立订阅。

内置服务仅用于本站已绑定线路，不提供通配符、离线积压或通用消息服务。共用凭据的网关可以申请其他空闲线路，须妥善控制设备网访问和密码分发。安装目录的 `mqtt-站号.vault` 保管配置，备份时一并保留，无需修改站库。Windows 使用当前用户 DPAPI。手动部署请固定工作目录，非 Windows 需为进程长期提供独立的 `FIRE_MQTT_STORAGE_KEY`（32 个随机字节的 Base64），密钥与备份分开保管。原安装环境变量仍用于外部模式。配置不可解密时禁止覆盖或自动切换至外部服务，先恢复原密钥或 Windows 用户及配置文件。

### 核对 MQTT 方向与载荷

使用外部 Broker 时，站端以 `firestation-站号` 连接本机 Broker，使用 MQTT 3.1.1、QoS 0、清洁会话。网关连接这台 Broker 的现场网络地址，每个连接使用独立客户端 ID。限制站端账号仅能订阅本站上行、发布本站下行，网关账号权限相反。禁止匿名访问、保留报文、离线积压重发和模拟账号访问现场主题。当前站端至 Broker 为本机 TCP，远端网关链路的隔离和加密应在现场另行核实。

| 流向 | 主题 | 内容 |
| --- | --- | --- |
| 网关发布、站端订阅 | `firetopic/{标识}/up` | 一条消息一帧完整二进制 Modbus RTU 响应，保留 CRC |
| 站端发布、网关订阅 | `firetopic/{标识}/down` | 8 字节二进制 RTU 读取请求，CRC 低字节在前 |

在网关上核对串口波特率、校验、停止位、透传和分帧参数。JSON、十六进制文本、Modbus TCP、去 CRC、分包或粘包不适用。不要把申弘、南瑞怡和站端转发协议套用到 V1.5 直连设备。

选中网关，点「核对上行」。管理员可看到最近一条消息的时间、长度、检查结果和该主题消息计数。结果来自当前采集计划在内存中的观察记录，重启或重建计划后清空。建档时不会主动发包，也不会把被动收到的帧作为测量入库。设备只有被询问才回应时，停采期间没有消息是正常现象。MQTT 已订阅只说明 Broker 接受订阅。

## 3. 逐台切换只读采集

先确认同一物理总线只有一个主站，避免旧轮询和新站端同时发包。结合隔离台架证据、网关缓存设置、断线重连和延迟测试，核实旧响应可能滞留的时间上界。无法确认时保持建档模式。每条启用线路的隔离时间须覆盖该上界，样本有效期应覆盖最慢一轮实际用时。

| 模块 | 适用点表 | 功能码 | 起点 × 字数（十进制） |
| --- | --- | --- | --- |
| 极早期直连 | SMOKE-V15-R1 | 04 | S01 为 1 × 1，S14 为 14 × 4 |
| 六回路剩余电流 | CURRENT-RAW-R1 | 03 | C72 为 72 × 65，C00 为 0 × 6 |

停站，编辑原 `station.properties`，完成以下修改后重启。首次建议只核实一台设备。

- 将 `production.residual-limit-ms` 改为实测并留足余量的正整数。每条启用线路的 guardMs 不得小于该值。
- 在 `production.smoke-models` 和 `production.current-models` 分别列出已核准使用上述点表的实际型号，多个型号用英文逗号分隔，大小写与设备档案一致。只填写已启用的类型。型号清单是人工确认记录，程序不自动识别硬件或固件。
- 将 `production.acquisition` 改为 `read-only`。没有启用设备、型号不在清单、隔离不足、站库标记错误或混入模拟操作开关时，启动会失败。请核对控制台和工作目录下的 logs。

页面显示「正式站 · 采集只读」。采集期间锁定网关、线路和设备通信计划。核对每个区块的采集时间、请求号、批次、从站和原帧。用同一事务的串口记录、MQTT 报文、站端原帧和屏显逐项比对。剩余电流保留原始字，倍率、工程单位和状态位待核。记录断线时的最后有效值和恢复后的新批次。只有现场核对完成的型号才逐步扩大接入。

**回退**　发现错址、异常响应或读数不符时，停止正式站端，改回 `commissioning` 后重启。确认停止下行，按现场流程恢复原主站。保留站库、配置、原始帧和日志。历史样本不会因重启自动恢复在线。新增或改线也按此流程先停采，再建档。严禁在现场 Broker 上运行模拟网关。

## 4. 软件验证

Windows 设置 JAVA_HOME 指向 Java 21，在 backend 目录执行 `python.exe -B -X utf8 tests/windows_service.py`。测试使用临时用户目录、随机端口和独立实例，覆盖冲突保护、重复安装、加密口令更新、单实例、登录、数据库进程退出恢复、同库重启及正常停库。测试不注册登录启动项。

在 backend 目录、Java 21 和已构建 JAR 环境下执行 `python -B -X utf8 tests/production.py`，需要 MySQL 工具、Node、前端依赖及 Chrome。测试使用临时 MySQL、随机本机端口和固定 RTU 响应，核对正式身份、空站建档、错误配置、上行诊断、四种只读请求、历史保留和回退。测试不会连接现场设备。openGauss 脚本生成检查与实际麒麟部署验收分开记录。
