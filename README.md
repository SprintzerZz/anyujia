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
  * 私聊、群聊、系统消息按目标 `serverId` 路由至独立单分区 Kafka Topic，保证单节点有序推送；推送类消息失败直接进入 `.dlq` 死信队列避免重复推送，其余消息重试后进死信。
  * 发送回执、用户上下线事件与客户端送达 ACK 使用多分区共享 Topic（默认 `KAFKA_SHARED_PARTITIONS=4`），支持 `im-platform` 多实例分摊消费。
  * `im-server` 通过心跳标记 `im:server:alive:${serverId}` 维护存活，由 `NodeTopicCleanTask` 定时清理过期节点 Topic 与消费组。
* **私聊 / 群聊写前暂存与异步批量入库**：
  * `PrivateMessageBatchStore` 与 `GroupMessageBatchStore` 通过单段 **Redis Lua** 原子分配全局消息 ID、会话/群内 `seq_no` 并写入待落库暂存区（Hash + ZSet），消除会话/群级分布式锁与同步 `INSERT` 瓶颈。
  * 后台定时任务每 `100ms` 批量写入最多 `500` 条到 MySQL（显式主键 + `ON DUPLICATE KEY UPDATE` 幂等兜底），入库成功后清理暂存；历史/离线查询与撤回会处理或先冲刷待写暂存。
* **客户端送达回执（Delivery ACK）与离线推送兜底**：
  * 开启 `im.message.delivery-ack.enabled=true` 后，客户端通过 WebSocket `cmd=7` 回报送达（每批最多 200 条），经 Kafka 异步批量推进消息状态为 `DELIVERED`。
  * `DeliveryAckTracker` 在 Redis ZSet 中登记超时检查，超时未回执按终端补推（默认超时 15s、最多重试 2 次），重试耗尽后 APP 端自动触发 uni-push 2.0 离线推送（`OfflinePushService` + `UniPushClient`）。
* **高并发已读未读与群回执合并防抖**：
  * `ReadPositionStore` 使用 **Redis Lua** 原子推进私聊/群聊已读游标（`newId > oldId` 单调不回退、无锁防并发乱序），仅在游标真正推进时触发多端 `READED` 同步与对方 `RECEIPT` 回执。
  * 私聊已读剥离全局批量锁，合并脏区间后由 `200ms` 后台任务区间更新 MySQL（刷库前校验待写队列下界防止 `UPDATE` 早于 `INSERT`），离线与历史拉取自动叠加 Redis 最新水位线保障读己所写一致。
  * 群聊已读 `500ms` 异步批量 `UPSERT (GREATEST)` 持久化至 `im_group_read_position`（缓存缺失时 Lua 无覆盖回源 + 24h 防穿透）；群回执按 `300ms` 时间窗口原子合并，消除大群同时打开时的 `HGETALL` 与推送风暴。
  * 交互式链路时序图见 [doc/im_read_receipt_flow.html](doc/im_read_receipt_flow.html)。
* **Netty 网关与 K8s 优雅下线**：
  * WS/TCP 编码器复用 `EncodedSendInfo`（群消息一次序列化、所有接收者共享字节），提升大群扇出能力；调整 `SO_BACKLOG=1024`，支持 `websocket.extra-ports` 多端口扩展。
  * 提供独立健康探针端口与 `GracefulShutdown`：收到 `SIGTERM` 后置未就绪、停接新连接并向已登录客户端广播 `cmd=6` 打散重连，详见 [deploy/README.md](deploy/README.md)。
* **风控与数据治理**：
  * 支持用户黑名单拦截、基于 Redis 滑动窗口的私聊/群聊/加好友频控（`RateLimiter`）、`XssUtil` 关键字预筛优化，以及冷热消息定时归档任务（`MessageArchiveTask`，默认保留最近 180 天在主表，超期迁入 `*_archive`）。

### 2. 租房业务闭环（移动端 + Web 管理端）

