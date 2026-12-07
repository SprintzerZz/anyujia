---
name: java-test-runner
description: 识别 Maven 多模块项目并执行 JUnit/Mockito 定向测试，报告实际结果和依赖限制；用于 Java 测试与回归验证。
---

# java-test-runner

先读项目 AGENTS.md，检查 Maven wrapper、根与模块 pom、JDK/Maven 版本和测试配置；按项目 graphify 规则定位业务代码。
检查候选测试是否需要数据库/Redis/消息系统，避免意外连接生产。优先不依赖外部服务的单测。
选最小相关模块及上游依赖，可用 mvn -pl <module> -am -Dtest=<TestClass> -Dsurefire.failIfNoSpecifiedTests=false test；仅在项目插件版本支持时使用。不要把参数作为所有项目通用命令。
不设置全局跳过测试，不自动部署、启动容器、改数据库或安装系统软件。失败时区分代码失败、编译失败、依赖下载、缺服务与权限限制。
记录真实命令、退出码及 Surefire/Failsafe 统计，成功/失败/跳过/未执行分别报告；保留有用日志但过滤秘密。未运行则明确说明。
