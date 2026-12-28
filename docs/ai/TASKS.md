# 任务清单

## P5 私聊性能与架构收敛（2026-12-27）

以下四项已实施，回归结果见 REVIEW.md。下方第五轮的 ACK 迁移及人工恢复已退出当前范围。

- [x] 终端 ACK 仅使用 V2，保留异常隔离、取消及连接代次保护。
- [x] 首发复核合并，Kafka 分节点提交并统一等待确认。
- [x] 历史、同步、合同证据按会话刷盘，离线按用户及固定上界刷盘。
- [x] 正常已读走方向索引，异常修复放到后台。

<a id="fix5-tasks"></a>

## 第五轮整改任务

先读[交付边界](REQUIREMENTS.md#fix5-scope)和[复审证据](REVIEW.md#fix5-review)。以下问题编号限第五轮。

| 批次 | 问题 | 内容 | 验收重点 | 状态 |
| --- | --- | --- | --- | --- |
| [P4-FIX5-01](PLAN.md#fix5-01) | P1-01 | ACK 人工恢复 | 活跃租约不变，恢复幂等 | 已实施，回归通过，待复审 |
| [P4-FIX5-02](PLAN.md#fix5-02) | P1-02 | 旧版重试后的迁移往返 | 旧端重试后两条迁入路径均可对账 | 已实施，回归通过，待复审 |
| [P4-FIX5-03](PLAN.md#fix5-03) | P2-01 | 持续写入下的 Pending 核查 | 连续变更下完成核查 | 已实施，回归通过，待复审 |
| [P4-FIX5-04](PLAN.md#fix5-04) | P2-02 | 推进区间完整性与方向隔离 | 中段缺口不越过，无关方向不受阻 | 已实施，回归通过，待复审 |
| [P4-FIX5-05](PLAN.md#fix5-05) | P2-03 | 撤回通知身份与序号 | 异常不发号，恢复复用原序号 | 已实施，回归通过，待复审 |
| [P4-FIX5-06](PLAN.md#fix5-06) | T-01 | 群聊 FIFO 间歇性失败 | 定位时序，保留 FIFO 与计数断言 | 已实施，回归通过，待复审 |

按 01～06 单人顺序实施。02 复用 01 的恢复保护，04 依赖 03 的核查进度，06 单独归因。每批先写复现用例再修复，记录失败与成功对照。两项 ACK 缺陷纳入隔离 Redis 真实 Lua 回归。无法复现的项目单独标明。

完成后执行[复审记录中的 Maven 与 Node 命令](REVIEW.md#fix5-review)、`graphify update .` 和 `git diff --check HEAD`。更新 TASKS、REVIEW、CHANGELOG，记录命令、退出码、通过、失败、跳过和未执行项。

<a id="fix4-tasks"></a>

## 第四轮整改任务

先读[需求](REQUIREMENTS.md)与[复审记录](REVIEW.md#fix4-review)。下表编号仅适用于第四轮。

| 批次 | 问题 | 验收重点 | 状态 |
| --- | --- | --- | --- |
| [P4-FIX4-01](PLAN.md#fix4-01) | P1-01 | 延迟互踢不伤新连接 | 通过 |
| [P4-FIX4-02](PLAN.md#fix4-02) | P1-02、P1-03 | 孤立任务可追溯，次数不倒退 | 部分通过，转 01 |
| [P4-FIX4-03](PLAN.md#fix4-03) | P1-04 | 新旧连接往返对账一致 | 需整改，转 02 |
| [P4-FIX4-04](PLAN.md#fix4-04) | P2-01、P2-02 | 积压可续跑，失效快照不放行 | 需整改，转 03、04 |
| [P4-FIX4-05](PLAN.md#fix4-05) | P2-03 | 身份冲突不重复发号 | 部分通过，转 05 |

按 01 至 05 单人顺序实施，03 复用 02 的身份与预算规则。每批先写失败测试，再修复并补成功对照。将结果追加至[第四轮复测记录](REVIEW.md#fix4-results)。沿用下方 Maven、双端 Node、差异检查与 graphify 命令。只使用隔离环境，继续暂停压测、真实集群故障注入及分片实验，不自动提交、推送或合并。

以下第三轮表格保留送审时状态。

<a id="fix3-tasks"></a>

## 第三轮编码交接

2026-12-27 独立复审结论为需继续整改。先检查 Git 状态、保留未提交改动，遵守 AGENTS.md 的 graphify 约定。阅读[需求](REQUIREMENTS.md)和[八项复审证据](REVIEW.md#fix3-review)。编号仅在第三轮内使用，引用时带上批次以免与首轮混淆。

| 批次与方案 | 问题 | 交付条件 | 状态 |
| --- | --- | --- | --- |
| [P4-FIX3-01](PLAN.md#fix3-01) ACK 租约 | P1-01 | 慢回源后无接管也能拒绝过期 Worker | 待审查 |
| [P4-FIX3-02](PLAN.md#fix3-02) 连接身份 | P1-02、P1-03 | 历史代次不会误清新任务，路由与代次同步变更 | 待审查 |
| [P4-FIX3-03](PLAN.md#fix3-03) ACK 迁移 | P1-04、P2-01 | 已确认任务不复活，迁入与回滚可重复执行 | 待审查 |
| [P4-FIX3-04](PLAN.md#fix3-04) 长期幂等和回填 | P2-02、P2-03、P2-04 | 跨缓存有效期不重复发号，回填跨页且可核对 | 待审查 |

按 01 至 04 顺序单人编码。02 先确认旧格式兼容策略，03 复用其身份判定。04 先核实索引完整性，再接入两个通知入口。每批先把复现转为失败测试，再修复并加入成功对照。将命令、退出码、通过、失败、跳过及未执行范围追加至[第三轮复测记录](REVIEW.md#fix3-results)。

在仓库根目录使用 JDK 17 和隔离 Redis。确认真实 Lua 测试实际执行，不能仅依据 Maven 退出码判定。

```powershell
mvn -o test
node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs
git diff --check HEAD
graphify update .
```

另查新增未跟踪文件。不得连接生产、执行线上迁移或自动提交、推送、合并。以下第二轮表格保留交接时的历史状态。

<a id="fix2-tasks"></a>

## 第二轮编码交接

接手模型先检查 Git 状态并保留已有改动，遵守仓库 AGENTS.md 的 graphify 约定。阅读[五项架构决策](REQUIREMENTS.md)、[复现证据](REVIEW.md#fix2-review)与各批次方案。由用户指定的模型单独编码，复审者只读。

| 批次与方案 | 问题 | 顺序与依赖 | 交付条件 | 状态 |
| --- | --- | --- | --- | --- |
| [P4-FIX2-01](PLAN.md#fix2-01) 同步缺口与已读边界 | P1-R01、P1-R02 | 先核对旧 Pending 索引 | 刷盘隔离不跳号，清理到上限仍守住已读边界 | 待审查 |
| [P4-FIX2-02](PLAN.md#fix2-02) 撤回恢复与双端隔离 | P1-R03、P1-R08 | 01 后实施，03、04 后联测 | 撤回异常可恢复，跨类型同 ID 正常显示 | 待审查 |
| [P4-FIX2-03](PLAN.md#fix2-03) 投递租约与退避 | P1-R04、P1-R05 | 与 02 共用发送入口 | 过期持有者停发，重发不越过到期时间 | 待审查 |
| [P4-FIX2-04](PLAN.md#fix2-04) 终端 ACK 与领取权限 | P1-R06、P1-R07 | 先设计 06 的格式兼容 | 代次不倒退，旧 Worker 无权计次、补推或清理 | 待审查 |
| [P4-FIX2-05](PLAN.md#fix2-05) 好友版本与提示幂等 | P2-R01、P2-R02 | 核对 06 的 Outbox 兼容 | 乱序不复活，跨缓存有效期重放不重复发号 | 待审查 |
| [P4-FIX2-06](PLAN.md#fix2-06) 迁移与回滚 | P2-R03、P2-R04 | 兼容设计前置，01～05 后收尾 | 跨页回填可续跑，新旧消费者隔离，回滚有核对依据 | 待审查 |

### 验证与交付

1. 先复现，再修复。扩展 `P4ReviewFixesTest`、`ReadPositionStoreTest`、`DeliveryAckTrackerTest`、`FriendOutboxTest` 等相关测试。Redis 关键状态转换用隔离实例执行实际 Lua。双端运行实际状态处理逻辑，避免只匹配源码。新用例应覆盖方案中的失败路径和成功对照。
2. 在仓库根目录使用 JDK 17 运行下列首轮基线命令。新增测试文件若未被命令覆盖，须单独运行并记录。依赖不可用时记录阻塞及未验证范围，禁止连接生产服务。

```powershell
mvn -o test
node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs
git diff --check HEAD
```

3. 每批在 [REVIEW.md](REVIEW.md#fix2-results) 追加复测记录，更新本表状态。区分通过、失败、跳过和未执行，注明测试环境及限制。修改代码后执行 `graphify update .`，交付前检查新增文件与已有改动，禁止自动提交、推送或合并。

## 首轮任务记录

下表保留原编码阶段的分工与测试记录。原任务的待审查状态由上方第二轮任务跟进，集群验证仍保留在原清单中。

| ID | 任务与范围 | 依赖 | 编码者/文件所有权 | 验收命令 | 状态 | 证据 |
| --- | --- | --- | --- | --- | --- | --- |
| P4-00 | **P4.0 全链路可观测性基线前置**：新增私聊发送分阶段耗时、Redis Lua 耗时、待落库积压/最老消息年龄/连续失败/DLQ 计数、批量落库耗时与锁等待、Worker 利用率、补偿积压/最老年龄、终端 ACK 延迟/待确认/超时等低基数 Prometheus 指标；预留 `PrivateMessageBatchStore` 分片抽象接口（默认 1 分片） | 无 | Gemini / `im-platform` (`MessageObservabilityMetrics`, `PrivateMessageServiceImpl`, `PrivateMessageBatchStore`) | `mvn -o -pl im-platform -am "-Dtest=PrivateMessageCoreReliabilityTest" test` | 待审查 | 本地单测通过（exit 0，含 5 个 Gauge 与 6 阶段耗时断言；未跑集群压测） |
| P4-01 | **全链路路由键统一与无效终端修复**：`im-common` 新增 `RouteKeyUtil`（`p:{minId}_{maxId}`、`g:{groupId}`），修正 `IMSender.resolvePrivateRouteKey` 与 `IMPrivateMessage` Javadoc；新增 `IMTerminalType.validCodes()` 排除 `UNKNOW(-1)` 消除无效路由 MGET；补齐撤回、ACK 补推、`RentMessageSender`、`FriendServiceImpl`、`WebrtcPrivateServiceImpl`、已读回执及群聊撤回的显式 `routeKey` | P4-00 | Gemini / `im-common`, `im-client`, `im-platform` (`RouteKeyUtil`, `IMTerminalType`, `IMPrivateMessage`, `IMBatchPrivateMessage`, `IMGroupMessage`, `IMSystemMessage`, `IMSender`, `PrivateMessageServiceImpl`, `GroupMessageServiceImpl`, `DeliveryAckTracker`, `RentMessageSender`, `FriendServiceImpl`, `WebrtcPrivateServiceImpl`) | `mvn -o -pl im-platform -am "-Dtest=RouteKeyUtilTest,PrivateMessageCoreReliabilityTest,KafkaParallelismTest" test` | 待审查 | 本地单测通过（`RouteKeyUtilTest` 3/3、`KafkaParallelismTest` 3/3、`PrivateMessageCoreReliabilityTest` 6/6，exit 0） |
| P4-02 | **基础数据正确性修复**：① `loadOfflineMessage` 追加 `status = PENDING` 条件防回退；② 私聊与群聊 `recallMessage` 撤回幂等防重；③ `PrivateMessageBatchStore.markDeliveredByReceiver` 改为 `(msgId, recvId)` 二元组集合防越权/错包吞回执；④ 清理 `PrivateMessageServiceImpl` 残留 `AopContext.currentProxy()` | P4-01 | Gemini / `im-platform` (`PrivateMessageServiceImpl`, `GroupMessageServiceImpl`, `GroupMessageBatchStore`, `PrivateMessageBatchStore`) | `mvn -o -pl im-platform -am "-Dtest=MessageSyncFlowTest,PrivateMessageCoreReliabilityTest" test` | 待审查 | 本地单测通过（`MessageSyncFlowTest` 8/8、`PrivateMessageCoreReliabilityTest` 6/6，exit 0） |
| P4-03 | **（决策 4 同步实施）毒消息隔离 DLQ + `ReadPositionStore` 会话方向级安全边界**：① `PrivateMessageDTO.localId` `@Length(max = 32)`；② `PrivateMessageBatchStore` 确定性 SQL 异常二分/逐条隔离入 DLQ（不视为成功落库）、记录会话方向待落库最小 ID 与 DLQ 最小 ID、提供毒消息修复重放接口；③ `ReadPositionStore.flushPrivateReadPositions()` 废弃 `HGETALL`，改为多实例互斥 + 会话方向级安全上界 `safeBound` | P4-02 | Gemini / `im-platform` (`PrivateMessageDTO`, `PrivateMessageBatchStore`, `ReadPositionStore`, `RedisKey`, `BenchFaultController`) | `mvn -o -pl im-platform -am "-Dtest=PrivatePoisonAndReadBoundaryTest,ReadPositionStoreTest,ReadReceiptFlowTest" test` | 待审查 | 本地单测通过（`PrivatePoisonAndReadBoundaryTest` 5/5、`ReadPositionStoreTest` 7/7、`ReadReceiptFlowTest` 5/5，exit 0；真实集群毒消息注入待 P4-08） |
| P4-04 | **（决策 1 合并实施）私聊幂等发号 + Lua 原子待投递任务 + 统一多实例租约补偿**：① 单段 Lua 原子完成幂等判重、发号、待落库写入与独立待投递载荷/调度写入（生命周期严格解耦）；② `IMSender.sendPrivateMessageWithReport` / `sendPrivateTargetsWithReport`；③ Broker ACK 成功后清理待投递任务并置 `published=1`；④ `PrivateDeliveryCompensationService` 多实例 Lua 原子抢占、租约超时恢复、指数退避、重试上限、重查在线网关与 App 离线转推；⑤ `db/更新脚本/v_4.7_private_message_local_id_idx.sql` 与 `db/im-platform.sql` | P4-03 | Gemini / `im-client` (`IMSender`, `IMClient`, `PrivateDispatchReport`), `im-platform` (`PrivateMessageBatchStore`, `PrivateMessageServiceImpl`, `PrivateDeliveryCompensationService`, `BenchRuntimeConfig`, `RedisKey`, `application.yml`), `db/` | `mvn -o -pl im-platform -am "-Dtest=PrivateIdempotencyAndDeliveryCompensationTest,GroupMessageIdempotencyTest,FanoutRateLimiterAndCompensationTest" test` | 待审查 | 本地单测通过（`PrivateIdempotencyAndDeliveryCompensationTest` 5/5、`GroupMessageIdempotencyTest` 6/6、`FanoutRateLimiterAndCompensationTest` 4/4，exit 0；真实 `kill -9` 与集群演练待 P4-08） |
| P4-05 | **双端失败重发复用 `localId`**：修改 Web `ChatBox.vue` 与 UniApp `chat-box.vue` 的 `onResendMessage`，失败重发复用原 `localId`，主动新发生成新 `localId`；补充客户端单元测试 | P4-04 | Gemini / `im-web` (`ChatBox.vue`, `tests/messageResend.test.mjs`), `im-uniapp` (`chat-box.vue`) | `node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs` | 待审查 | 本地 Node 测试通过（22/22 pass，0 fail，exit 0） |
| P4-06 | **（决策 2）`FriendServiceImpl` 接入已有 `open_webhook_outbox` 事务 Outbox**：① `OpenWebhookService.retryPendingOutbox()` 排除 `internal:` 前缀防误抢 `markDead`；② 新增无条件 `InternalOutboxDispatcher` 复用 `OpenWebhookOutboxMapper` CAS `claim`/`reclaimExpired` + `afterCommit` 立即唤醒 + 定时扫描；③ `addFriend`/`delFriend` 同事务写 Outbox，按 `convKey` 保序消费并复用 `localId=eventId` 幂等，同步修复 `sendDelTipMessage` 对端双推与关闭控制消息 `sendResult` | P4-04 | Gemini / `im-platform` (`FriendServiceImpl`, `OpenWebhookService`, `InternalOutboxDispatcher`) | `mvn -o -pl im-platform -am "-Dtest=FriendOutboxTest,OpenPlatformServiceTest" test` | 待审查 | 本地单测通过（`FriendOutboxTest` 3/3、`OpenPlatformServiceTest` 3/3，exit 0；真实事务回滚/崩溃演练待 P4-08） |
| P4-07 | **（决策 3）多端送达 ACK 重构（DB 消息级 + Redis 终端级 + 连接代次）**：① `LoginProcessor` / `DeliveryAckProcessor` / `IMDeliveryAck` 透传连接代次 `connGen`；② `DeliveryAckTracker` 按 `(messageId, userId, terminal)` 独立跟踪并彻底消除 1 小时 `retryKey` 膨胀，Lua 批量登记，多实例原子租约抢占 + 时间预算循环排空；③ Web ACK 仅清理 Web 任务，App 超时补推与离线兜底不被 DB `DELIVERED` 错误跳过；④ `PrivateMessageListener` 补齐 `UNKONW_ERROR` 补偿/离线兜底 | P4-04 | Gemini / `im-common` (`IMDeliveryAck`), `im-server` (`LoginProcessor`, `DeliveryAckProcessor`, `ChannelAttrKey`), `im-platform` (`DeliveryAckTracker`, `PrivateMessageDeliveryAckListener`, `PrivateMessageListener`, `PrivateMessageServiceImpl`, `PrivateMessageBatchStore`) | `mvn -o -pl im-platform,im-server -am "-Dtest=DeliveryAckTrackerTest,BackpressureAndOverloadTest,GroupPushOptimizationTest" test` | 待审查 | 本地单测通过（`DeliveryAckTrackerTest` 5/5 + `im-server` 10/10，全量 79/79 Java + 22/22 Node pass，exit 0；真实 Web ACK + App 假死集成演练待 P4-08） |
| P4-08 | **P4.1 强制真实故障注入与基线对比测试（①~⑩ 全部 10 项）**：编写 `bench/p4/run_p4_reliability.py` 与 `run_p4_bench.py`，在真实多实例 MySQL + Redis + Kafka 环境执行全部 10 项故障注入与 A/B 性能对比，沉淀真实数据至 `docs/ai/REVIEW.md`（不得以单测/模拟数据替代） | P4-05, P4-06, P4-07 | Gemini（脚本与执行）+ Codex（独立只读审查 Diff 与测试报告） / `bench/p4/`, `docs/ai/REVIEW.md` | `python bench/p4/run_p4_reliability.py` + `python bench/p4/run_p4_bench.py`（需真实测试集群） | 待开始 | 未执行（需外部真实 MySQL/Redis/Kafka/多实例环境） |
| P4-09 | **私聊批量锁、黑名单 RTT 与已读回执窗口优化**：① `PrivateMessageBatchStore.flushPending()` 增加 `hasPending()` 快路径、删除死代码 `markRead()`；② `BlacklistServiceImpl.checkInteraction()` 合并为单次 Lua 双向检查；③ 私聊已读回执按 `sendId:recvId` 做可配置短窗口（50~100ms）聚合 | P4-08 | Gemini / `im-platform` (`PrivateMessageBatchStore`, `PrivateMessageServiceImpl`, `BlacklistServiceImpl`, `ReadPositionStore`, `application.yml`) | `mvn -o -pl im-platform -am "-Dtest=PrivatePerformanceOptimizationTest,MessageSyncFlowTest,ReadReceiptFlowTest" test` | 待审查 | 本地单测通过（`PrivatePerformanceOptimizationTest` 3/3、`MessageSyncFlowTest` 8/8、`ReadReceiptFlowTest` 5/5，exit 0；真实压测收益待 P4-12） |
| P4-10 | **结果回传链路治理与轻量化**：移除 `PrivateMessageProcessor.sendResult()` 与 `GroupMessageProcessor.sendResult()` 对无界 `ScheduledThreadPoolExecutor` 的冗余包装；成功结果轻量化为 `{id, recvId}`；失败日志接入 `PushFailureLogAggregator` 且禁止打印明文 `data` | P4-07 | Gemini / `im-server` (`PrivateMessageProcessor`, `GroupMessageProcessor`) | `mvn -o -pl im-server -am "-Dtest=PrivatePushOptimizationTest,GroupPushOptimizationTest" test` | 待审查 | 本地单测通过（`PrivatePushOptimizationTest` 3/3、`GroupPushOptimizationTest` 6/6，exit 0） |
| P4-11 | **Netty 私聊跨消息调度、Flush 合并与慢连接背压（含 `privateTails`）**：复用 `GroupPushDispatcher` 与 `ChannelFlushCoalescer`；扩展 `SlowChannelBackpressureManager` 与 `IMSyncHintInfo` 支持 `privateTails`（严禁降级 WebRTC 信令/好友通知等不可补拉消息）；升级 Web `HomeView.vue` 与 UniApp `App.vue` 处理 `cmd=8` `privateTails` | P4-10 | Gemini / `im-common` (`IMSyncHintInfo`), `im-server` (`PrivateMessageProcessor`, `SlowChannelBackpressureManager`, `GroupPushDispatcher`), `im-web` (`HomeView.vue`, `tests/messageResend.test.mjs`), `im-uniapp` (`App.vue`) | `mvn -o -pl im-server -am "-Dtest=BackpressureAndOverloadTest,GroupPushOptimizationTest,PrivatePushOptimizationTest" test` 且 `node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs` | 待审查 | 本地单测通过（`im-server` 13/13 + Java 总计 85/85 + 双端 Node 24/24，exit 0；真实慢连接压测待 P4-12） |
| P4-12 | **（决策 5）P4.2 真实集成压测与暂存分片评估（必要时 1/4/8/16 对照）**：采集全量真实压测数据（QPS、P99、Redis Lua 耗时、积压/年龄、MySQL 锁等待、Worker 利用率、ACK 延迟），评估单队列锁是否为瓶颈；若证实需要，则执行 `hash(convKey) % N` 的 `1/4/8/16` 分片对照实验并记录结论 | P4-09, P4-11 | Gemini（压测与实验）+ Codex（独立只读审查 `docs/ai/REVIEW.md`） / `bench/p4/`, `docs/ai/REVIEW.md` | 真实集群全量压测脚本 + 全量本地回归单测 | 待开始 | 未执行 |

状态使用：待开始、执行中、待审查、完成、阻塞。只有验证结果支撑时才标为完成。
