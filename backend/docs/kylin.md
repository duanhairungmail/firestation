# 银河麒麟桌面与 openGauss 验证记录

## 2026-12-24 Electron 桌面端

**K-S、K-C、K-SC 均通过。** 在银河麒麟桌面 V10 SP1 2503 x86_64 上，以普通用户运行项目锁定的 Electron 40.10.2 Linux x64。直接启动 [frontend](../../frontend/package.json) 指定的 [main.cjs](../../frontend/electron/main.cjs)，由主进程按 `FIRE_HTTP_PORT` 加载本站 JAR 首页。自动化只连接已加载该地址的窗口，核对 Electron 版本、窗口可见与最大化状态，以及页面中未暴露 `require` 和 `process`。未关闭沙箱。

[运行结果和 SHA-256](../../../firestation_Base/后端验收与测试/麒麟-Electron-20261224/verification.txt) · [四张在线首页和两张重启后历史图](../../../firestation_Base/后端验收与测试/麒麟-Electron-20261224/preview.png) · [复测脚本](../tests/kylin_electron.py)

| 模式 | 首次运行 | 站端和 Electron 重启后 |
| --- | --- | --- |
| K-S | 仅极早期，4 轮 MQTT 采集。热释离子数 0，S14 温度 −3.25 °C | 原站名和温度历史批次保留 |
| K-C | 仅剩余电流，3 轮采集。六路总泄漏电流原始字依次为 75～80，第 6 路有 8 个测点，状态字 4 为 0x0001 | 历史回路为 6，原批次原始字为 80 |
| K-SC | 双模块切换，4 轮采集。两个模块均核对在线卡片、详情和历史 | 切换模块后分别找回[温度批次](../../../firestation_Base/后端验收与测试/麒麟-Electron-20261224/electron-sc-smoke-history.png)和[第 6 路批次](../../../firestation_Base/后端验收与测试/麒麟-Electron-20261224/electron-sc-current-history.png) |

本轮使用项目版本 `e170dff` 的站端，重新构建的 6 个前端文件与 JAR 内对应文件逐字节一致。openGauss 7.0.0 的三个临时站库各 31 张表，均通过运行账号授权和跨库隔离检查。首次启动时持续响应回环 MQTT 只读请求，在桌面端编辑站名并由独立会话读回。重启时不送新帧，检查站名和历史批次标识保持一致，旧值未标为新样本。共 6 次登录和退出，登出后站点接口均返回 401，关闭窗口后进程均以 0 退出。临时库已停机并释放。

Xvfb 虚拟屏为 1440×900，UKUI KWin 最大化后页面为 1440×861。窗口管理器使用 llvmpipe，Electron 日志出现 VA-API 初始化失败，未影响本轮页面和查询。剩余电流按原始字核对，倍率和单位仍待现场确认。本轮不涵盖物理显示器与硬件加速、安装包部署、现场设备或真实控制。

### 复测 Electron

1. 依照下文的站端与数据库准备步骤使用当前 JAR、SQL、JDBC、Java 21 和 openGauss。在独立目录保留并列的 `backend/`、`frontend/`。后端需要 `tests/{kylin,kylin_electron,p01,d02}.py` 与 `simulator/lab.py`，前端需要 `package.json` 和 `electron/main.cjs`。本项不运行 JUnit。
2. 将对应 Linux x64 压缩包与项目 Electron 校验清单比对后解压。指定 `KYLIN_ELECTRON` 为可执行文件的绝对路径。使用独立用户配置和 X11 会话，提供 `xvfb-run`、`xauth`、`dbus-run-session`、`ukui-kwin_x11`、`xdotool`、`xprop` 和 Python websocket-client。仅在启动 Python 时加载数据库专用库，测试会从 Electron 的环境移除这两项库设置。
3. 在 `backend/` 下运行以下命令。示例假设 Java 和 openGauss 的路径已配置，`LD_LIBRARY_PATH` 与 `LD_PRELOAD` 为本机验证库设置。脚本使用随机口令、临时用户配置及回环调试端口。成功时输出六次 `window closed, exit 0` 和 `PASS Kylin Electron openGauss`，截图在 `target/electron-*.png`。

