# 阶段 03 独立网关和复现步骤

在 backend 目录下运行。模拟器、临时数据库和 EMQX 均独立于站端 JAR。仅限 Windows 本机隔离试验。不要将端口转发到外网，不使用已有站点、现场设备或常驻数据库。

## 完整验收

先按[后端说明](../README.md)配置 JAVA_HOME 并执行 Maven verify。需要 PATH 上可调用 python、mysql、mysqld 和 netstat。以下下载步骤只需在 target 缓存缺失时执行。broker.py 固定核对本次 Windows 发行包 SHA-256，再解压到新的临时目录。请保留 Python 断言。

```powershell
$file = 'emqx-4.4.19-otp24.3.4.6-windows-amd64.zip'
if (!(Test-Path "target/$file")) {
    Invoke-WebRequest "https://www.emqx.com/en/downloads/broker/4.4.19/$file" -OutFile "target/$file"
}
if (!(Test-Path target/py03/paho)) {
    python -m pip install --target target/py03 paho-mqtt==2.1.0
}
$env:PYTHONPATH = "$PWD/target/py03"
python -B -X utf8 simulator/test_scenario.py
python -B -X utf8 simulator/acceptance.py
```

也可在最后一条命令追加用例编号，例如 `M03 M07`。每次在 target/m03-年月日-时分秒 下生成独立记录。首行输出本次目录。失败时保留已记录帧，排查 target 下相应用例日志、broker03.log、mysql-p01.log。验收用的 broker.py 只启用回环 MQTT、必要的本地 Erlang 通道及保留消息插件，关闭遥测和管理插件，不安装服务。已占用 Erlang 分布端口时请换独立环境，避免影响其他服务。

- [scenario.py](scenario.py) 保存模拟网关自己的请求样本、响应工厂和按线路、从站、区块、出现次数计数的规则。M02 的地址 93 原始字和两套预期路径独立列出。
- [gateway.py](gateway.py) 等两条精确 down 订阅均获 QoS 0 后运行，按同线 up 发送完整 RTU 二进制。M07 使用 sim-x 作为无订阅的反例。拒绝写命令、非法范围、非模拟主题、错误 CRC 等请求时记录 FAIL 并终止该次试验。
- [acceptance.py](acceptance.py) 使用 [lab.py](lab.py) 每例创建空库并启动独立 JVM。透明 TCP 转发器只负责故障断线。订阅确认、站端回调数、异常事件、HTTP 历史、原帧、点值和最新指针相互核对。M06、M08 的断线和 M07 的保留预置由该入口编排。
- [broker.py](broker.py) 启动临时 EMQX，限定两个测试客户端的主题方向。客户端标识仅用于测试 ACL，独立回环环境不启用账号认证。其他独立测试 Broker 的站端与网关凭据可分别通过 FIRE_MQTT_USER、FIRE_MQTT_PASSWORD 及 SIM_MQTT_USER、SIM_MQTT_PASSWORD 提供。
- 时间线的 utc_ms 是 UTC 毫秒，mono_us 是各例相对单调微秒。down/up 是模拟网关收发，seq 仅在本地证据中使用。commit 是测试结束后读取已落库记录的时间，实际接收时刻见 received_ms。PASS 中四个计数依次为下行、批次、明细和最新指针。

## 单独运行网关

已有独立回环测试 Broker 时，可单开终端执行 `python -B -X utf8 simulator/gateway.py M01 --port 11883 --seconds 60`。只运行网关时持续按规则响应，未命中步骤使用正常样本。完整的断线、时序和数据库断言请使用上面的验收入口。

W-SC 默认使用 L1。需要两线时，在已安装阶段 02 种子的独立 SC 空白模拟环境中执行一次 [03-line2.sql](../db/03-line2.sql)，再为原启动命令追加 `--spring.config.additional-location=file:./simulator/two-lines.yml`。Spring 按整表替换线路，因此该文件同时列出 L1 和 L2。L1 使用 sim-a，站 1 为 S-A，站 2 为 C-A。L2 使用 sim-b，站 1 为 S-B。两条线的烟雾原值分别为 0 和 777。

阶段 03 原始验收使用 P/T/G/E = 1400/500/300/2200 ms，自动同步数据库 T/G。阶段 04 回归中 M05 和 M07 单独使用 P = 1900 ms，给同站异常帧保护和终态 SQL 对账留出时间。M04 使用 `--simulation.bounded-residual=false`，进程内已发的同形请求暂停至试验结束。重连接收器不会解除暂停。其他场景使用有残留上界的台架约定。该约定不能直接用于现场，阶段 04 的清空证据仅在独立可控通道内验证。

## 阶段 04 复现

沿用上方环境和离线依赖。先执行后端说明中的 Maven verify，再从 backend 目录运行下列命令。各套件按顺序执行，避免同名试验日志互相覆盖。

```powershell
$env:PYTHONPATH = "$PWD/target/py03"
python -B -X utf8 simulator/acceptance04.py
```

- [RequestSlotTest](../src/test/java/cn/firestation/acquisition/RequestSlotTest.java) 随 Maven 执行，覆盖 T02、T03、T04、T05、T07 及发送结果未知、停止和异常帧归属。使用纳秒级可控时钟。B06 台架独占延迟队列，清空证明绑定线路、最后请求与证据编号。等长计划未加入运行台账。
- [acceptance04.py](acceptance04.py) 在独立 EMQX 和临时 MySQL 上执行 T01、T03、T05、T06、T07，也可在命令末尾指定其中的编号。T05 仅在该用例的临时库中用触发器延迟 INSERT，确认正在写入时切断站端 MQTT。T07 则在无残留上界配置下重放过期帧。
- 结果位于 target/t04-年月日-时分秒。每例 JSONL 中 down、up 来自模拟器，request 和 round 从站端调试日志重建，PASS 汇总预期、实际、并发峰值、数据库事件和最新指针。request 行的 utc_ms 是整理证据的时刻，utc 才是请求登记时刻。按同一 JVM 的纳秒记录计算时差，不能直接与网关 mono_us 相减。
