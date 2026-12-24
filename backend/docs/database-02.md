# 第二阶段 02 · 双数据库与批次验证

2026-12-19 在 Windows 本机使用 Java 21、MyBatis 3.5.19、Connector/J 8.4.0 和隔离 MySQL 8.0.42 完成 D01～D07。构建与初始化见 [后端说明](../README.md)。测试只读写临时实例，未连接现场。麒麟与 openGauss 待验。

## 逻辑字段与约束

[MySQL DDL](../db/mysql/02.sql) 和 [openGauss DDL](../db/opengauss/02.sql) 列出各字段类型、长度、索引与外键。[公共种子](../db/02-seed.sql) 独立列出全部 55 个地址，供启动时与代码生成的点表逐项比对。

| 表 | 业务字段 | 约束及含义 |
| --- | --- | --- |
| station | singleton、station_id、mode、zone_id、created_at、schema_version、simulation | 单行，S/C/SC，模拟站 Asia/Shanghai，版本 2。时间存 UTC 毫秒 |
| gateway | gateway_id、station_id、gate_key、up_topic、down_topic | 主题精确匹配，方向独立唯一。显示名不参与路由 |
| bus | bus_id、gateway_id、port_no、timeout_ms、guard_ms | 网关与物理口唯一。默认 1200/500 ms，需与 YAML 一致 |
| device | device_id、bus_id、slave_addr、module、name、profile_version | 同线同从站唯一。批次外键固定线路、从站、模块和版本。更换设备须新建标识，旧标识保留追溯 |
| device_loop | device_id、loop_no、location、enabled | 设备与回路复合主键。极早期无回路，六路装置预建 1～6。位置可空，停用不挪动点号 |
| point_definition | profile_version、block_code、address、scope_no、metric_key、rule_version | 版本内按区块地址和按归属点名各自唯一。已有明细引用的定义受外键保护 |
| sample_batch | sample_id、request_id、run_id、bus_id、device_id、slave_addr、module、profile_version、block_code、block_seq、function_code、start_addr、word_count、sent_at、received_at、raw_frame | 小写 UUID，request_id 唯一，设备区块内序号唯一。保留完整 RTU，包含空位、前导零、帧尾 |
| sample_value | sample_id、scope_no、metric_key、address、raw_uint16、rule_version、quality、profile_version、block_code | 前三列作主键，地址不重复。0 属设备，1～6 属回路。两条复合外键核对批次与点表 |
| latest_block | device_id、block_code、block_seq、sample_id | 前两列作主键，四列一起引用批次。每块独立保留采集时间 |
| acquisition_event | event_id、run_id、bus_id、request_id、reason、started_at、ended_at、event_count | 断线等非请求事件允许空请求号。拒收按请求区间汇总，收件箱丢弃按统计窗口汇总，停采区间单独记录 |

S01 只取地址 1。S14 的 14～17 包含同批温度符号和幅值。按分册 05 的范围整块校验，质量为 VALID。C72 读取 72～136，只取 75～122，C00 只取 4 和 5。电流装置保留无符号原值和 RAW_ONLY，倍率待核。时效不写回历史。原型沿用六个月保留基线，未启用自动清理。

## 事务和查询

- [PollCoordinator](../src/main/java/cn/firestation/acquisition/PollCoordinator.java) 按物理线路单线程轮询。每块首次发送前查已提交最大序号，此后按发送次序递增。超时使用回调单调时钟，允许空号。部署时每线只设一个采集所有者。
- [SampleStore](../src/main/java/cn/firestation/storage/SampleStore.java) 在 READ COMMITTED 中先插批次，再每组最多 24 条写明细，最后按更高序号更新指针。首次插入冲突后回滚并用新连接核对原请求。已知唯一冲突或死锁最多再试一次。重放比较原帧和请求快照，相同返回原标识，冲突独立记 REQUEST_CONFLICT。事务提交成功后才允许发布。
- 连接异常先查请求号。无法核实时，暂停线路并清除内存新鲜标识。恢复后重验台账，核对待确认请求，写 STORAGE_GAP，再发全新请求。普通运行日志在 logs/firestation-站号.log，测试文件在 target。进程退出后未决请求仍需按本地日志人工核查。
- [SampleMapper](../src/main/java/cn/firestation/storage/SampleMapper.java) 在同一可重复读快照中按设备集合读取指针所指批次，再用一次 IN 查询批量取明细。历史按设备、区块、左闭右开时间窗过滤，回路和指标用 EXISTS 在分页前筛选。按 received_at、block_seq、sample_id 降序，每页 1～100 批。首屏固定区块最大序号，后续页沿用上界、过滤条件和上页末键。temperature 同时返回 tempsign。
- 批量最新值和分页是供分册 07 使用的存储接口。现有 HTTP 历史入口继续返回最近 50 批原帧。工程量换算、完整 HTTP 游标和页面联调另验。

## Windows 实测

运行 [d02.py](../tests/d02.py) 调用 [DatabaseCases](../src/test/java/cn/firestation/DatabaseCases.java) 和打包进程，随后运行 [p01.py](../tests/p01.py)。本次 Maven verify 的 10 项 JUnit 全通过，进程回归 P01～P04 通过。下表计数依次为批次、明细、最新指针，事件另计。