```bash
unset FIRE_SIM_CHECK
export DB_LIBS="${LD_LIBRARY_PATH-}" DB_PRELOAD="${LD_PRELOAD-}"
unset LD_LIBRARY_PATH LD_PRELOAD
xvfb-run -a -s '-screen 0 1440x900x24' dbus-run-session -- bash -c '
  ukui-kwin_x11 >target/kylin-wm.log 2>&1 &
  wm=$!
  trap "kill $wm 2>/dev/null || true" EXIT
  sleep 1
  LD_LIBRARY_PATH="$DB_LIBS" LD_PRELOAD="$DB_PRELOAD" python3 -uB tests/kylin_electron.py
'
```

## 2026-12-22 Chromium 与双库对照

2026-12-22，K-S、K-C、K-SC 三种模拟站均通过站端兼容性验证。使用实际麒麟系统、openGauss 服务端、外置 JDBC 驱动和打包后的 Spring Boot 站端。设备通过回环 MQTT 测试对端返回固定帧，浏览器从 JAR 加载正式前端。

[运行摘要、查询计划及校验值](../../../firestation_Base/后端验收与测试/麒麟-openGauss-20261222/verification.txt) · [四个首页截图](../../../firestation_Base/后端验收与测试/麒麟-openGauss-20261222/kylin-preview.png) · [MySQL 对照](../../../firestation_Base/后端验收与测试/麒麟-openGauss-20261222/kylin-mysql.log)

### 环境与结果

| 项目 | 实测 |
| --- | --- |
| 主机 | 银河麒麟桌面 V10 SP1 2503，x86_64，Python 3.8.10，Corretto 21.0.13.1 |
| 数据库 | openGauss 7.0.0，构建 2397a86f，单节点，PG 兼容模式，UTF8，C 排序规则 |
| 驱动 | 项目机器已有的 opengauss-jdbc-7.0.0-RC1.jar，JDBC 产品名 openGauss，读取隔离级别和写入隔离级别分别核对 REPEATABLE_READ、READ_COMMITTED，重复键 SQLSTATE 23505 |
| 浏览器 | 麒麟软件源 Chromium 128.0.6613.119，无界面，1440×900，比例 1。系统自带奇安信浏览器在独立空白页探测时无界面进程崩溃，未核验其桌面窗口 |
| 三站 | 每站 27 张业务表。逐表授权，验证运行用户可插入采集批次、不可删除批次、不可在 public 建表、不可连接另两个站库。错误站号、错误结构版本和缺少 S01 点位均拒启 |
| K-S | S-A 的 S01、S14。零烟雾和 −3.25 °C，停用剩余电流模块 |
| K-C | C-A 的 C72、C00。核对 48 个测点、第 6 路 8 个测点和原始帧，停用极早期模块 |
| K-SC | 同线四个区块，浏览器登录后切换两个模块。重启时保留历史、站名与设置，采到新帧前不显示为新样本 |

三站均核对登录、采集计划、MQTT 收发、最新与历史一致性、台账、站点档案和设置保存、过期版本冲突、日志、保留策略预览。第三方独立令牌核对设备清单、停用模块拒绝和 W09、W10、C07、C08 的未认证及已认证拒写。浏览器只核对登录和首页，其他业务断言走 HTTP。Windows 对照通过 Maven 67 项、P01 和 MySQL 8.0.42 D01～D07。

### 双库对照

计数按批次、明细、最新指针排列。两端调用同一份 [DatabaseCases](../src/test/java/cn/firestation/DatabaseCases.java) 与 [断库检查](../tests/d02.py)。明细写入每组最多 24 条。MySQL 使用触发器，openGauss 使用只针对本次失败样本的命名检查约束，分别使第二组明细和指针更新失败。每次从独立连接验证回滚。

