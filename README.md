# 安寓家（Anyujia）

![License](https://img.shields.io/badge/license-MIT-blue)
![JDK](https://img.shields.io/badge/JDK-17-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3-brightgreen)
![Netty](https://img.shields.io/badge/Netty-4.1-blueviolet)
![Vue](https://img.shields.io/badge/Vue-3.5%20%2B%20TS-42b883)
![Base](https://img.shields.io/badge/Based%20on-box--im-lightgrey)

**安寓家（Anyujia）** 是基于开源即时通讯项目 [bluexsx/box-im](https://github.com/bluexsx/box-im)（MIT 协议）进行深度二次开发的全栈租房即时通讯平台。在完整保留原版私聊、群聊、离线消息、音视频通话（WebRTC）与多端同步能力的基础上，围绕**高并发 IM 内核演进**、**租房业务闭环**与**面向外部 AI Agent 的开放平台能力**进行了系统级重构与扩展。

---

## 核心特性与二次开发亮点

### 1. IM 高并发与可靠性演进

* **Kafka 集群转发与节点治理**：
  * 按目标 `serverId` 路由到节点 Topic。默认采用 4 个分区、4 个消费线程和 4 个发布线程。私聊按会话、群聊按群 ID 选择分区，让不同会话并行处理。客户端按 `seq_no` 校验最终展示顺序。
  * 批量消费时逐条隔离异常，记录死信队列（DLQ）投递结果。群消息发送用 `localId` 识别重试，部分网关投递失败时按失败节点补偿。
  * 发送回执、用户上下线事件与客户端送达 ACK 使用多分区共享 Topic（默认 `KAFKA_SHARED_PARTITIONS=4`），支持 `im-platform` 多实例分摊消费。
  * `im-server` 通过心跳标记 `im:server:alive:${serverId}` 维护存活，由 `NodeTopicCleanTask` 定时清理过期节点 Topic 与消费组。
* **私聊 / 群聊写前暂存与异步批量入库**：
  * `PrivateMessageBatchStore` 与 `GroupMessageBatchStore` 通过单段 **Redis Lua** 原子分配全局消息 ID、会话/群内 `seq_no` 并写入待落库暂存区（Hash + ZSet），消除会话/群级分布式锁与同步 `INSERT` 瓶颈。
  * 私聊链路进一步实现 **P4/P5 强可靠与高性能收敛**：原子幂等（`convKey + sendId + localId`）与多实例租约待投递补偿（`PrivateDeliveryCompensationService`）、多网关 Kafka 并发提交、方向/用户维度 Pending 索引与会话范围刷盘（`flushConversation` / `flushOffline`），以及单 RTT 批量落库确认 Lua（`ACK_FLUSHED_BATCH_ATOMIC`）与 ACK 回执无锁暂存预检。
  * 后台定时任务每 `100ms` 批量写入最多 `500` 条到 MySQL（显式主键 + `ON DUPLICATE KEY UPDATE` 幂等兜底，毒消息二分隔离至 DLQ），入库成功后原子清理暂存；历史/离线查询仅精准冲刷目标会话或用户范围，避免无关积压拖累。
* **客户端送达回执（Delivery ACK V2）与离线推送兜底**：
  * 开启 `im.message.delivery-ack.enabled=true` 后，客户端通过 WebSocket `cmd=7` 回报送达（每批最多 200 条），经 Kafka 异步批量推进消息状态为 `DELIVERED`。
  * `DeliveryAckTracker`（ACK V2）在 Redis ZSet 中按**终端粒度 + 连接代次（`connGen`）**独立登记超时检查（默认超时 15s、最多重试 2 次），多端回执与重连互不牵连，离线回调按 Kafka 批次单 RTT 清理并在 Lua 内先行短路；重试耗尽后 APP 端自动触发 uni-push 2.0 离线推送（`OfflinePushService` + `UniPushClient`）。
* **高并发已读未读与群回执合并防抖**：
  * `ReadPositionStore` 使用 **Redis Lua** 原子推进私聊/群聊已读游标（`newId > oldId` 单调不回退、无锁防并发乱序），仅在游标真正推进时触发多端 `READED` 同步与对方 `RECEIPT` 回执。
  * 私聊已读剥离全局批量锁，合并脏区间后由 `200ms` 后台任务区间更新 MySQL（刷库前校验待写队列下界防止 `UPDATE` 早于 `INSERT`），离线与历史拉取自动叠加 Redis 最新水位线保障读己所写一致。
  * 群聊已读 `500ms` 异步批量 `UPSERT (GREATEST)` 持久化至 `im_group_read_position`（缓存缺失时 Lua 无覆盖回源 + 24h 防穿透）；群回执按 `300ms` 时间窗口原子合并，消除大群同时打开时的 `HGETALL` 与推送风暴。
  * 交互式链路时序图见 [已读回执时序图](docs/optimization/diagrams/im_read_receipt_flow.html)。
* **会话消息端到端有序性与补拉风暴治理**：
  * 服务端基于 Redis Lua 分配单调会话 `seq_no`；Web（`im-web/src/utils/messageReorder.ts`）与移动端（`im-uniapp/common/messageReorder.js`）维护持久化 `continuousSeqNo`、`maxSeqNo`、`Map` 乱序缓冲区（上限 100 条、低序号优先保留）及 `runSerial` 串行合并入口，解决多实例并发乱序与重复展示。
  * 新增 `/message/private/sync`、`/message/group/sync` 与尾部静默缺口校验 `/message/sync/tail`，服务端结合成员进退群边界、会话删除、消息过期与 `hasPending()/flushPending()` 在途落库状态返回 `syncStartSeqNo`、`skipRanges` 与 `confirmed`，确保不误跳未落库消息。
  * 针对千人群同时丢帧引发的补拉风暴，客户端实施 `300~800ms` 随机抖动、单会话单飞与 `300ms` 冷却、单客户端全局并发上限 `3`、500ms 基准指数退避（上限 15s、最多 6 次）；服务端提供 `message-sync`（`30/10s`）与 `group-sync`（压测调优至 `500/10s`）滑动窗口限流。
* **Netty 网关调优与 K8s 优雅下线**：
  * 启用 Netty **Native Epoll**、`@Sharable` 共享编解码器、`EncodedSendInfo` 群广播帧与预编码心跳复用，并调整 `SO_BACKLOG=1024` 与 `websocket.extra-ports` 多端口扩展，显著降低高频心跳 CPU 与 Eden 分配速率。
  * 提供独立健康探针端口与基于 Spring `SmartLifecycle` 的 `GracefulShutdown`：收到 `SIGTERM` 后置未就绪摘流、停接新连接并向存量客户端广播 `cmd=6` 指令在 `5s` 随机窗口内平滑迁往健康节点，详见 [deploy/README.md](deploy/README.md)。
* **风控与数据治理**：
  * 支持用户黑名单拦截、基于 Redis 滑动窗口的私聊/群聊/加好友频控（`RateLimiter`）、`XssUtil` 关键字预筛优化，以及冷热消息定时归档任务（`MessageArchiveTask`，默认保留最近 180 天在主表，超期迁入 `*_archive`）。

### 2. 租房业务闭环（移动端 + Web 管理端）

* **房源与找房**：房源发布/编辑、多维筛选与地图找房、房源收藏、评价与评分统计、违规举报（`im-uniapp/pages/house/`）。
* **房东与运营管理**：房东资质申请与后台审核、租房数据统计与运营管理视图（`im-web/src/views/RentAdminView.vue`）。
* **看房与在线签约**：在线预约看房、租赁合同发起/签署（内置手写签名板 `sign-pad` 与服务端 PDF 合同生成 `ContractPdfGenerator`）。
* **IM 业务融合**：由服务端生成房源卡片、预约卡片与合同卡片消息（`RentMessageSender`，禁止客户端伪造卡片类型），结合站内通知形成完整沟通—看房—签约闭环。
* **移动端 iPhone 风格 UI 升级与双角色交互（`im-uniapp/` + `im-platform/`）**：
  * **双角色四栏悬浮底栏**：将原五栏导航重构为四栏磨砂悬浮底栏（`components/rent-tabs/`），已认证房东可在「我的」一键切换角色（租客端：`找房 / 收藏 / 消息 / 我的`；房东端：`房源 / 预约 / 消息 / 我的`），好友与群聊收拢至「消息」页顶部入口，未认证账号仅展示房东认证入口。
  * **iOS HIG 视觉精修**：收敛为单套 iOS System Neutral 灰阶（`#F2F2F7` 分组底、`#1C1C1E / #636366 / #8E8E93` 标签色、左缩进发丝分隔线与 `#007AFF` 主色），全站 4px 栅格与嵌套圆角对齐，租金/面积/时刻与日历统一 `tabular-nums`，统一四大主 Tab 左对齐大标题与登录/注册/签约页 iOS Inset Grouped 卡片表单，移除焦点光晕与弹跳动效。
  * **私聊租房上下文与预约闭环**：私聊输入框上方挂载租房上下文组件（`components/chat-rental/`），复用底部预约弹窗（`components/rent-booking/`），房东端支持在会话内确认/拒绝预约、将看房地址填入输入框核对发送及发起签约；预约页支持未来 7 天按日视图与状态筛选。
  * **后端配套只读与筛选接口**：新增 `GET /house/chat/{id}` 私聊只读房源摘要（不记浏览量与足迹、对非房东屏蔽未上架房源与精确地址）；`GET /house/mine` 支持按 `status` 筛选；`POST /house/search` 批量单次查询当前用户收藏态；`GET /appointment/landlord/list` 支持 `startTime` / `endTime` 左闭右开日历区间与 `appointmentId` 筛选，配套单元测试见 `RentMobileQueryTest`（6 个用例，`im-platform` 全量 68/68 通过）。
  * **效果预览与交互原型**：见 [移动端 UI 方案与正式效果图说明](docs/design/README.md) · [正式 UI 13 页高清效果图](docs/design/formal-ui.html) · [租客端原型](docs/design/anyujia.html) · [房东端原型](docs/design/landlord.html)。

| 租客端 · 找房首页 | 租客端 · 房源详情 | 房东端 · 看房预约 | 房东端 · 私聊处理 |
| :---: | :---: | :---: | :---: |
| ![找房首页](docs/design/formal/tenant-home.png) | ![房源详情](docs/design/formal/tenant-detail.png) | ![看房预约](docs/design/formal/landlord-visits.png) | ![房东私聊](docs/design/formal/landlord-chat.png) |

### 3. 开放平台（Open Platform · 对接外部 Agent）

面向外部个人 AI 助手（如租房法律分析 Agent）提供标准、脱敏、可控的数据与事件开放能力（通过 `open-platform.enabled=true` 按需启用）：

* **OAuth2 + PKCE 授权鉴权**：提供授权确认页（`/open/oauth/consent`）、授权码换取 Token、Refresh Token 与细粒度 Scope 校验（`@RequireOpenScopes`：`rent:profile.read`、`rent:contract.read`、`rent:house.read`、`rent:chat.read`、`rent:landlord_credit.read`、`rent:appointment.read`）。
* **脱敏只读业务与证据接口（`/open/v1/rent/**`）**：支持拉取授权租客信息、脱敏租赁合同列表、看房预约、脱敏房东信用画像，以及一键拉取**四维分析证据包**（`/contracts/{contractId}/evidence-bundle`：房东脱敏信用 + 房源 + 合同 + 私聊记录）。
* **Webhook 可靠投递**：基于 `OpenWebhookOutbox` 实现事务落表与异步抢占投递（`OpenWebhookService`），及时向外部订阅端推送业务状态变更。

---

## P2 / P3 / P5 性能优化与压测

- **群聊扇出（P3）**：**三个千人群同时推送时，稳态接收吞吐从 25.9 万提升到 68.0 万条/秒，端到端 P99 从 48.1 秒降到 672 毫秒。**（同一轮 P3 不限速对照实验；接收吞吐按终端收到的消息计数。）
- **私聊全链路（P5 & P5-OPT）**：**覆盖 B01～B10 全部 10 个场景与基线 `f0fbdbcc` 隔离 A/B 对照。跨网关多端 P99 降 61.1%（`33.4 → 13.0 ms`），4.2 万无关 Pending 积压下历史查询 P99 降 74.6%～77.8% 且零退化；结合压测瓶颈落地 `P5-OPT-01～03` 后，单机严格零积压稳定容量从 `2000 QPS` 提升至 `3000 QPS`（+50%，3000 QPS HTTP P99 `1,589 → 31.4 ms`、E2E P99 `20.1s → 29.0 ms`），并零丢零重通过 `3500 QPS`。**

| 测试场景 | 优化方式 | 实测结果 |
| --- | --- | --- |
| [P2 · 10 个百人群并发](docs/optimization/reports/P2_BENCHMARK_REPORT.md) | Kafka 分区、消费线程和发布线程从 1/1/1 调到 4/4/4 | 端到端 P99 从 18.39 秒降到 1.46 秒 |
| [P2 · Web 本地缓存](docs/optimization/charts/p2_04_local_sharded_cache_bench.png) | IndexedDB 按消息序号分片，合并批量写入 | 5 万条写入从 6.77 秒降到 1.64 秒。冷启动读取末尾 30 条的 P99 从 5.9 毫秒升到 242.4 毫秒 |
| [P3 · 3 个千人群持续 10 分钟](docs/optimization/reports/P3_BENCHMARK_REPORT.md) | 以每秒 450 次发送请求为目标，按 Netty EventLoop 批量写入并合并 Flush | 稳态接收 44.9 万条/秒，端到端 P99 为 213.9 毫秒，送达率和落库率均为 100% |
| [P3 · 1% 和 5% 慢连接](docs/optimization/charts/p3_04_reliability_and_backpressure.png) | 根据写缓冲水位隔离慢连接，恢复时通过尾序号核对和补拉补齐消息 | 两组健康端实时送达率均为 100%，慢端补拉后消息完整率均为 100% |
| [P5 · 私聊单端阶梯与 P5-OPT 整改](docs/optimization/reports/P5_PRIVATE_BENCHMARK_REPORT.md) | 单 RTT 批量落库确认 Lua + 无锁回执预检 + 批量离线清理（开启 30/10s 业务限流与 ACK V2） | 严格稳定容量 `2000 → 3000 QPS`（+50%）；3000 QPS HTTP P99 `1589 → 31.4 ms`（-98.0%）、E2E P99 `20.1s → 29.0 ms`（-99.9%），零丢零重通过 `3500 QPS` |
| [P5 · 多端跨网关 & 4.2 万积压隔离](docs/optimization/charts/p5_02_ab_special_gains.png) | 多网关 Kafka 并发提交、80ms 已读合并窗口、方向索引与会话范围刷盘 | 跨网关多端 P99 `33.4 → 13.0 ms`（-61.1%）；4.2 万无关积压下已读 P99 恒定 `2.4 ms`、历史查询 `c=10` `4,105 QPS / P99 3.6 ms`（较基线 -74.6%） |
| [P5 · 30 分钟稳态与混流（B09 / B10）](docs/optimization/charts/p5_04_b10_soak_30min.png) | 1400 QPS 连续 30 分钟（252 万条）+ 私聊 1000 QPS 叠加 1.48 万/s 群扇出 | 252 万条 MySQL 与 WS 零丢失、0 慢 SQL，第 3～30 分钟零漂移；混流私聊 P99 增幅 < 10% |

![P3 三个千人群逐项开启回执精简、批量写入、合并 Flush、背压和限流的对照结果](docs/optimization/charts/p3_01_ab_ablation_3x1000.png)

![P5 私聊单端阶梯压测与 P5-OPT 瓶颈整改前后对比](docs/optimization/charts/p5_01_b01_ramp_and_opt.png)

**如何读图**　上面的群聊不限速对照使用 G0 和 G4。G4 仅回传失败结果（`IM_PUSH_RESULT_MODE=FAILURE_ONLY`），仓库默认回传全部结果（`ALL`）。G5 另开入口扇出限流，本轮拒绝了 86.3% 的发送请求，不能直接用其 P99 衡量相同负载下的收益。P5 压测显式开启默认业务限流（30 条/10s/用户）与 ACK V2，每档均完成逐条 WS trace 与 MySQL 对账。

[全部报告与 26 张图表](docs/optimization/README.md) · [P3 原始数据](bench/raw-results/p3/) · [P5 原始数据](bench/raw-results/p5/) · [本地出图与双机复现](docs/optimization/guides/BENCHMARK.md) · [Prometheus 告警与 Grafana 看板](deploy/monitoring/)

### 早期基线与三项专项测试

下表摘自[双机全链路总报告](docs/optimization/reports/FINAL_BENCHMARK_REPORT.md)和早期基线。各阶段的硬件、并发量与持续时间不同，建议在同一报告内比较优化前后的结果。

双机全链路测试使用腾讯云同一可用区的两台 8C15G 云主机，私网 RTT 均值为 `0.048ms`，双向带宽为 `5.61 / 11.22 Gbps`。业务机上同时部署 2×`im-platform` + 2×`im-server` + MySQL 8.0 / Redis 7.2 / Kafka 3.8 KRaft / MinIO / Nginx，中间件仅绑定 `127.0.0.1`。

| 压测专项 | 核心实测结果 | 详细报告 |
| :--- | :--- | :--- |
| **大群扇出与无锁批写** | 100 人热群（120s 稳态）TPS `315 → 2,352`（**7.5 倍**）、E2E P99 `745 → 31ms`（**-95.8%**），35.3 万条消息合并为 1,576 次批量 `INSERT`（均值 `224.2` 条/批，**写库 SQL 次数降 99.55%**）；千人群持续推送 **58.6 万条/秒**（2 分钟实收 7,047 万帧），27 组压测送达与落库完整率均 **100%** | [大群扇出](docs/optimization/reports/GROUP_FANOUT_BENCHMARK.md) |
| **消息有序性与可靠性** | 多实例并发注入 `66.2%~71.1%` 原始到达乱序（真实 Chrome DOM 验证 `78.6%`）→ **最终提交与展示乱序均 0%**；1 万条重复注入 0 误显、10 类异步落库一致性场景 0 非法跳过；千人群补拉 100ms 峰值 `977 → 208`（**-78.7%**）、`/sync` P99 `203.9 → 6.7ms`（**-96.7%**）；客户端重排额外延迟仅 `2.1ms`，缺失恢复率 **100%** | [消息保序](docs/optimization/reports/MESSAGE_ORDERING_BENCHMARK.md) |
| **海量长连接与心跳调优** | 双 `im-server` 承载 **30 万真实鉴权 WS 长连接 15 分钟稳态**（存活 **99.97%**、心跳 **100%**、CPU 均值 `8.3%`、均摊 ~`4.1KB/连接`）；10 万连接 5s 高频心跳下 Epoll + 共享编解码 + 预编码心跳使双实例 CPU 降 **39.7%**、单机 Eden 分配降 **90.2%**（JFR 实证消除反射与 NIO 锁热点）；10 万在线活跃私聊 E2E P99 `12.4~14.2ms` | [长连接与下线](docs/optimization/reports/LONG_CONNECTION_BENCHMARK.md) |
| **双节点 `SIGTERM` 优雅下线** | 1k / 10k / 50k 真实连接持续 200 QPS 流量下 `SIGTERM` `7.6~8.1s` 退出，存量连接迁移成功率 **100%**、异常断连 `0`、不可用窗口 **0 秒**；较 `SIGKILL` 崩溃单秒重连洪峰 `3,980 → 1,024 conn/s`（**-74.3%**）、E2E Max 由 `55s` 压至 `27ms` | [长连接与下线](docs/optimization/reports/LONG_CONNECTION_BENCHMARK.md) |
| **私聊极限吞吐（2026-11-10 基线）** | 1,000 在线全量 ACK 下 `5,058 → 7,067 msg/s（+40%）`，30 万条 0 丢失 / 0 重复，2.5 万会话 `seq` 0 断档 / 0 倒置 | [早期基线](docs/optimization/reports/BASELINE_2026-11-10.md) |

---

## 项目结构

```text
.
├── im-common        # 公共模块（协议模型、枚举、Kafka/Redis 公共封装）
├── im-client        # 消息推送客户端 SDK（与 im-server 通过 Kafka/Redis 协作）
├── im-server        # Netty 长连接推送网关（WebSocket/TCP、健康探针、优雅下线）
├── im-platform      # 核心业务平台（IM 业务、租房模块、开放平台）
├── im-web           # Web 客户端与运营管理端（Vue 3 + TypeScript + Vite）
├── im-uniapp        # 移动端（uni-app，支持 App / H5 / 微信小程序）
├── db               # MySQL 基础建表脚本与按模块拆分的增量迁移 SQL
├── bench            # 双服务器压测套件与原始数据
├── deploy           # Docker / Kubernetes / Nginx 部署配置与旧版 boxbench 压测工具
└── docs             # 优化报告、压测图表、复现指南、移动端 UI 方案与协作模板
```

---

## 快速开始

### 1. 基础环境要求

* **JDK**：17（Windows 下可先执行 `. .\build-env.ps1` 切换至 JDK 17）
* **Maven**：3.9+
* **Node.js**：>= 18.0.0
* **MySQL**：8.0
* **Redis**：6.2+（生产环境建议开启持久化与 `noeviction` 策略，防止写前暂存消息丢失）
* **Kafka**：3.x（默认连接 `localhost:9092`，可通过 `KAFKA_BOOTSTRAP_SERVERS` 配置）
* **对象存储**：默认开发配置使用 MinIO（亦支持阿里云 OSS、腾讯云 COS、华为云 OBS、七牛云，见 `im-platform/src/main/resources/application-dev.yml`）

### 2. 初始化数据库

1. 在 MySQL 中创建数据库（默认开发环境库名为 `im_platform_open`，可在 `application-dev.yml` 中调整）。
2. 执行基础建表脚本：[db/im-platform.sql](db/im-platform.sql)（已包含归档表、黑名单、推送设备与群已读游标表）。
3. 按需执行 `db/更新脚本/` 下的增量脚本：
   * **租房业务**：依次执行 `v_rent_1.0.sql` → `v_rent_2.0.sql` → `v_rent_3.0.sql` → `v_rent_4.0_ref_house_id.sql`
   * **开放平台**（启用 `open-platform.enabled=true` 时）：依次执行 `v_open_1.0.sql` → `v_open_1.1_outbox_claim.sql`
   * **老库平滑升级**（如已有旧版 box-im 库）：按需补齐 `v_4.1_message_archive.sql` ~ `v_4.4_group_read_position.sql`
   * **P2 群消息可见范围**　旧库执行 [v4.5 成员区间迁移](db/更新脚本/v_4.5_group_member_interval.sql)，回填现有成员记录。新库的基础脚本已建表。
   * **P3 群消息重试查询**　新旧库均需检查 `im_group_message`。缺少 `idx_group_send_local` 时执行一次 [v4.6 索引脚本](db/更新脚本/v_4.6_group_message_local_id_idx.sql)。该索引为普通联合索引。
   * **P4/P5 私聊幂等与内部 Outbox**　新旧库按需执行 [v4.7 私聊 localId 索引](db/更新脚本/v_4.7_private_message_local_id_idx.sql)与 [v4.8 Outbox 基础字段与会话键](db/更新脚本/v_4.8_outbox_base_and_conv_key.sql)（新库基础脚本 `db/im-platform.sql` 已同步包含）。

### 3. 启动后端服务

```bash
# 编译打包（Windows PowerShell 请先执行 . .\build-env.ps1）
mvn clean package -DskipTests

# 启动业务平台（默认 HTTP 端口 8888，探针端口 8889）
java -jar ./im-platform/target/im-platform.jar

# 启动长连接推送网关（默认 WebSocket 端口 8878，探针端口 8880）
java -jar ./im-server/target/im-server.jar
```

### 4. 启动前端 Web

```bash
cd im-web
npm install
npm run dev
```

访问 `http://localhost:8080`（Vite 已配置 `/api` 代理至 `http://127.0.0.1:8888`）。

### 5. 启动移动端 uni-app

将 `im-uniapp` 目录导入 HBuilderX，按需配置 `.env.js`，点击「运行」→「运行到浏览器 / App / 小程序」。

---

## 相关文档

* [全部文档](docs/README.md) · [移动端 UI 方案与正式效果图](docs/design/README.md) · [性能优化与压测](docs/optimization/README.md) · [压测复现指南](docs/optimization/guides/BENCHMARK.md)
* [Web 客户端开发](im-web/README.md) · [Docker / K8s 部署与优雅下线](deploy/README.md)

---

## 致谢与开源协议

* 本项目基于 [bluexsx/box-im](https://github.com/bluexsx/box-im) 二次开发，感谢原作者开源优秀的即时通讯基础框架。
* 本项目延续原仓库的 **MIT License** 开源协议，仅供学习、研究与合法合规业务使用。
