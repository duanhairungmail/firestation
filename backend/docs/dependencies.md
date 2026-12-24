# 阶段 01 开发环境与依赖

2026-12-19 在本机核对。仅当前工程使用 Java 21，不修改全局 JAVA_HOME。Maven 坐标及作用域见 pom.xml。

| 组件 | 版本和来源 | 开发前离线情况 |
| --- | --- | --- |
| Java | JetBrains Runtime 21.0.6，IDEA 2024.3.6 自带 java、javac | 可用，系统默认 Oracle 17 不适用 |
| Maven | 同一 IDEA 的 plugins/maven/lib/maven3，3.9.9 | 可用 |
| Spring Boot | Maven Central，4.2.0，starter-webmvc | 本机 .m2 有缓存 |
| MyBatis 核心 | Maven Central，org.mybatis:mybatis 3.5.19 | .m2 缺失 |
| MySQL 驱动 | Maven Central，com.mysql:mysql-connector-j 8.4.0 | .m2 缺失 |
| MQTT | Maven Central，org.eclipse.paho.client.mqttv3 1.2.5 | .m2 有缓存 |
| 测试 | Maven Central，JUnit Jupiter 6.1.3，Surefire 3.6.1 | 本机有部分缓存，需核实测试提供程序 |
| 数据库 | MySQL Community 8.0.42 | 已有二进制，隔离实例独立准备 |
| 消息服务 | 独立 EMQX | 未提供专用实例，不复用原站服务 |
| 前端 | Node 24.20.0，npm 11.19.0，Vue 3.5.47，Vite 7.3.6，TypeScript 5.9.3，Playwright Core 1.56.1 | 已有前端工程和 node_modules，来源见 frontend/package-lock.json，本阶段不安装或修改 |

不引用原站 lib 里的旧驱动，不在系统中安装服务。阶段 02 新增 openGauss 适配入口，目标驱动和服务端版本待麒麟实测，见 [数据库验证](database-02.md)。

本次构建已通过 Maven Central 补齐项目依赖和测试提供程序，核对了 mybatis-3.5.19.jar、mysql-connector-j-8.4.0.jar，并使用工程内 target/m2 缓存完成 Maven 离线 verify。缓存及打包结果均不纳入 Git。进程级回归使用本机 Python 3.14.7 标准库，无额外 Python 包。