* **房源与找房**：房源发布/编辑、多维筛选与地图找房、房源收藏、评价与评分统计、违规举报（`im-uniapp/pages/house/`）。
* **房东与运营管理**：房东资质申请与后台审核、租房数据统计与运营管理视图（`im-web/src/views/RentAdminView.vue`）。
* **看房与在线签约**：在线预约看房、租赁合同发起/签署（内置手写签名板 `sign-pad` 与服务端 PDF 合同生成 `ContractPdfGenerator`）。
* **IM 业务融合**：由服务端生成房源卡片、预约卡片与合同卡片消息（`RentMessageSender`，禁止客户端伪造卡片类型），结合站内通知形成完整沟通—看房—签约闭环。

### 3. 开放平台（Open Platform · 对接外部 Agent）

面向外部个人 AI 助手（如租房法律分析 Agent）提供标准、脱敏、可控的数据与事件开放能力（通过 `open-platform.enabled=true` 按需启用）：

* **OAuth2 + PKCE 授权鉴权**：提供授权确认页（`/open/oauth/consent`）、授权码换取 Token、Refresh Token 与细粒度 Scope 校验（`@RequireOpenScopes`：`rent:profile.read`、`rent:contract.read`、`rent:house.read`、`rent:chat.read`、`rent:landlord_credit.read`、`rent:appointment.read`）。
* **脱敏只读业务与证据接口（`/open/v1/rent/**`）**：支持拉取授权租客信息、脱敏租赁合同列表、看房预约、脱敏房东信用画像，以及一键拉取**四维分析证据包**（`/contracts/{contractId}/evidence-bundle`：房东脱敏信用 + 房源 + 合同 + 私聊记录）。
* **Webhook 可靠投递**：基于 `OpenWebhookOutbox` 实现事务落表与异步抢占投递（`OpenWebhookService`），及时向外部订阅端推送业务状态变更。

---

## 内网实测压测数据摘要

完整压测环境、复现脚本与问题排查记录见 [deploy/bench/README.md](deploy/bench/README.md)（测试时间：2026-11-10，腾讯云同可用区单台 8C16G 服务机全栈同机部署，另配 1 台 8C16G Go 压测机 `boxbench`）：

| 压测维度 | 核心结果 | 说明 |
| :--- | :--- | :--- |
| **私聊吞吐（1000 在线，全量 ACK）** | `5,058 → 7,067 msg/s（+40%）` | 30 万条 0 丢失 / 0 重复；25,000 会话 `seq` 0 重复 / 0 断档 / 0 倒置；限速 2000/s 时 e2e p99 `14.8 ms` |
| **群聊扇出（1000 / 3000 人大群）** | 推送 `~8 万 → ~22 万条/s` | `EncodedSendInfo` 一次序列化优化后，e2e p99 从十几秒降至 `1~5 s`，0 丢失 |
| **单机长连接容量** | `300,000` 并发长连接 | 2,000/s 建连 0 失败，保持 90–120s 0 断开；20s 心跳稳态 CPU ~110%，老年代约 1 GB（约 3.5 KB/连接） |

> 注：以上压测数据基于 2026-11-10 当时版本测得；此后仓库已继续补充 `GroupMessageBatchStore`（群消息写前暂存批量落库）与 `ReadPositionStore`（已读游标 Lua 推进与群回执防抖），尚未在同环境重跑压测。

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
├── deploy           # Docker / Kubernetes / Nginx 部署配置与 boxbench 压测工具
└── doc              # 交互式链路时序图（如 im_read_receipt_flow.html）与技术资料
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

* Docker / K8s 部署与优雅下线说明：[deploy/README.md](deploy/README.md)
* 内网高并发压测报告与复现脚本：[deploy/bench/README.md](deploy/bench/README.md)
* 已读未读与回执优化交互式时序图：[doc/im_read_receipt_flow.html](doc/im_read_receipt_flow.html)

---

## 致谢与开源协议

* 本项目基于 [bluexsx/box-im](https://github.com/bluexsx/box-im) 二次开发，感谢原作者开源优秀的即时通讯基础框架。
* 本项目延续原仓库的 **MIT License** 开源协议，仅供学习、研究与合法合规业务使用。