| 用例 | 结果 | 核对内容 |
| --- | --- | --- |
| D01 | 0/0/0 → 4/55/4 | 四个区块，回路和地址逐点核对 |
| D02 | 4/55/4 → 4/55/4 → 5/103/4 | 重放幂等、新请求入库、冲突拒绝并留事件 |
| D03 | 两次均保持 5/103/4 | 失败请求未提交，原指针与明细不变 |
| D04 | 7/111/4 | 同毫秒分页按序号 3、2，旧请求不倒退 |
| D05 | 8/112/4 | 单块更新和超时事件，另一块时间及原帧保持不变 |
| D06 | 9/160/4 | 0、32768、65535、中文、空位置、135 字节原帧、跨页插入和重建续号 |
| D07 | 10/161/4 → 11/162/4 | 真实停止并重启临时数据库。暂停时无新下行，历史返回 503，恢复后 S01 为 4，S14 保持 3 |

D06 以设备、区块、序号、回路、地址、指标排序，比较这些字段和原始字、质量、规则版本、固定发送与接收时间、原始帧，排除随机标识。两端 160 行 SHA-256 均为 `bb18eb99cea54ab73de32b17c990cb433c3f6a7186db4ec5bdfd24f164d5fa09`。另在极早期库四线程竞争首次指针，含一次重复投递和随后补交低序号，最终仅 4 批，最新序号 4。

归档轮次的 D07 缺口从 1797948634903 到 1797948637077，持续 2174 ms。请求 `a0086126-03af-47b8-843e-7b22130a153a` 恢复核对为 committed=false，新样本于 1797948637034 收到。失败请求未补写。EXPLAIN 显示时间窗反向扫描 device_recent，回路筛选增加明细索引和半连接，最新指针用哈希半连接，四批明细用顺序扫描和排序。仅代表本次小样本。

### 复测

1. 在 Windows 构建 `backend/target/firestation-0.1.0.jar`。默认包被占用时用 `mvn -Psimulation-check verify`，将生成的 `firestation-check.jar` 在独立验证目录下命名为 `target/firestation-0.1.0.jar`。不要覆盖运行中的站端。
2. 在麒麟独立目录保留 `db/`、`simulator/lab.py`、`tests/{p01,d02,kylin,kylin_browser}.py` 和 `src/test/java/cn/firestation/DatabaseCases.java`。精简目录可将此 Java 文件放入 tests。将上述 JDBC 单独放入 drivers，testlib 放入 junit-jupiter-api 和 junit-platform-commons 6.1.3、opentest4j 1.3.0、apiguardian-api 1.1.2。
3. 以普通用户准备 JAVA_HOME、GAUSSHOME、GAUSSLOG，并将两者 bin 目录加入 PATH。本次使用 openEuler20.03 x86_64 服务端包，SHA-256 为 `9b203b75ae8d39b1a99a8a2740bf670e67f38aa60fd5bf3ad27bff4ab3747025`。本机私有库目录补充 libreadline7、libtinfo5、libopenblas0-pthread、liblapacke、libtmglib3、libedit2。仅本次环境将 libedit.so.0 指向 libedit.so.2 供 gsql 使用，并预加载 liblapacke.so.3 提供两个 LAPACKE 符号。未改系统库或服务。这些兼容处理及候选驱动仍需正式部署选型确认。
4. 执行 `python3 -uB tests/kylin.py`。加测页面时设置 KYLIN_BROWSER 指向 Chromium 可执行文件并提供 Python websocket-client，本机使用 0.53.0。测试用随机口令和回环端口创建新实例，管理操作经私有 Unix socket，退出时停库并释放临时数据目录。以退出码 0 和 `PASS Kylin openGauss` 判定，浏览器另查四条 dashboard OK。不要使用 Python 优化模式。

### 验证边界

12 月 22 日的验证覆盖指定组合的模拟站兼容性。未覆盖其他数据库兼容模式、提交成功但确认包精确丢失、死锁和序列化冲突的定向注入、既有库升级、长期负载、完整告警及控制联调、独立 EMQX 或现场硬件。未启用常驻服务或开放真实设备写入。