| 用例 | 前 | 后 | 实测与证据 |
| --- | --- | --- | --- |
| D01 | 0/0/0 | 4/55/4 | 1+4+48+2，负温符号 1 与幅值 325 同批，48 个回路地址逐项相符 |
| D02 重放 | 4/55/4 | 4/55/4 | 候选 sampleId 改变，返回原标识 |
| D02 新请求 | 4/55/4 | 5/103/4 | 原帧相同仍新增 48 项。再用同请求改时间，冲突事件 1 条，未覆盖 |
| D03 部分明细 | 5/103/4 | 5/103/4 | 首组 24 条已写，第二组第 5 路命中 detail_abort。独立连接查不到请求，原指针和全部明细相等 |
| D03 指针前 | 5/103/4 | 5/103/4 | BEFORE UPDATE 触发 pointer_abort。同样核对请求不存在，旧指针与明细未动 |
| D04 | 5/103/4 | 7/111/4 | 同毫秒 S14 按 3、2 分两页，旧请求重放仍指向 3 |
| D05 | 7/111/4 | 8/112/4 | S01 单独更新，S14 原时间和原帧保留。另在 P01 进程测试中只给保留帧，等待真实超时事件，S14 仍为 1，S01 新鲜 |
| D06 | 8/112/4 | 9/160/4 | 0、32768、65535、中文名、6 条空位置和完整 135 字节原帧一致。重启读取 C72 序号 5，翻页排除新插高序号 |
| D07 停库前 | 9/160/4 | 10/161/4 | 实际 JAR 从 S01 序号 3 续采。关闭独立 mysqld，下一块 S14 无法落库 |
| D07 恢复 | 10/161/4 | 11/162/4 | 暂停期历史 503，所有 freshSampleId 为空。原数据目录重启，S14 仍为 3，新 S01 为 4，无补造记录 |

D07 本次日志中，失败请求 b5cad93d-1a50-464a-b849-e8ce7d8035e9 于 1797674544283 暂停，1797674546858 结束缺口，核对 committed=false，新 S01 于 1797674546872 收到。重复运行会重新生成 UUID 和时间。本次停库覆盖未提交路径，尚未单独在服务端完成 COMMIT 后精确切断确认包。

另在 W-S 空库做四线程首次写入竞争，含一笔重复投递，再补交更低序号，最终 4 个独立批次，最新仍为 4。MySQL 拒绝跨设备指针、已引用点表改名、越界原值和历史设备改从站。坏 CRC 及 C00 回路查询被应用拒绝。

### 索引与查询计划

d02.py 在 D06 后通过 EXPLAIN 输出计划。以下为 9 批、160 项、4 指针的小样本观测，不能据此推断六个月容量或现场延迟。

| 查询 | 实际计划 |
| --- | --- |
| C72 时间窗与序号上界 | batch_history 和 device_recent 均为候选，小样本选择 device_recent，range，估算 4 行，反向索引扫描 |
| 增加第 6 路 | 批次同上，明细 PRIMARY 以 sample_id、scope_no 做 ref 和 FirstMatch |
| 两设备最新指针 | latest_block 覆盖索引读取 4 行，子查询物化，批次 PRIMARY 逐键 eq_ref，结果使用临时表和排序 |
| 四批明细 | sample_value PRIMARY 范围扫描，估算 55 条，按批次及地址排序 |

## 双库差异与麒麟独立复验

2026-12-22 补充记录见[麒麟三模式与 openGauss 实测](kylin.md)。以下保留阶段 02 当时的差异表和复验计划。

| 项目 | Windows MySQL 已测 | 麒麟 openGauss 待验 |
| --- | --- | --- |
| 配置和驱动 | w-s、w-c、w-sc，13306，com.mysql.cj.jdbc.Driver | k-s、k-c、k-sc，模拟端口暂设 15432，org.opengauss.Driver 由目标环境提供 |
| 存储与约束 | InnoDB、utf8mb4_bin、BLOB、表级外键 | UTF8、BYTEA、列级与表级外键，复核大小写、尾空格、空串与 NULL |
| 初始化 | DATABASE()、UNIX_TIMESTAMP 毫秒 | current_database()、EXTRACT(EPOCH ...) 毫秒 |
| 连接和竞争 | 毫秒超时，重复键 1062 | 秒级超时，待核对 SQLSTATE 23505、40001、40P01、隔离级别和批量更新行数 |
| 查询和索引 | 计划见上表 | 逐条复验元组比较、参数化 LIMIT、EXISTS、复合索引与事务快照 |

本机只静态核对过候选 opengauss-jdbc-7.0.0-RC1.jar 的驱动入口与产品名，并验证三套 K 配置的读计划。驱动未打入 JAR，未连接 openGauss。以下清单全部待在麒麟 V10 SP1 2503 x86_64 上执行。

1. 记录操作系统、JDK、服务端、兼容模式、字符集和批准的 JDBC 版本。分别准备独立空库 firestation_sim_s、firestation_sim_c、firestation_sim_sc。逐库执行 db/opengauss/02.sql 和 db/02-seed.sql。只授予运行账号所需的查询、插入和指针更新权限。
2. 设置与 Windows 相同的环境变量。将目标驱动置于独立 drivers 目录，使用下方命令启动。验证三种模式、错误站号、错误版本、缺点、重复启动和无历史重建。
3. 使用相同的四帧、边界帧和顺序重复 D01～D07。按目标库改写测试连接、故障触发器和临时实例启停步骤。Windows 脚本只管理自建 MySQL，不能直接拿它给 openGauss 验收。
4. 保存逐例前后计数、回滚证据、故障时间线和 EXPLAIN。跨库按设备、区块、序号、回路、地址与指标对齐，比较原始字、质量、规则、帧字节和固定时间，忽略运行号和生成主键。对照检查重启续号、同毫秒排序、并发首次指针、异常恢复及提交结果未知。

```sh
java -Dloader.path=drivers/ -cp target/firestation-0.1.0.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher --spring.profiles.active=k-sc
```
