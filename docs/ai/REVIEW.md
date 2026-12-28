# 独立审查与测试记录

## P5 私聊性能与架构收敛验证（2026-12-27）

用户确认项目尚未上线且无旧版 ACK 存量。V2 隔离回归验证旧队列记录不会阻塞 V2 领取，也不会被 V2 消费或删除。旧版迁入、反向导出与人工恢复的历史测试记录保留在下方。

| 命令 | 退出码 | 结果 |
| --- | --- | --- |
| `mvn -o test` | 0 | 168 通过，0 失败、错误或跳过。平台阶段 147 项，网关阶段 21 项。 |
| `node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs` | 0 | Web 与 UniApp 共 28 项通过，0 失败或跳过。 |
| `graphify update .` | 0 | 生成 8283 个节点及 22327 条边。 |
| `git diff --check HEAD` | 0 | 未发现空白错误。 |

Maven 使用 JDK 17.0.20 和 Maven 3.9.16。隔离 Redis Lua 回归 20 项包含在全模块统计中，覆盖了 V2、按会话和用户刷盘、4001 条无关积压、后台恢复缺失索引和首发撤回复核。Kafka 发布的 2 项测试使用可控 Future 验证先提交后等待、部分失败和迟到确认。新增测试首次编译发现构造方法重载歧义，明确类型后重跑通过。

范围刷盘仍逐批使用共享落库锁。用户索引和计数增加了 Redis 写入与存储成本，方向快路径依赖同版本写入原子维护索引。故障时保留有界核查，版本复核覆盖分页期间可见的变更，Redis 与 MySQL 仍分别提交。Redis 真实 Lua 用例使用模拟 JDBC，Kafka 用例使用模拟发布器。本轮验证功能与调用行为，尚无吞吐量、延迟或内存的实测对照。

## 第五轮实施交接（2026-12-27）

01～06 已实施，最终改动待独立复审。ACK 恢复按异常标识检查租约、预算、确认和活跃代次。旧端重试按稳定来源追溯。Pending 按固定上界分页并复核变更，推进前核查方向缺口。撤回校验原始 JSON 值、双方身份及正序号。群聊测试在成功回调后等待同一事件循环执行后续任务，保留顺序和两项归零断言。

### 独立复审与处置

只读复审指出两项 ACK 风险。恢复从 Java 预读改为 Lua 内 GET 当前代次，超预算请求在进入脚本前拒绝。若历史确认无法关联旧任务来源，主动迁入保留原成员和 import 异常，到期领取转 claim_legacy 隔离。取消标记仍有效。切换前逐项对账，确认异常已处理后再回收兼容记录。此策略也会拦截无法证明代次的真实旧任务。缺失 META 时原始次数仍需人工核实，不能仅凭预算范围证明未倒退。

群聊 GroupPushDispatcher 在 writeSingleTarget 回调后才 releaseBudget 并出队。此前实测剩余 2 个目标符合该时序，本次未独立重现原间歇失败。未修改生产调度。Pending 每页 500 项，健康路径 1800 项验证 4 次分页 Lua，异常方向另有哈希读写。默认单次上限 4000 项，超出时保守截断，超大稳定积压的持续推进仍需验证。

### 测试记录

- JDK 17.0.20，Maven 3.9.16。接手首次 `mvn -o test` 退出 1，测试缺 assertNull 导入，补齐后通过。独立复审新增隔离断言后 `mvn -o -pl im-platform -am -Dtest=P4Fix2RealRedisLuaTest -Dsurefire.failIfNoSpecifiedTests=false test` 退出 1，18 通过、2 失败、0 跳过，分别为领取未隔离与主动迁入误判确认。
- 修复后 `mvn -o test` 退出 0，模块汇总 145 + 21 = 166 通过，0 失败、错误或跳过。含 P4Fix2RealRedisLuaTest 20 项和 P4Fix2RegressionTest 14 项。旧端重试通过隔离 Redis 改写旧成员模拟。
- `mvn -o -pl im-server -am "-Dtest=GroupPushOptimizationTest#p306ChunkedEventLoopBatchPreservesStrictFifoOrderAndBoundsQueue" -Dsurefire.failIfNoSpecifiedTests=false test` 独立执行 3 次，每次退出 0，各 1 通过，无失败或跳过。
- `node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs` 覆盖 Web 与 UniApp，退出 0，28 通过，0 失败或跳过。
- `graphify update .` 退出 0，8286 节点、22325 边。未支持的文件类型未纳入图谱。`git diff --check HEAD` 退出 0。交接前各批次原始失败日志未逐项核实。未做压测、真实集群故障注入、队列分片或生产验证。

<a id="fix5-review"></a>

## 第四轮独立复审与第五轮整改依据

2026-12-27，暂缓合并。第四轮 01 通过，02、05 部分通过，03、04 需整改。下表行号对应第五轮实施前工作树。两项 Redis 复现及 Fastjson 验证尚未纳入正式回归。

| 编号 | 证据 | 触发条件与结果 | 定位 |
| --- | --- | --- | --- |
| P1-01 | 隔离 Redis 实测 | 导出遇到活跃租约留下 active_lease。恢复接口返回 1，attempt 从 8 降至 0，代次从 v3_2_1_new 降至 v3_1_1_old，令牌消失，调度从 16001 提前至 1003。 | [DeliveryAckTracker:792](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L792)、[DeliveryAckTracker:864](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L864)、[DeliveryAckTracker:1286](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L1286) |
| P1-02 | 隔离 Redis 实测，模拟旧端改写 | 旧代次已确认，新代次导出为 1:2:3:0。模拟旧端重试改为 1:2:3:1，迁入返回 skippedConfirmed=1，两队均为空，原 EXPORT_META 残留。 | [DeliveryAckTracker:169](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L169)、[DeliveryAckTracker:372](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L372)、[DeliveryAckTracker:663](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L663)、[DeliveryAckTracker:797](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L797) |
| P2-01 | 源码推演 | 每 5 秒核查 500 条，版本变化会重置游标。2001 条积压下每页之间有写入即可反复扫描首页。快照有效期 30 秒，超 2000 条无快照时返回全局最小 ID。 | [PrivateMessageBatchStore:64](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L64)、[PrivateMessageBatchStore:2123](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L2123)、[PrivateMessageBatchStore:2275](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L2275)、[PrivateMessageBatchStore:2344](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L2344) |
| P2-02 | 源码推演 | 快照后在 1～2001 中移除 1000 的 META 和方向索引，补入无关 META 保持等量。目标 1800 的三段抽查均不含 1000。其他方向缺口也可能触发全局快照删除。 | [PrivateMessageBatchStore:2091](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L2091)、[PrivateMessageBatchStore:2139](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L2139)、[PrivateMessageBatchStore:2186](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L2186)、[ReadPositionStore:723](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java#L723) |
| P2-03 | 项目依赖实测及源码分析 | Fastjson 1.2.83_noneautotype 将 {"id":42.9} 经 getLong 转为 42。接收者未纳入统一校验，缺序号时缓存回填可写入 0。后两项仅核对源码。 | [PrivateMessageServiceImpl:727](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L727)、[PrivateMessageServiceImpl:767](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L767)、[PrivateMessageBatchStore:1835](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L1835) |
| T-01 | 首次失败，重跑通过 | 消息顺序断言通过后，getTotalQueuedTargets() 期望 0，实际 2。尚未确认是测试等待条件还是生产计数释放时序，也未确认与私聊改动有关。 | [GroupPushOptimizationTest:300](../../im-server/src/test/java/com/bx/imserver/netty/push/GroupPushOptimizationTest.java#L300)、[GroupPushOptimizationTest:306](../../im-server/src/test/java/com/bx/imserver/netty/push/GroupPushOptimizationTest.java#L306) |

### 第五轮实施前的回归基线

- JDK 17 执行 `mvn -o test`。首次退出码 1，平台 140/140、网关 20/21，共 160 通过、1 失败、0 跳过。再次执行退出码 0，共 161 通过、0 失败、0 跳过。含隔离 Redis 平台 16 项、网关 4 项。两次结果均保留，T-01 待排查。
- `node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs` 退出码 0，28 通过、0 失败、0 跳过。
- `git diff --check HEAD` 退出码 0。未执行压测、真实集群故障注入及队列分片。

以上均为第四轮复审记录。第五轮尚未实施，后续按[六批任务](TASKS.md#fix5-tasks)追加结果。

<a id="fix4-review"></a>

## 第三轮独立审核与第四轮整改依据

2026-12-27，建议暂缓合并。三项实测使用临时 Redis 直接执行工作树 Lua，尚未纳入正式测试。其余四项为源码分析。行号对应整改前工作树。

| 编号 | 证据 | 触发条件与结果 | 源码 |
| --- | --- | --- | --- |
| P1-01 | 源码分析 | A→B→A 重登，B 发给 A 的旧踢线延迟到达。消费端按用户、终端取当前 Channel，设备不同或为空时会关闭最新连接。 | [LoginProcessor:140](../../im-server/src/main/java/com/bx/imserver/netty/processor/LoginProcessor.java#L140)、[ForceLogoutProcessor:30](../../im-server/src/main/java/com/bx/imserver/netty/processor/ForceLogoutProcessor.java#L30) |
| P1-02 | 隔离 Redis | WAIT_V2 放入到期成员 1:2:3，META 缺失。CLAIM_DUE 返回空，队列数量降至 0，未留下异常记录。 | [DeliveryAckTracker:282](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L282) |
| P1-03 | 隔离 Redis | 旧队依次放入 4:5:6:1 和 4:5:6:8。1001 领取后旧队清空，META 只保留 attempt=1，租约至 16001。 | [DeliveryAckTracker:317](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L317)、[DeliveryAckTracker:509](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L509) |
| P1-04 | 隔离 Redis | 构造 7:8:9 的旧确认和 v3_2_1_new 新任务。导出得到 7:8:9:0，重新迁入跳过 1 条，两队均无该任务。 | [DeliveryAckTracker:244](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L244)、[DeliveryAckTracker:500](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L500)、[DeliveryAckTracker:594](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L594) |
| P2-01 | 源码分析 | 健康快照有效期 30 秒。超过 2000 条且无快照时返回全局最小 ID，未找到生产回填调度入口，可能持续限制无关会话。 | [PrivateMessageBatchStore:62](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L62)、[PrivateMessageBatchStore:1882](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L1882) |
| P2-02 | 源码分析 | 健康快照生成后，Pending 仍为 {10,20}，META 变为 {10,999}。快照有效期内数量检查仍可放行。 | [PrivateMessageBatchStore:1874](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L1874)、[PrivateMessageBatchStore:1952](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L1952) |
| P2-03 | 源码分析 | 内容为空、JSON 损坏或缺 id 时匹配函数返回 true。明确不匹配时调用方又返回 NOT_FOUND，可能误完成或重复创建。 | [PrivateMessageServiceImpl:674](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L674)、[PrivateMessageServiceImpl:698](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L698) |

审核基线采用 JDK 17，`mvn -o test` 退出码 0，平台 135、网关 19，共 154 通过，含真实 Redis 12 + 2 项。`node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs` 退出码 0，28 通过。两组失败、错误及跳过均为 0。未验证真实数据库迁移、Kafka 端到端、线上切换和集群故障。

<a id="fix4-results"></a>

### 第四轮复测记录

**2026-12-27 · 五批整改（P4-FIX4-01 ～ P4-FIX4-05，共 4 项 P1 + 3 项 P2）已完成先复现再修复、隔离 Redis 5.0.14.1 真实 Lua 正式回归及全模块 Maven + 双端 Node 回归（待独立复审）。P4-08、P4-12 继续暂缓。**

#### 一、五批整改落点与复现前后对照

| 批次 | 问题编号 | 修改文件与核心落点 | 复现与修复对照 |
| --- | --- | --- | --- |
| P4-FIX4-01 | P1-01 | [IMForceLogoutInfo.java](../../im-common/src/main/java/com/bx/imcommon/model/IMForceLogoutInfo.java)、[IMSender.java](../../im-client/src/main/java/com/bx/imclient/sender/IMSender.java)、[LoginProcessor.java](../../im-server/src/main/java/com/bx/imserver/netty/processor/LoginProcessor.java)、[ForceLogoutProcessor.java](../../im-server/src/main/java/com/bx/imserver/netty/processor/ForceLogoutProcessor.java)：新增 `targetConnGen` 与 `adminCommand` 显式区分登录互踢与管理员强制下线；登录跨网关互踢携带原子登记脚本返回的 `prevConnGen`（缺失时拒绝发无目标踢线）；消费端对登录互踢强制校验非空 `targetConnGen` 并核对目标 Channel 实例完整代次后再关闭（含同实例重复消费幂等保护），旧互踢缺代次拒绝误踢并记录告警；管理员 `BANNED`/`UNREG`（含旧版不传 `adminCommand`）保留原下线语义。 | 修复前复现（隔离 Redis）：`P4Fix3ConnectionRoutingRealRedisTest.p4fix4_01_p101_*` A→B→A 重登后 B 延迟踢线错误关闭最新连接 `chA2`（`isOpen()` 为 `false`）。修复后：4/4 实测通过，延迟互踢与空 `devId`/重复消费均不伤 `chA2`，缺 `targetConnGen` 旧互踢被拒，匹配代次正常关闭目标 Channel，新/旧管理员下线均正常关闭活跃连接。 |
| P4-FIX4-02 | P1-02、P1-03 | [RedisKey.java](../../im-platform/src/main/java/com/bx/implatform/contant/RedisKey.java)、[DeliveryAckTracker.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java)：`CLAIM_DUE` 领取前验证全部键类型（隔离目标类型错误时拒绝并保留源），缺 META/非法成员/损坏 META 原子写入 `IM_DELIVERY_ACK_MIGRATION_ANOMALIES`（保留成员、原到期值与原因，重复隔离幂等），核实 `HEXISTS` 后移出热队列并循环跳过队首异常避免阻塞后页；`ACK_BATCH` 同步清理隔离异常记录；新增 `recoverIsolatedAnomaly` 人工核对原子恢复；`CLAIM_DUE` 与 `MIGRATE_LEGACY_BATCH` 共用逻辑身份与 `max(attempt)` 归并规则，跨页未核清旧队返回 `__DEFERRED_LEGACY_RECONCILE__` 暂缓补推，活跃租约保留令牌与截止时间同时合并更高 `attempt`，`RECORD_RETRY_DISPATCH` 校验旧队核清与合并后上限（达上限 `-4` 直接原子终结并单次触发 App 兜底）。 | 修复前复现（隔离 Redis）：`WAIT_V2` 孤立 `1:2:3` 领取后数量归 0 且无异常记录；旧队 `4:5:6:1` 与 `4:5:6:8` 领取后丢失 `attempt=8`。修复后：`P4Fix2RealRedisLuaTest.p4fix4_02_p102_p103_*` 实测键类型异常保留源、队首 3 条异常不阻塞后页有效任务、重复隔离保原到期值、ACK 先/后到无残留、人工恢复成功；乱序（1→8、8→1）、跨页（含未来 score 5000 延迟合并）、活跃租约合并 `attempt=8` 阻止补推且单次离线兜底及 Web/App 独立计次全部通过。 |
| P4-FIX4-03 | P1-04 | [RedisKey.java](../../im-platform/src/main/java/com/bx/implatform/contant/RedisKey.java)、[DeliveryAckTracker.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java)：新增 `IM_DELIVERY_ACK_EXPORT_META`，`EXPORT_V2_TO_LEGACY_BATCH` 导出时原子保存来源 `v2_export`、次数、创建时间、完整连接代次及截止时间（兼容四段式旧成员）；检测与非同源旧队记录或不同代次导出记录的来源冲突并隔离保留双方；`MIGRATE_LEGACY_BATCH` 与 `CLAIM_DUE` 均核对 `LEGACY_CONFIRMED` 所属代次，新连接（如 `v3_2_1_new > old`）不吞任务、同/旧连接或 `cancelled` 不复活、不可排序代次隔离为 `ambiguous_confirmed`；`reclaimLegacyConfirmedIfDrained` 核实旧队与导出元数据均为空后才回收；`auditAckQueues` 增加 `exportMetaCount` 与 `connGensByMember` 供逐终端对账。 | 修复前复现（隔离 Redis）：`LEGACY_CONFIRMED["7:8:9"]="old\|1000"` 下，`v3_2_1_new` 导出 `7:8:9:0` 后重迁入被误跳过（`moved=0, skippedConfirmed=1`）。修复后：`P4Fix2RealRedisLuaTest.p4fix4_03_p104_*` 实测往返对账（成员/代次/次数/到期值）100% 一致，旧确认不复活旧任务、中断导出重跑与重复迁入幂等、来源冲突与不可排序代次均隔离保留、排空后方允许回收兼容确认表。 |
| P4-FIX4-04 | P2-01、P2-02 | [RedisKey.java](../../im-platform/src/main/java/com/bx/implatform/contant/RedisKey.java)、[PrivateMessageBatchStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java)、[ReadPositionStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java)、[PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java)：新增原子索引版本号 `IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION`（写入、刷盘、隔离、回放、回填及残留清理均原子 `INCR`）、按方向缺口表 `IM_PRIVATE_MESSAGE_PENDING_DIR_GAPS`、持久化分步核查状态与多实例互斥锁（`SET NX PX` + 令牌校验释放）；接入 `@Scheduled` 后台有界核查 `scheduledBackfillAndVerifyPendingIndexes` / `runBoundedPendingIndexCheck`，核查前后版本一致才通过 Lua 原子发布快照，读取时核对版本与 `pendingCount` 并对关键范围（头 32 + 尾 32 + 目标上界邻域 32）做成员核对防绕过版本篡改；提供滚动升级禁用不可信快照开关；可定位方向缺口仅拦截对应方向，未知归属缺口保守拦截所有会话。 | 修复前复现（隔离 Redis）：健康快照生成后等量替换 `META={10,999}` 在 30s TTL 内仍被放行（`hasUnindexedLegacyPending()` 返回 `false`）。修复后：`P4Fix2RealRedisLuaTest.p4fix4_04_p201_p202_*` 实测快照后等量替换立即失效并截断至 19、方向索引缺失仅阻塞 `1:2` 而无关 `3:4` 正常推进、核查期间并发写入拒绝发布旧快照、禁用开关不发快照、2001 条完整积压经多实例互斥与任务重启续跑发布快照后无关会话 `30:40` 恢复推进、快照过期后再次核查恢复。 |
| P4-FIX4-05 | P2-03 | [PrivateMessageBatchStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java)、[PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java)：新增严格身份校验 `validateIdentityStrict` 与 `verifyRecallNoticeIdentity`，统一核对会话、发送者、类型、`localId` 与 JSON 正文原消息 `id`；穿透覆盖幂等缓存（空/不匹配哈希必须查证底层同 ID 合法消息）、Pending（O(1) 与游标扫描）、DLQ（O(1) 与回退扫描）、主表与归档表；空内容、JSON 损坏、缺字段或字段冲突统一返回 `INDETERMINATE`（保留恢复意图并退避，绝不误完成、绝不转 `NOT_FOUND` 重复发号），仅在全层完整查空时才允许发号。 | 修复前复现：`P4Fix2RegressionTest.p4fix4_05_p203_*` 空内容撤回通知误判匹配并提前完成恢复意图（`recovered=1`）。修复后：`P4Fix2RegressionTest.p4fix4_05_p203_*` 与 `P4Fix2RealRedisLuaTest.p4fix4_05_p203_*` 实测缓存哈希冲突、Pending/DLQ 损坏 JSON 与错类型、归档错类型、空内容/坏 JSON/缺 id/错原消息 id 全部返回 `INDETERMINATE`、保留意图退避且 0 发号，恢复合法记录后精确复用原 ID 961 与序号 71 完成恢复。 |

#### 二、第四轮本地验证命令与真实统计（2026-12-27）

| 验证项 | 命令 | 退出码 | 统计与环境限制 |
| --- | --- | --- | --- |
| Java 全模块单测与隔离 Redis Lua 集成 | `$env:JAVA_HOME="D:\DownLoad\Java\JDK17_temurin\jdk-17.0.20+8"; $env:PATH="$env:JAVA_HOME\bin;$env:PATH"; mvn -o test` | `0` | **161 通过 / 0 失败 / 0 错误 / 0 跳过**（`im-platform` 140/140，含 `P4Fix2RealRedisLuaTest` **16/16 实际执行，0 跳过** 与 `P4Fix2RegressionTest` 13/13；`im-server` 21/21，含 `P4Fix3ConnectionRoutingRealRedisTest` **4/4 实际执行，0 跳过**；隔离真实 Redis Lua 共 **20/20**）。测试环境：Temurin JDK 17.0.20、Maven 3.9.16、临时本地隔离 Redis 5.0.14.1（随机端口、无持久化）。 |
| 双端 Web / UniApp 回归 | `node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs` | `0` | **28 通过 / 0 失败 / 0 跳过**（Node v24.17.0）。 |
| Git 空白与格式核查 | `git diff --check HEAD` | `0` | 仅覆盖已跟踪改动，无空白/冲突标记错误；未跟踪文件单独经 `git status --short` 核对。 |
| 知识图谱增量更新 | `graphify update .` | `0` | 已同步第四轮最新源码与测试节点索引。 |
| 未验证范围 | 真实 MySQL 迁移、Kafka 端到端、线上灰度切换、真实多实例故障注入（P4-08）、压测与队列分片实验（P4-12） | — | 按第四轮交付边界暂不执行；上述项待独立测试集群环境验收。 |

以下保留历史记录。

<a id="fix3-review"></a>

## 第三轮独立复审与整改依据

2026-12-27，基于 `f0fbdbcc` 上的未提交工作树。第二轮六批已有实现，复审仍发现 4 项 P1 和 4 项 P2，建议整改后再合并。按[第三轮任务](TASKS.md#fix3-tasks)接手。以下编号属于第三轮，源码行号对应修复前工作树。

| 编号 | 证据 | 触发条件与影响 | 源码 | 批次 |
| --- | --- | --- | --- | --- |
| P1-01 | 隔离 Redis Lua | 领取时间 1001、截止 16001。传 18000 返回 -2，仍传 1001 则返回 1，过期仍可计次。Java 回源后沿用批次时间。 | [DeliveryAckTracker:711](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L711)、[DeliveryAckTracker:833](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L833)、[DeliveryAckTracker:874](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L874) | [01](PLAN.md#fix3-01) |
| P1-02 | 隔离 Redis Lua | 新 META 代次 `2_1_new`，旧 ACK 为 `1700000000000_1_old`，返回创建时间 1001，META 数量降至 0。历史时间戳被当成更新序号。 | [LoginProcessor:110](../../im-server/src/main/java/com/bx/imserver/netty/processor/LoginProcessor.java#L110)、[DeliveryAckTracker:72](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L72)、[DeliveryAckTracker:185](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L185) | [02](PLAN.md#fix3-02) |
| P1-03 | 源码并发分析 | A 分配 1 后暂停，B 分配 2 并完成登记，A 恢复后覆盖 B。分步写入还可能使路由与代次不匹配。心跳与断连需联测。 | [LoginProcessor:128](../../im-server/src/main/java/com/bx/imserver/netty/processor/LoginProcessor.java#L128)、[HeartbeatProcessor:60](../../im-server/src/main/java/com/bx/imserver/netty/processor/HeartbeatProcessor.java#L60)、[IMChannelHandler:118](../../im-server/src/main/java/com/bx/imserver/netty/IMChannelHandler.java#L118) | [02](PLAN.md#fix3-02) |
| P1-04 | 隔离 Redis Lua | 旧成员 `4:5:6:1`，确认 `4:5:6` 返回 -1，旧成员仍在。之后领取得到 `4:5:6`，attempt 为 1，租约至 17001。 | [DeliveryAckTracker:190](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L190)、[DeliveryAckTracker:245](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L245)、[DeliveryAckTracker:521](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L521) | [03](PLAN.md#fix3-03) |
| P2-01 | 源码中断分析 | 写 META 后、写 WAIT_V2 前退出。重跑看到 META 就跳过调度并删除旧任务。反向导出也有多次独立写入。 | [DeliveryAckTracker:647](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L647)、[DeliveryAckTracker:692](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L692) | [03](PLAN.md#fix3-03) |
| P2-02 | 源码分析 | 缓存失效，好友提示仍在 Pending 且排在最近 500 条之外。回源漏查，未获锁也能继续入队，存在重复发号风险。 | [PrivateMessageBatchStore:1285](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L1285)、[PrivateMessageServiceImpl:963](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L963)、[InternalOutboxDispatcher:455](../../im-platform/src/main/java/com/bx/implatform/service/impl/InternalOutboxDispatcher.java#L455) | [04](PLAN.md#fix3-04) |
| P2-03 | 源码分析 | 撤回通知缓存失效后未查 Pending，归档查询异常又返回空。恢复流程可能重复创建通知。 | [PrivateMessageServiceImpl:609](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L609)、[PrivateMessageServiceImpl:640](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L640)、[PrivateMessageBatchStore:1362](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L1362) | [04](PLAN.md#fix3-04) |
| P2-04 | 源码分析 | 回填总从第 0 项读取，首页长期不移除会阻塞后页。等量但成员不同的 META 可能使同步和已读漏判。 | [PrivateMessageBatchStore:1443](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L1443)、[PrivateMessageBatchStore:1464](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L1464)、[ReadPositionStore:729](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java#L729) | [04](PLAN.md#fix3-04) |

### 验证边界

- 三次复现均为复审时在临时 Redis 5.0.14.1 执行源码 Lua，使用构造时间，未运行完整网关或真实集群。其余五项仍需转为可重复测试。建议扩展 [P4Fix2RealRedisLuaTest:64](../../im-platform/src/test/java/com/bx/implatform/service/impl/P4Fix2RealRedisLuaTest.java#L64) 和相关服务测试。
- 撤回中断的编码草稿后，JDK 17.0.20、Maven 3.9.16 下重跑 `mvn -o test`，退出码 0。im-platform 127 项（含隔离 Redis 6 项）、im-server 17 项，共 144 通过，失败、错误、跳过均为 0。复审时按任务清单的 Node 命令执行 28 项，退出码 0，失败及跳过均为 0。均为整改前基线。
- 未执行真实 MySQL 迁移、Kafka 端到端、线上切换、真实多实例故障注入、压测及分片实验。

<a id="fix3-results"></a>

### 第三轮复测记录

**2026-12-27 · 四批整改（P4-FIX3-01 ～ P4-FIX3-04，共 4 项 P1 + 4 项 P2）已完成代码修复、真实 Redis 5.0.14.1 Lua 回归验证及全模块 Maven + 双端 Node 回归（待独立复审）。P4-08、P4-12 继续暂缓。**

#### 一、四批整改落点与复现前后对照

| 批次 | 问题编号 | 修改文件与核心落点 | 复现与修复对照 |
| --- | --- | --- | --- |
| P4-FIX3-01 | P1-01 | [DeliveryAckTracker.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java)：`scan()` 改为无参 `processDueTimeouts()`，时间预算改用独立 `System.nanoTime()`；每次 `CLAIM_DUE`、每条 `RECORD_RETRY_DISPATCH` 及 `completeClaimedTask` 前均重新读取注入时钟，领取截止时间与下次重试截止时间分别基于当次读取值计算；拒绝/空值/异常停止发送，耗尽时仅原子终结成功者触发一次 App 离线兜底；同步更新 [DeliveryAckTrackerTest.java](../../im-platform/src/test/java/com/bx/implatform/service/impl/DeliveryAckTrackerTest.java) 与 [P4ReviewFixesTest.java](../../im-platform/src/test/java/com/bx/implatform/service/impl/P4ReviewFixesTest.java) 时钟预期。 | 修复前复现（隔离 Redis）：1001 领取（租约至 16001），回源推进时钟至 18000 无 B 接管，仍沿用 1001 调用 `sendPrivateMessage` 越权补推。修复后：`P4Fix2RealRedisLuaTest.p4fix3_01_p101_*` 实测 18000 与边界 16001 无接管均被拒绝、16000 有效且新截止时间推进至 31000，同批后条超时拒绝、耗尽过期不触发离线兜底、B 接管胜出仅推一次、ACK 先到即停发。 |
| P4-FIX3-02 | P1-02、P1-03 | [ConnectionRoutingScript.java](../../im-server/src/main/java/com/bx/imserver/netty/ConnectionRoutingScript.java)、[LoginProcessor.java](../../im-server/src/main/java/com/bx/imserver/netty/processor/LoginProcessor.java)、[HeartbeatProcessor.java](../../im-server/src/main/java/com/bx/imserver/netty/processor/HeartbeatProcessor.java)、[IMChannelHandler.java](../../im-server/src/main/java/com/bx/imserver/netty/IMChannelHandler.java)、[UserChannelCtxMap.java](../../im-server/src/main/java/com/bx/imserver/netty/UserChannelCtxMap.java)、[DeliveryAckTracker.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java)：新代次统一为显式版本 `v3_{seq}_{serverId}_{channelId}`，移除时间戳回退并在登录登记失败时清理属性、关闭连接且不发 `ONLINE`；登录/心跳/断连改用同 `{userId}` Slot 单次原子 Lua（兼容 `RedisMQTemplate` FastJson 数字解析），本地映射改用 `putChannelCtxIfNewer` 与按实例条件移除；`LUA_COMPARE_GEN` 区分 `v3`、历史时间戳（`>=1e12`）与历史自增序号，不可排序时依据批量读取的权威活跃代次裁决否则返回 `-99` 拒绝覆盖/删除。 | 修复前复现（隔离 Redis）：`2_1_new` 被历史时间戳 ACK `1700000000000_1_old` 误清（META 变 `null`）。修复后：`P4Fix2RealRedisLuaTest.p4fix3_02_p102_*` 实测历史时间戳无法覆盖或清理 `2_1_new` 与 `v3_1_1_chA`，权威代次匹配放行，保留 Web/App 独立重试；`P4Fix3ConnectionRoutingRealRedisTest` 2/2 实测双网关交错登录、TTL 一致、旧心跳不续期、旧断连不删路由/不发 `OFFLINE`、同网关重连互踢、Redis 失败关闭连接。 |
| P4-FIX3-03 | P1-04、P2-01 | [RedisKey.java](../../im-platform/src/main/java/com/bx/implatform/contant/RedisKey.java)、[DeliveryAckTracker.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java)：新增历史确认记录 `IM_DELIVERY_ACK_LEGACY_CONFIRMED` 与迁移异常表 `IM_DELIVERY_ACK_MIGRATION_ANOMALIES`；`ACK_BATCH` 在旧 WAIT 非空时登记逻辑身份（不枚举当前 `maxRetries`），`CLAIM_DUE` 与 `MIGRATE_LEGACY_BATCH` 均先核查确认表防复活且不抑制新连接 `TRACK_BATCH`，旧队清空后经 `reclaimLegacyConfirmedIfDrained()` 回收；迁入 `MIGRATE_LEGACY_BATCH` 与反向导出 `EXPORT_V2_TO_LEGACY_BATCH` 均改为先校验参数与键类型的有界分页原子 Lua，核实目标齐全后删源，修复 META 缺调度、保护活跃租约、保留缺 META/格式异常记录并推进 `nextOffset` 不阻塞下一页，新增 `auditAckQueues` 核对快照。 | 修复前复现（隔离 Redis）：确认 `4:5:6` 后，旧四段 `4:5:6:1` 仍在 `IM_DELIVERY_ACK_WAIT` 并被 `CLAIM_DUE` 复活补推。修复后：`P4Fix2RealRedisLuaTest.p4fix3_03_p104_*` 与 `p4fix3_03_p201_*` 实测 `4:5:6:1` 与超当前上限的 `4:5:6:7` 均不复活、新连接 `v3_2_1_ch2` 正常登记；多页迁入/反向导出跳过队首异常项，合并同终端多 attempt、修复缺调度 META、保护活跃租约、保留缺 META 异常并在租约过期后幂等重导出，审计快照数量与明细一致。 |
| P4-FIX3-04 | P2-02、P2-03、P2-04 | [RedisKey.java](../../im-platform/src/main/java/com/bx/implatform/contant/RedisKey.java)、[PrivateMessageBatchStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java)、[ReadPositionStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java)、[PrivateMessageService.java](../../im-platform/src/main/java/com/bx/implatform/service/PrivateMessageService.java)、[PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java)、[InternalOutboxDispatcher.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/InternalOutboxDispatcher.java)：新增 `IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID` / `IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID` 原子身份索引（落库确认按原 ID 条件清理、毒消息隔离同步迁至 DLQ），发号 Lua 支持原子核实回查锁令牌（`CODE_LOCK_LOST=-4`）；好友提示与撤回通知共用统一三态回查 `lookupExistingByLocalId`（`FOUND`/`NOT_FOUND`/`INDETERMINATE`），覆盖缓存/Pending（O(1) + 突破 500 条稳定游标分页）/DLQ/主表/归档表，拿锁失败、失锁、归档异常均保留 Outbox/撤回恢复意图退避重试，缓存回填对未发布消息严格置 `published=false`；旧 Pending 回填改用跨进程稳定 ID 游标分页 + `BACKFILL_PENDING_INDEX_CAS` 原子校验载荷未变 + 整轮集合差集校验并写入 `IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH`，同步与已读共用核查结果。 | `P4Fix2RealRedisLuaTest.p4fix3_04_p204_*` 实测等量不同成员（`{10,20}` vs `{10,999}`）被同步与已读共同检出且准确截断至 19；1000 条旧 Pending（每页 200、首页常驻、含损坏项 50 与并发刷盘 405）跨实例续跑完成 999 条回填，405 未重建残留索引，损坏项 50 留存并在清除后恢复健康。`p4fix3_04_p202_p203_*` 与 `P4Fix2RegressionTest` 新增 2 项实测 600 条积压穿透回查、失锁拒绝发号、DLQ 命中、归档失败返回 `INDETERMINATE` 保留恢复意图退避及未发布回填 `published=false`。 |

#### 二、第三轮本地验证命令与真实统计（2026-12-27）

| 验证项 | 命令 | 退出码 | 统计与环境限制 |
| --- | --- | --- | --- |
| Java 全模块单测与隔离 Redis Lua 集成 | `$env:JAVA_HOME="D:\DownLoad\Java\JDK17_temurin\jdk-17.0.20+8"; $env:PATH="$env:JAVA_HOME\bin;$env:PATH"; mvn -o test` | `0` | **154 通过 / 0 失败 / 0 错误 / 0 跳过**（`im-platform` 135/135，含 `P4Fix2RealRedisLuaTest` **12/12 实际执行，0 跳过** 与 `P4Fix2RegressionTest` 12/12；`im-server` 19/19，含 `P4Fix3ConnectionRoutingRealRedisTest` **2/2 实际执行，0 跳过**）。测试环境：Temurin JDK 17.0.20、Maven 3.9.16、临时本地隔离 Redis 5.0.14.1（随机端口、无持久化）。 |
| 双端 Web / UniApp 回归 | `node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs` | `0` | **28 通过 / 0 失败 / 0 跳过**（Node v24.17.0）。 |
| Git 空白与格式核查 | `git diff --check HEAD` | `0` | 仅覆盖已跟踪改动，无空白/冲突标记错误；新增未跟踪文件单独经 `git status --short` 核对。 |
| 知识图谱增量更新 | `graphify update .` | `0` | 已同步最新源码与测试节点索引。 |
| 未验证范围 | 真实 MySQL 迁移、Kafka 端到端、线上灰度切换、真实多实例故障注入（P4-08）、压测与队列分片实验（P4-12） | — | 按第三轮交付边界暂不执行；上述项待独立测试集群环境验收。 |

以下保留前两轮历史记录。

## P4.0 ～ P4.3 私聊链路整改方案

**2026-12-27 · Codex 独立审查 · 需整改后复审**

审查基于 `f0fbdbcc` 上的未提交工作树，覆盖 44 个已跟踪变更文件和 14 个新增文件。共 16 项问题，其中 P0 阻断 1 项、P1 高优先级 10 项、P2 中优先级 5 项。**首轮审查当时全部待修复、待复测**。以下故障时序来自源码审查，实际集群结果待补。

对照 [需求与十项验收要求](REQUIREMENTS.md)、[技术方案](PLAN.md) 和 [原任务清单](TASKS.md)。`P4-FIX-01` 至 `P4-FIX-06` 为本次审查建议的整改批次，保留原任务编号。建议先恢复默认配置启动，再修复投递、同步、好友事件和 ACK，最后验证升级兼容与监控。完成针对性回归后执行 P4-08 和 P4-12，暂缓合并和暂存队列分片。

## 测试

| 2026-12-27 审查时的验证 | 命令或证据 | 结果与限制 |
| --- | --- | --- |
| Git 差异检查 | `git diff --check HEAD` | 退出码 0。仅覆盖已跟踪差异。 |
| Web / UniApp 本地测试 | `node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs` | 退出码 0，24 通过、0 失败、0 跳过。其中 [messageResend.test.mjs:10](../../im-web/tests/messageResend.test.mjs#L10) 的 4 项仅匹配源码文本，未运行 Vue 组件。 |
| Java 单测与 Spring 启动 | [编码阶段记录](TASKS.md) | 编码阶段报告 Java 85 项通过。独立审查未重跑 Maven，也未启动 Spring，默认配置启动问题为静态判定。 |
| P4-08 / P4-12 | 真实多实例故障注入与 A/B 压测 | 未执行。尚无真实集群结果、性能收益或分片结论。 |

现有 [FriendOutboxTest.java:84](../../im-platform/src/test/java/com/bx/implatform/service/impl/FriendOutboxTest.java#L84) 通过 Mock Mapper 和手动调用 `afterCommit` 模拟提交，未验证真实事务回滚。[DeliveryAckTrackerTest.java:77](../../im-platform/src/test/java/com/bx/implatform/service/impl/DeliveryAckTrackerTest.java#L77) 直接传入非空连接代次并预设 Lua 返回值，未覆盖生产登记路径。整改后应补充真实 Spring 事务、Redis 脚本及双端行为测试。

## 审查

下表按整改批次列出源码位置、触发条件、影响和验收标准。行号对应审查时的工作树。复测通过后，在末列附上修复版本和测试记录链接。

### P4-FIX-01　恢复默认配置启动与基础建库（P4-06）

| 编号 | 触发条件与影响 | 整改方案 | 验收与复测 |
| --- | --- | --- | --- |
| P0-01 | [application.yml:169](../../im-platform/src/main/resources/application.yml#L169) 默认关闭开放平台。[OpenPlatformConfig.java:14](../../im-platform/src/main/java/com/bx/implatform/open/config/OpenPlatformConfig.java#L14) 随之停用，[IMPlatformApp.java:15](../../im-platform/src/main/java/com/bx/implatform/IMPlatformApp.java#L15) 未扫描开放平台 Mapper，[InternalOutboxDispatcher.java:96](../../im-platform/src/main/java/com/bx/implatform/service/impl/InternalOutboxDispatcher.java#L96) 却强依赖 `OpenWebhookOutboxMapper`，导致默认配置缺少 Bean。仅用 [im-platform.sql:1](../../db/im-platform.sql#L1) 建库还会缺少 Outbox 表。 | 单独无条件注册共享 Mapper，保持外部 Webhook 开关独立。将 [v_open_1.0.sql:50](../../db/更新脚本/v_open_1.0.sql#L50) 的 Outbox 表及租约字段、索引纳入基础建库与兼容升级脚本，避免重复建表和重复注册。 | 待复测。新库和升级库分别在开关开启、关闭时启动，验证好友增删、定时扫描及内外事件隔离。 |

### P4-FIX-02　统一投递任务、租约与撤回（P4-02、P4-04、P4-05）

| 编号 | 触发条件与影响 | 整改方案 | 验收与复测 |
| --- | --- | --- | --- |
| P1-01 | [PrivateDeliveryCompensationService.java:418](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L418) 重试耗尽和 [载荷解析失败](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L344) 均调用成功清理逻辑，Kafka 恢复后缺少重放依据。 | 将耗尽或损坏的任务原子转入可重放的投递死信，保留原载荷、失败目标、次数和原因。按目标记录 Broker 确认，未确认任务不得按成功清理。修正 [PrivateIdempotencyAndDeliveryCompensationTest.java:281](../../im-platform/src/test/java/com/bx/implatform/service/impl/PrivateIdempotencyAndDeliveryCompensationTest.java#L281) 对耗尽即删除的断言。 | 待复测。Kafka 中断超过重试周期，恢复后重放死信，核对未确认目标、正文、原 ID 和序号。 |
| P1-02 | [PrivateMessageServiceImpl.java:331](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L331) 命中 `published=false` 就直接补发，绕过已有租约。重复请求成功后原任务仍可能继续投递。 | 相同载荷复用原消息身份。仅由有效持有者发布，过期任务走统一抢占流程，部分成功时只重试失败目标。 | 待复测。首请求等待 Broker 时并发重发同一 `localId`，只分配一次 ID 和序号，同一租约不并发发布。 |
| P1-03 | [PrivateDeliveryCompensationService.java:101](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L101) 的完成与重新调度脚本在租约缺失时放行旧 Worker。[PrivateDeliveryCompensationService.java:306](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L306) 一次领取 50 条后串行发送，后部任务可能提前过期。 | 完成、续租、重排均校验任务存在、令牌匹配及租约有效，检查脚本返回值。按处理能力领取并在发送前复核租约，逐条隔离异常。 | 待复测。A 超时，B 接管并完成，A 恢复后无法删除、重建或改写任务。慢批次无并发重复放大。 |
| P1-04 | [PrivateMessageServiceImpl.java:421](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L421) 撤回只改暂存与数据库，[PrivateDeliveryCompensationService.java:383](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L383) 仍可能用原始载荷补推正文或生成离线预览。 | 将撤回与原任务取消关联，发送前复核最新状态，阻止旧 Worker 恢复原任务。撤回事件也要可恢复投递，已在途消息由接收端按消息 ID 和撤回状态去重。 | 待复测。部分节点失败后撤回，再恢复 Kafka，核对双端聊天记录与离线预览均不重新展示正文。 |

### P4-FIX-03　保护同步缺口与方向级已读边界（P4-03）

| 编号 | 触发条件与影响 | 整改方案 | 验收与复测 |
| --- | --- | --- | --- |
| P1-05 | [PrivateMessageServiceImpl.java:725](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L725) 的基线查询与 [PrivateMessageServiceImpl.java:804](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L804) 的缺口判断没有核对 DLQ。毒消息退出 Pending 后可能被确认为 `skipRanges`，[messageReorder.ts:453](../../im-web/src/utils/messageReorder.ts#L453) 和 [messageReorder.js:325](../../im-uniapp/common/messageReorder.js#L325) 会推进连续游标，重放后仍缺消息。 | 按 `convKey + seqNo` 索引未解决缺口。基线与增量同步均不得越过缺口或将其列入跳过区间，受影响范围返回 `confirmed=false`。重放落库后解除阻塞并核对最新已读位置。 | 待复测。100、102 正常，101 入 DLQ。双端先同步再重放，最终顺序完整、无重复、未读数不反弹，其他会话可正常推进。 |
| P1-06 | [PrivateMessageBatchStore.java:839](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L839) 先清全局 Pending 再清方向索引，[PrivateMessageBatchStore.java:925](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L925) 重放也分步清理。中途崩溃会留下永久阻塞 [ReadPositionStore.java:492](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java#L492) 的旧 ID。损坏 JSON 还可能无法还原方向。 | 为消息 ID 保留可独立读取的方向和序号。落库确认、隔离、重放各用 Lua 原子维护主记录及相关索引。增加残留索引核查，确认落库后才能解除缺口。 | 待复测。在数据库提交后、Redis 清理前强制终止进程，重启后索引收敛。覆盖损坏 JSON 和重复重放。 |

### P4-FIX-04　确保好友事件保序和提示消息幂等（P4-06）

| 编号 | 触发条件与影响 | 整改方案 | 验收与复测 |
| --- | --- | --- | --- |
| P1-07 | [InternalOutboxDispatcher.java:294](../../im-platform/src/main/java/com/bx/implatform/service/impl/InternalOutboxDispatcher.java#L294) 只在全局最早 50 条未完成事件中匹配会话。其他会话积压时，同一好友的删除可能先于添加，`friendVersion` 未用于防止旧事件覆盖新状态。 | 为内部事件增加可索引的会话键，回填存量内部事件。在数据库按会话判断前序未完成事件并抢占，消费端按关系版本拒绝倒退。保留好友变更和事件写入同一事务。 | 待复测。积压至少 50 条无关事件后连续添加、删除同一好友，故障重试后双端最终状态与数据库一致。 |
| P1-08 | [InternalOutboxDispatcher.java:430](../../im-platform/src/main/java/com/bx/implatform/service/impl/InternalOutboxDispatcher.java#L430) 先保存提示再单独登记幂等记录。两步之间崩溃会在 Outbox 重放时重复发号。 | 使用 `eventId` 作为稳定 `localId`，复用发号、暂存和幂等登记的原子脚本。控制事件携带事件标识和版本，重复消费不产生第二条提示。 | 待复测。提示暂存成功后终止进程，租约回收重放后核对同一事件只有一条业务提示和一个序号。 |

### P4-FIX-05　补齐终端 ACK 连接代次和重试上限（P4-07）

| 编号 | 触发条件与影响 | 整改方案 | 验收与复测 |
| --- | --- | --- | --- |
| P1-09 | [LoginProcessor.java:103](../../im-server/src/main/java/com/bx/imserver/netty/processor/LoginProcessor.java#L103) 生成连接代次，[PrivateMessageListener.java:55](../../im-platform/src/main/java/com/bx/implatform/listener/PrivateMessageListener.java#L55) 登记时却传空串，[DeliveryAckTracker.java:119](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L119) 跳过代次比较。近期 ACK 去重也未区分连接，旧连接回执可能清掉新任务。 | 网关按实际写入的 Channel 为每个终端回传 `connGen`。登记、清理和近期去重统一核对连接身份，兼容 ACK 先于写结果到达的情况。DB 保留消息级状态。 | 待复测。App 重连后注入旧连接迟到 ACK，不能清理新任务。Web ACK 只清 Web，覆盖同毫秒重连和批量 ACK。 |
| P1-10 | [DeliveryAckTracker.java:81](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L81) 依赖回传结果递增次数。[DeliveryAckTracker.java:481](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L481) 补推失败或回传丢失时，重试可能无上限，单条异常还会中断批次。 | 发起实际补推时原子登记尝试次数，重复结果不重复计数。按任务隔离异常，明确成功、离线和耗尽后的清理条件，App 耗尽后执行幂等离线兜底。 | 待复测。丢弃回传、模拟离线和单条发送失败，确认重试有界、其他任务继续。Web 已使 DB 变为 `DELIVERED` 时，App 仍可补推。 |

### P4-FIX-06　回执、升级兼容、双端恢复与监控（P4-00、P4-03、P4-07、P4-09 ～ P4-11）

| 编号 | 触发条件与影响 | 整改方案 | 验收与复测 |
| --- | --- | --- | --- |
| P2-01 | [ReadPositionStore.java:159](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java#L159) 每次先用 `HKEYS` 全量读取，再限取 200 条，回执积压会增加 Redis 阻塞时间。 | 按方向合并最大水位，通过有界调度集合领取，限制单次脚本工作量。 | 待复测。递增积压量，记录 Lua P99、单批处理量与积压消化速度。 |
| P2-02 | [ReadPositionStore.java:166](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java#L166) 出队即删除，[PrivateMessageServiceImpl.java:601](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L601) 串行投递。单条失败或进程崩溃可能丢失整批未发回执。 | 领取后保留待确认状态，成功再确认，失败或超时按最大水位合并重排，逐条处理异常。 | 待复测。首条发送失败和领取后崩溃时，其他方向可继续，恢复后不丢最新水位。 |
| P2-03 | [ReadPositionStore.java:429](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java#L429) 新增 Dirty Set，旧 Hash 记录可能漏刷。[DeliveryAckTracker.java:157](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L157) 会移除缺少 META 的旧四段式 ACK 任务。 | 为存量已读、方向索引和 ACK 制定兼容读取或分批回填方案。混合版本期间隔离不兼容消费者，核对数量和水位后再切换，保留回滚路径。 | 待复测。预置旧数据，执行滚动升级和回滚，验证待确认任务不丢失、脏记录可刷盘、未解决缺口不被跨过。 |
| P2-04 | [HomeView.vue:599](../../im-web/src/views/HomeView.vue#L599) 与 [App.vue:100](../../im-uniapp/App.vue#L100) 只匹配已有会话。首条消息降级可能漏掉新会话。[SlowChannelBackpressureManager.java:421](../../im-server/src/main/java/com/bx/imserver/netty/push/SlowChannelBackpressureManager.java#L421) 可保留 128 个私聊提示，客户端每次最多核对 100 个。 | 对未知对端先补齐会话信息或直接按对端 ID 补拉，分批处理所有提示，保留 WebRTC 和好友控制消息的降级限制。 | 待复测。双端实际运行首条消息降级和 128 个会话恢复场景，逐个核对消息与连续序号。 |
| P2-05 | [PrivateMessageBatchStore.java:396](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L396) 测的是 Redisson 锁等待。[PrivateDeliveryCompensationService.java:227](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L227) 按下次调度时间取队首，不能反映最老创建时间。[PrivateMessageBatchStore.java:587](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L587) 提前返回会漏记 Worker 统计。 | 独立采集 MySQL 锁等待，按创建时间统计最老积压，覆盖忙碌、争锁、失败和空闲路径。观察 [MQPublisher.java:122](../../im-common/src/main/java/com/bx/imcommon/mq/MQPublisher.java#L122) 在 EventLoop 同步序列化大结果的耗时。 | 待复测。用已知创建时间的退避任务、锁竞争、失败批次校验指标，再比较吞吐、延迟与资源开销。 |

## 真实集群验收计划

**以下均未执行。** 场景编号沿用 [REQUIREMENTS.md](REQUIREMENTS.md)。使用隔离测试环境的真实 MySQL、Redis、Kafka 和多实例服务，分别记录故障前、注入中、恢复后的证据。

| 任务与场景 | 故障操作或对照 | 核对结果 |
| --- | --- | --- |
| P4-08 ①②③ | Lua 完成后、Broker 确认后清理前分别 `kill -9`。多实例抢占同一过期任务，再恢复旧 Worker。 | 复用原 ID 和序号，同一租约只有一个持有者。允许重复传输，业务消息只生效一次，旧 Worker 不能复活任务。 |
| P4-08 ④⑤ | 好友事务回滚、提交后崩溃、快速增删。Web 正常 ACK，App 假死或重连。 | 回滚无事件，提交可恢复且保序。按终端核对任务、重试次数及 App 离线兜底。 |
| P4-08 ⑥⑦ | 持续注入单条毒消息，隔离期间双端同步，再修复重放。 | 无关会话正常落库和推进已读，受影响会话不跳过缺口。重放后核对 DB 状态、Redis 水位、双端消息和未读数。 |
| P4-08 ⑧⑨ | 中断 Kafka 直至超过重试周期，期间完成 MySQL 落库，再恢复和重放。 | 核对待投递及死信数量、消化时长、正文完整性和失败目标。单独验证已撤回正文不会再次展示。 |
| P4-08 ⑩ / P4-12 | 相同拓扑、数据规模和负载下，对比 P4.0 基线与整改版本。 | 记录版本、并发、时长、QPS、P50/P95/P99、CPU/GC、Redis 命令数与内存、Lua 耗时、积压量与年龄、批量落库耗时、Worker 利用率、MySQL 锁等待、补偿积压和终端 ACK 延迟。 |

只有实测确认单队列是瓶颈时，再按 `hash(convKey) % N` 比较 1、4、8、16 分片。复测记录需注明日期、版本、环境、命令、退出码、通过/失败/跳过数量、无法执行原因和原始报告路径。保留审查发现，逐项追加修复及复测证据。

---

## 2026-12-27 整改实现与本地验证记录（P4-FIX-01 ～ P4-FIX-06）

**状态：代码整改与本地单测/Spring 装配验证已完成，待独立复审；压测与真实多实例集群故障注入（P4-08 / P4-12）按要求暂不执行。**

### 一、逐项整改落点

| 批次 | 编号 | 已实施修改与核心落点 |
| --- | --- | --- |
| P4-FIX-01 | P0-01 | 将 `OpenWebhookOutboxMapper` 移至基础扫描包 [OpenWebhookOutboxMapper.java](../../im-platform/src/main/java/com/bx/implatform/mapper/OpenWebhookOutboxMapper.java#L1)，保持 `OpenPlatformConfig` 仅控制开放平台 OAuth/Webhook，杜绝默认关闭时缺 Bean 及开启时重复注册；将 `open_webhook_outbox`（含 `conv_key`、`claim_token`、`lease_until` 及索引）补入 [im-platform.sql](../../db/im-platform.sql#L194)、[v_open_1.0.sql](../../db/更新脚本/v_open_1.0.sql#L50) 并新增幂等升级/回填脚本 [v_4.8_outbox_base_and_conv_key.sql](../../db/更新脚本/v_4.8_outbox_base_and_conv_key.sql#L1)。 |
| P4-FIX-02 | P1-01 | [PrivateDeliveryCompensationService.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L220) 重试耗尽与载荷解析失败改用 `MOVE_TO_DELIVERY_DLQ` 原子转入可重放投递死信 `IM_PRIVATE_DELIVERY_DLQ`（保留原载荷、失败目标、确认目标、次数与原因），新增 `listDeliveryDlq` / `replayDeliveryDlq` / `replayAllDeliveryDlq` 与 `im.private.delivery.dlq.count` 指标；修正单测断言。 |
| P4-FIX-02 | P1-02 | [PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L317) 幂等命中 `published=false` 时禁止绕过租约重发，改走 [tryClaimAndDispatchExpired](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L494)（`CLAIM_SINGLE_EXPIRED_TASK` Lua），活跃租约持有期间直接返回原消息身份不并发发布。 |
| P4-FIX-02 | P1-03 | [COMPLETE_DELIVERY](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L166) / [RESCHEDULE_DELIVERY](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L195) / [VERIFY_AND_RENEW_LEASE](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L139) 均严格校验任务存在、令牌匹配且租约未过期并检查返回值；单批领取限额调整为可配 `claim-batch-size=10`，发送前复核续租并逐条隔离异常。 |
| P4-FIX-02 | P1-04 | [PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L446) 撤回时原子取消原待投递/死信任务与 ACK 任务（`CANCEL_FOR_RECALL`），并将撤回通知本身接入统一可恢复待投递链路；[OfflinePushService.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/OfflinePushService.java#L124) 与补偿发送前双重核对撤回状态；双端 [chat.ts](../../im-web/src/stores/chat.ts#L71) / [chatStore.js](../../im-uniapp/store/chatStore.js#L16) 新增已撤回消息 ID 墓碑防在途原消息回显正文。 |
| P4-FIX-03 | P1-05 | [PrivateMessageBatchStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L963) 新增按会话索引的未解决缺口集合 `IM_PRIVATE_MESSAGE_DLQ_SEQ:{convKey}`；[PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L832) 在基线与增量同步均核对 DLQ 缺口，不将其列入 `skipRanges` 且返回 `confirmed=false`。 |
| P4-FIX-03 | P1-06 | [PrivateMessageBatchStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L276) 新增独立元数据 `IM_PRIVATE_MESSAGE_PENDING_META`，落库确认（`ACK_FLUSHED_ATOMIC`）、毒消息隔离（`ISOLATE_POISON_ATOMIC`）、修复重放（`REPLAY_DLQ_CLEANUP_ATOMIC`）均改为单段 Lua 原子维护；[ReadPositionStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java#L540) 增加残留方向索引核查，仅在 MySQL 确认落库后解除阻塞。 |
| P4-FIX-04 | P1-07 | `open_webhook_outbox` 新增可索引 `conv_key` 字段与 `idx_open_webhook_client_conv_status` 索引，[OpenWebhookOutboxMapper.java](../../im-platform/src/main/java/com/bx/implatform/mapper/OpenWebhookOutboxMapper.java#L31) 实现数据库侧 `claimOrderedByConv` 原子保序抢占；[InternalOutboxDispatcher.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/InternalOutboxDispatcher.java#L252) 携带 `eventId` / `version`，双端 [friend.ts](../../im-web/src/stores/friend.ts#L51) / [friendStore.js](../../im-uniapp/store/friendStore.js#L39) 按版本号拒绝旧事件倒退。 |
| P4-FIX-04 | P1-08 | [PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L756) 新增 `saveMessageIdempotent`，[InternalOutboxDispatcher.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/InternalOutboxDispatcher.java#L415) 以 `eventId` 为固定 `localId` 复用单段 Lua 原子发号、暂存与幂等登记。 |
| P4-FIX-05 | P1-09 | [LoginProcessor.java](../../im-server/src/main/java/com/bx/imserver/netty/processor/LoginProcessor.java#L106) 为 `connGen` 增加单调递增序号支持同毫秒重连判新旧；[PrivateMessageProcessor.java](../../im-server/src/main/java/com/bx/imserver/netty/processor/PrivateMessageProcessor.java#L106) -> [MessageListenerMulticaster.java](../../im-client/src/main/java/com/bx/imclient/listener/MessageListenerMulticaster.java#L34) -> [PrivateMessageListener.java](../../im-platform/src/main/java/com/bx/implatform/listener/PrivateMessageListener.java#L52) 全链路回传实际写入 Channel 的 `connGen`；[DeliveryAckTracker.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L75) 登记、清理与近期去重桶统一按连接身份核对。 |
| P4-FIX-05 | P1-10 | [DeliveryAckTracker.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L229) 新增 `RECORD_RETRY_DISPATCH` 在发起实际补推时原子递增尝试次数（重复回调不重复计数），逐条隔离发送异常，终端离线时经 `onTerminalOffline` 清理等待任务，App 重试耗尽后走幂等离线推送兜底。 |
| P4-FIX-06 | P2-01 / P2-02 | [ReadPositionStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java#L156) 废弃回执 `HKEYS` 全量扫描，改用有界 ZSet `IM_PRIVATE_RECEIPT_QUEUE` + 租约 `IM_PRIVATE_RECEIPT_INFLIGHT` 领取与确认/重排；[PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L679) 逐条隔离异常，发送成功后 ACK、失败 NACK 保留最新最大水位。 |
| P4-FIX-06 | P2-03 | [ReadPositionStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java#L502) 增加有界 `HSCAN` 回填旧版 `IM_PRIVATE_READED_DIRTY` 存量记录；[DeliveryAckTracker.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L194) `CLAIM_DUE` 原地迁移旧四段式 `msgId:userId:terminal:attempt` 任务不丢失。 |
| P4-FIX-06 | P2-04 | [HomeView.vue](../../im-web/src/views/HomeView.vue#L600) 与 [App.vue](../../im-uniapp/App.vue#L92) 在 `cmd=8` 收到未知对端时先补齐会话再核对补拉；[messageReorder.ts](../../im-web/src/utils/messageReorder.ts#L887) 与 [messageReorder.js](../../im-uniapp/common/messageReorder.js#L731) 将 `verifyTails` 改为每批 100 条分批请求，完整覆盖 128+ 降级提示。 |
| P4-FIX-06 | P2-05 | [PrivateDeliveryCompensationService.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L384) 通过 `IM_PRIVATE_DELIVERY_CREATED` 按真实创建时间统计最老积压；[PrivateMessageBatchStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L607) 统一在 `finally` 结算 Worker 利用率并新增独立 MySQL 批量 INSERT 耗时与 `Innodb_row_lock_waits/time` 增量采样；[MQPublisher.java](../../im-common/src/main/java/com/bx/imcommon/mq/MQPublisher.java#L121) 新增调用线程/EventLoop 序列化耗时与字节数指标。 |

### 二、本地验证命令与真实结果（2026-12-27）

| 验证项 | 执行命令 | 退出码 | 结果与限制 |
| --- | --- | --- | --- |
| Java 全模块单测与 Spring 装配/事务回调验证 | `$env:JAVA_HOME="D:\DownLoad\Java\JDK17_temurin\jdk-17.0.20+8"; $env:PATH="$env:JAVA_HOME\bin;$env:PATH"; mvn -o test` | `0` | **128 通过 / 0 失败 / 0 错误 / 0 跳过**（`im-platform` 111/111 含新增 [P4ReviewFixesTest.java](../../im-platform/src/test/java/com/bx/implatform/service/impl/P4ReviewFixesTest.java#L1) 13 项，覆盖 `open-platform.enabled=false/true` 双模式 Spring 装配与`@Transactional` 代理下提交与回滚的回调时机（未验证数据库回滚）；`im-server` 17/17）。限制：未连接外部真实 MySQL / Redis / Kafka 执行 Lua 脚本与 SQL 端到端集成。 |
| Web / UniApp 本地测试 | `node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs` | `0` | **26 通过 / 0 失败 / 0 跳过**（新增 UniApp `MessageReorderCoordinator` 128 会话分 2 批 `fetchTails` 行为测试与 `cmd=8`/好友版本/撤回墓碑检查）。限制：Vue 组件单测仍以源码结构与协调器行为测试为主。 |
| P4-08 / P4-12 真实集群故障注入与压测 | 未执行 | — | 按用户指令本次暂不执行压测与真实集群注入。 |

<a id="fix2-review"></a>

## 第二轮独立复审与整改依据

**2026-12-27 · 需继续整改，暂不建议合并。** 基于 `f0fbdbcc` 上的工作树（62 个修改、1 个删除、17 个未跟踪文件）。首轮 16 项问题中部分修复仍有故障窗口，复审归纳出 8 项 P1 和 4 项 P2。下表记录整改前证据，修复和复测均待执行。按[任务清单](TASKS.md#fix2-tasks)接手，行号对应复审时的代码。

### 验证范围

- 独立复跑首轮表中的 `mvn -o test`（Temurin 17.0.20，Maven 3.9.16）与 Node 三个测试文件，退出码均为 0。Java 128 通过，Node 26 通过，失败、错误和跳过均为 0。`git diff --check HEAD` 退出码 0，仅覆盖已跟踪差异。
- 下表的 Java 验证调用实际业务方法，Mockito 模拟外部依赖。Redis 验证在隔离的 Redis 5.0.14.1 实例执行源码 Lua，时间值为构造的毫秒参数。双端验证在 Node 中提取实际函数执行，未运行完整 Vue 组件。临时验证未纳入仓库，接手时需转成可重复执行的测试。静态风险仍待运行验证。
- 已确认默认开关下共享 Mapper 可装配。隔离 Redis 验证了投递转死信、转死信后拒绝旧重排、恢复载荷，以及回执确认旧水位 7 时保留新水位 9。回归时保留这些行为。
- [装配测试](../../im-platform/src/test/java/com/bx/implatform/service/impl/P4ReviewFixesTest.java#L234)仅覆盖选定上下文，SQL 仅校验文本。[事务管理器](../../im-platform/src/test/java/com/bx/implatform/service/impl/P4ReviewFixesTest.java#L531)的提交和回滚为空实现，仅能验证回调时机。[租约测试](../../im-platform/src/test/java/com/bx/implatform/service/impl/P4ReviewFixesTest.java#L383)预设脚本返回值。尚未验证实际 MySQL 事务与迁移、Kafka 端到端投递或多实例集群。

### 问题、复现与源码

| 复审编号 | 原问题 | 证据 | 触发条件与结果 | 源码 | 方案 |
| --- | --- | --- | --- | --- | --- |
| P1-R01 | P1-05 | Java 方法，模拟存储 | 101 在刷盘时被隔离、102 落库，返回起点 102、`confirmed=true`，跳过 [101,101]。客户端会越过缺口。 | [PrivateMessageServiceImpl.java:833](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L833)、[PrivateMessageServiceImpl.java:850](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L850)、[messageReorder.ts:767](../../im-web/src/utils/messageReorder.ts#L767)、[messageReorder.js:613](../../im-uniapp/common/messageReorder.js#L613) | [P4-FIX2-01](PLAN.md#fix2-01) |
| P1-R02 | P1-06 | Java 方法，模拟存储 | 连续修剪 8 条已落库残留后，第 9 条仍 Pending，目标 15 返回 15，正确上限为 8。 | [ReadPositionStore.java:660](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java#L660) | [P4-FIX2-01](PLAN.md#fix2-01) |
| P1-R03 | P1-04 | Java 方法，模拟入队失败 | 原消息已撤回，首次通知入队抛错。重试返回空 ID 和序号，两次请求累计仅尝试入队一次。 | [PrivateMessageServiceImpl.java:451](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L451)、[PrivateMessageServiceImpl.java:505](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L505)、[PrivateMessageServiceImpl.java:548](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L548) | [P4-FIX2-02](PLAN.md#fix2-02) |
| P1-R08 | P1-04 | 双端函数 | 私聊 7 撤回后收到群聊 7，群聊正文被替换。两类消息使用独立计数器。 | [chat.ts:70](../../im-web/src/stores/chat.ts#L70)、[chat.ts:522](../../im-web/src/stores/chat.ts#L522)、[chatStore.js:466](../../im-uniapp/store/chatStore.js#L466)、[GroupMessageBatchStore.java:143](../../im-platform/src/main/java/com/bx/implatform/service/impl/GroupMessageBatchStore.java#L143)、[PrivateMessageBatchStore.java:194](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java#L194) | [P4-FIX2-02](PLAN.md#fix2-02) |
| P1-R04 | P1-03 | Redis Lua | 租约到期 16001，传入 18000 时拒绝，仍用批次时间 1001 时续租成功，截止时间仍为 16001。 | [PrivateDeliveryCompensationService.java:727](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L727)、[PrivateDeliveryCompensationService.java:799](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L799)、[PrivateMessageServiceImpl.java:387](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java#L387) | [P4-FIX2-03](PLAN.md#fix2-03) |
| P1-R05 | P1-02 | Redis Lua | 失败重排到 6000，清除租约后在 1001 单任务抢占成功，绕过退避。 | [PrivateDeliveryCompensationService.java:110](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L110)、[PrivateDeliveryCompensationService.java:200](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java#L200) | [P4-FIX2-03](PLAN.md#fix2-03) |
| P1-R06 | P1-09 | Redis Lua | 新代次 2000_2_new 登记后旧 ACK 返回 -2。旧结果 1000_1_old 覆盖 META 后旧 ACK 清空任务。同时间同序号不同 Channel 也误清。 | [DeliveryAckTracker.java:85](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L85)、[DeliveryAckTracker.java:140](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L140)、[LoginProcessor.java:106](../../im-server/src/main/java/com/bx/imserver/netty/processor/LoginProcessor.java#L106)、[PrivateMessageListener.java:66](../../im-platform/src/main/java/com/bx/implatform/listener/PrivateMessageListener.java#L66) | [P4-FIX2-04](PLAN.md#fix2-04) |
| P1-R07 | P1-10 | Redis Lua | A 超时后 B 接管计次为 1，A 仍能递增到 2 并改写截止时间。旧离线清理又能删除新连接任务。 | [DeliveryAckTracker.java:182](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L182)、[DeliveryAckTracker.java:223](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L223)、[DeliveryAckTracker.java:426](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L426) | [P4-FIX2-04](PLAN.md#fix2-04) |
| P2-R01 | P1-07 | 双端函数 | 空好友列表先删 v22 再加 v21，双端均得到 `deleted=false`。增量合并也缺少统一版本判断。 | [friend.ts:30](../../im-web/src/stores/friend.ts#L30)、[friend.ts:65](../../im-web/src/stores/friend.ts#L65)、[friendStore.js:52](../../im-uniapp/store/friendStore.js#L52) | [P4-FIX2-05](PLAN.md#fix2-05) |
| P2-R02 | P1-08 | 静态审查 | 提示只查 Redis 幂等记录，TTL 为 86400 秒。长期停机后重放可能再次发号，普通联合索引无法约束重复。 | [InternalOutboxDispatcher.java:425](../../im-platform/src/main/java/com/bx/implatform/service/impl/InternalOutboxDispatcher.java#L425)、[InternalOutboxDispatcher.java:433](../../im-platform/src/main/java/com/bx/implatform/service/impl/InternalOutboxDispatcher.java#L433)、[v_4.7_private_message_local_id_idx.sql:3](../../db/更新脚本/v_4.7_private_message_local_id_idx.sql#L3) | [P4-FIX2-05](PLAN.md#fix2-05) |
| P2-R03 | P2-03 | 静态审查 | 每次从头 HSCAN 并截取 200 个成员。前段长期阻塞时后续成员可能一直漏刷。 | [ReadPositionStore.java:625](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java#L625) | [P4-FIX2-06](PLAN.md#fix2-06) |
| P2-R04 | P2-03 | 新旧源码对照 | `f0fbdbcc` 的 DeliveryAckTracker 第 76～89 行先移除再检查四段格式。旧 OpenWebhookService 第 212～248 行可能误领内部事件并标死信。旧 Pending 缺方向索引。混合部署和直接回滚均有风险。 | [RedisKey.java:187](../../im-platform/src/main/java/com/bx/implatform/contant/RedisKey.java#L187)、[DeliveryAckTracker.java:182](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java#L182)、[OpenWebhookService.java:224](../../im-platform/src/main/java/com/bx/implatform/open/service/OpenWebhookService.java#L224)、[v_4.8_outbox_base_and_conv_key.sql:1](../../db/更新脚本/v_4.8_outbox_base_and_conv_key.sql#L1) | [P4-FIX2-06](PLAN.md#fix2-06) |

<a id="fix2-results"></a>

### 第二轮修复与复测记录

**2026-12-27 · 代码修复、真实 Redis 5.0.14.1 Lua 集成测试、双端运行时行为测试与 Maven 全模块回归已完成（待独立复审）。P4-08、P4-12 继续暂缓。**

#### 一、六批整改落点与验证对照

| 批次 | 问题编号 | 修改文件与核心行为 | 复现前后对比 |
| --- | --- | --- | --- |
| P4-FIX2-01 | P1-R01、P1-R02 | [PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java)、[PrivateMessageBatchStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java)、[ReadPositionStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java)：`syncMessages` 每次 `flushPending()` 后刷新首条可见消息与有界区间首个 DLQ 缺口（`findFirstDlqSeqNoInRange`），统一覆盖基线省略 `fromSeqNo`、空页提前返回、并发重放二次查库及未确认 Pending 保守策略；`computeSafeReadBound` 在清理上限（8）循环结束后继续按剩余最小 Pending ID、DLQ ID 与未补齐元数据的旧版 Pending ID 截断。 | 修复前：刷盘隔离 101 时返回 `syncStartSeqNo=102, confirmed=true` 跳过 101；清理 8 条残留后第 9 条 Pending 仍返回 `safeBound=15`。修复后：`P4Fix2RegressionTest` 与 UniApp `MessageReorderCoordinator` 实测返回 `syncStartSeqNo=101, confirmed=false, skipRanges=[]`，重放后 101、102 各展示一次；`computeSafeReadBound` 截断为 `8`。 |
| P4-FIX2-02 | P1-R03、P1-R08 | [RedisKey.java](../../im-platform/src/main/java/com/bx/implatform/contant/RedisKey.java)、[PrivateMessageBatchStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java)、[PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java)、[chat.ts](../../im-web/src/stores/chat.ts)、[chatStore.js](../../im-uniapp/store/chatStore.js)：不可逆状态更新前登记可扫描恢复意图 `IM_PRIVATE_RECALL_PENDING` / `ZSET`，区分首次撤回时限校验与已授权恢复；重试与后台 `recoverPendingRecalls` 校验原消息确已撤回后幂等取消原任务并查证/补建唯一 `recall_{originalId}` 通知（优先复用 Redis 幂等记录与主表/归档表）；双端 `recalledMessageTips` 统一按 `accountId:convKey:messageId` 隔离并在 `clear()` 清空。 | 修复前：通知入队异常后重试返回空 `id`/`seqNo` 且仅入队一次；私聊撤回 7 导致群聊 7 正文被覆盖。修复后：`P4Fix2RegressionTest` 验证重试成功补建唯一 `(921, 51)`，未改状态意图被后台安全放弃；双端实测私聊 7 与群聊 7、反向场景、同会话迟到正文及换号隔离均通过。 |
| P4-FIX2-03 | P1-R04、P1-R05 | [PrivateDeliveryCompensationService.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateDeliveryCompensationService.java)、[PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java)：引入可注入实时时钟，每条任务发送前与每次状态写入重新获取当前时间；首发、撤回通知与后台补偿共享 `verifyAndRenewLeaseBeforeSend`，空返回/异常/拒绝一律停发；`CLAIM_SINGLE_EXPIRED_TASK` 同一 Lua 内校验未撤回、载荷存在、ZSet 调度存在且 `score <= now` 及无有效租约。 | 修复前：沿用批次起始时间 1001 导致已过期（16001）租约在 18000 仍续租成功；退避至 6000 任务在 1001 被抢占。修复后：`P4Fix2RealRedisLuaTest` 真实 Redis 实测 18000 拒绝续租且不发（保留原过期分数 16001），1001 拒绝抢占、缺调度保守拒绝，6000 四并发仅 1 个抢占成功。 |
| P4-FIX2-04 | P1-R06、P1-R07 | [IMRedisKey.java](../../im-common/src/main/java/com/bx/imcommon/contant/IMRedisKey.java)、[LoginProcessor.java](../../im-server/src/main/java/com/bx/imserver/netty/processor/LoginProcessor.java)、[HeartbeatProcessor.java](../../im-server/src/main/java/com/bx/imserver/netty/processor/HeartbeatProcessor.java)、[IMChannelHandler.java](../../im-server/src/main/java/com/bx/imserver/netty/IMChannelHandler.java)、[PrivateMessageListener.java](../../im-platform/src/main/java/com/bx/implatform/listener/PrivateMessageListener.java)、[DeliveryAckTracker.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java)：登录分配跨网关 Redis 单调代次 `IM_USER_CONN_SEQ` 并记录权威连接 `IM_USER_CONN_GEN`；`TRACK_BATCH` 拒绝旧代次覆盖新连接，`ACK_BATCH` 拒绝旧代次/空代次/同前缀不同 Channel；`CLAIM_DUE` 写入独立 Worker `claimToken\|claimUntilMs`（保留首轮三段式 META 前缀），`RECORD_RETRY_DISPATCH`、`COMPLETE_CLAIMED_TASK` 与 `CLEANUP_OFFLINE` 全部在 Lua 内强制校验领取令牌与连接身份。 | 修复前：旧回调覆盖 META 后旧 ACK 清空任务，同前缀不同 Channel 误清；A 超时后 B 计次 1，A 仍能递增到 2 并改写截止时间，旧离线清理删除新连接任务。修复后：`P4Fix2RealRedisLuaTest` 真实 Redis 实测旧回调/旧 ACK/不同 Channel/空代次全部拦截，过期 A 无法计次、补推或改写截止时间，旧离线回调无法删除新连接任务。 |
| P4-FIX2-05 | P2-R01、P2-R02 | [friend.ts](../../im-web/src/stores/friend.ts)、[friendStore.js](../../im-uniapp/store/friendStore.js)、[FriendServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/FriendServiceImpl.java)、[InternalOutboxDispatcher.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/InternalOutboxDispatcher.java)、[PrivateMessageServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java)、[PrivateMessageBatchStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java)：双端统一 `shouldAcceptFriendUpdate` 规则，空库删除写入墓碑版本，增量 `append`/`pullFriends` 仅持久化已接受记录；好友增删事件拆分 `actorVersion`/`targetVersion`；提示消息在 24h Redis 幂等键过期后加短锁依次回查 Pending、MySQL 主表与归档表（`findExistingByLocalId`），复用原 ID/序号不重复发号。 | 修复前：空库先删 v22 再加 v21 得到 `deleted=false`；好友删除双方向复用 `max(v1,v2)`；24h 缓存失效重放重复发号。修复后：双端运行时测试验证 v22 墓碑拦截 v21 添加与增量同步、允许 v23 恢复；`P4Fix2RegressionTest` 验证双方向独立版本及 24h 过期后复用 `(5555, 77)` 不重发号。 |
| P4-FIX2-06 | P2-R03、P2-R04 | [ReadPositionStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/ReadPositionStore.java)、[DeliveryAckTracker.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/DeliveryAckTracker.java)、[PrivateMessageBatchStore.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java)、[FriendServiceImpl.java](../../im-platform/src/main/java/com/bx/implatform/service/impl/FriendServiceImpl.java)、[v_4.7_private_message_local_id_idx.sql](../../db/更新脚本/v_4.7_private_message_local_id_idx.sql)、[application.yml](../../im-platform/src/main/resources/application.yml)：`BACKFILL_LEGACY_DIRTY_PAGE` 按完整 HSCAN 页回填并持久化跨实例游标 `IM_PRIVATE_READED_DIRTY_BACKFILL_CURSOR`；ACK 启用独立队列 `IM_DELIVERY_ACK_WAIT_V2` 隔离基准版四段式消费者，提供 `migrateLegacyWaitBatch` 与回滚转换 `exportV2ToLegacyWait`；新增 `backfillLegacyPendingIndexes` 补齐旧 Pending 方向/序号元数据并保留损坏记录待核查；`v_4.7` 改为检查 `information_schema.STATISTICS` 的幂等脚本；好友 Outbox 增加 `im.message.internal-outbox.enabled` 切换开关。 | 修复前：旧脏 Hash 每次从头截断 200 项；新旧 ACK 共用 `IM_DELIVERY_ACK_WAIT` 导致基准版误删；`v_4.7` 在新库重复执行报错。修复后：`P4Fix2RealRedisLuaTest` 实测 450 项跨 2 页且跨实例续跑 100% 回填；ACK 迁移前后 2→2 条（保留 attempt=1、到期 80000）及回滚导出 2→2 条四段式均核对一致；旧 Pending 2 条扫描后 1 条补齐索引、1 条损坏保留原载荷。 |

#### 二、第二轮实测命令与结果（2026-12-27）

| 验证项 | 执行命令 | 退出码 | 结果与限制 |
| --- | --- | --- | --- |
| Maven 全模块单测 + 隔离 Redis 5.0.14.1 真实 Lua 集成测试 | `$env:JAVA_HOME="D:\DownLoad\Java\JDK17_temurin\jdk-17.0.20+8"; $env:PATH="$env:JAVA_HOME\bin;$env:PATH"; mvn -o test` | `0` | **144 通过 / 0 失败 / 0 错误 / 0 跳过**（`im-platform` 127/127，含新增 [P4Fix2RealRedisLuaTest.java](../../im-platform/src/test/java/com/bx/implatform/service/impl/P4Fix2RealRedisLuaTest.java) 6 项在临时隔离 Redis 5.0.14.1 实例通过 Redisson 执行真实 Lua，以及 [P4Fix2RegressionTest.java](../../im-platform/src/test/java/com/bx/implatform/service/impl/P4Fix2RegressionTest.java) 10 项；`im-server` 17/17）。 |
| Web / UniApp 双端行为与协调器测试 | `node --test im-web/tests/messageReorder.test.mjs im-web/tests/shardedCacheAndMetrics.test.mjs im-web/tests/messageResend.test.mjs` | `0` | **28 通过 / 0 失败 / 0 跳过**（编译并直接执行 `chat.ts`、`chatStore.js`、`friend.ts`、`friendStore.js` 真实逻辑及 `MessageReorderCoordinator` DLQ 缺口阻塞与重放恢复）。 |
| Git 差异格式检查 | `git diff --check HEAD` | `0` | 无空白/冲突标记问题（仅覆盖已跟踪改动）。 |
| Graphify 代码知识图谱更新 | `graphify update .` | `0` | 增量更新 AST 索引。 |
| 未执行项（环境限制与用户范围） | 真实 MySQL 事务回滚及 `v_4.7`/`v_4.8` SQL 迁移执行、Kafka 端到端投递、P4-08 真实多实例故障注入、P4-12 压测与分片实验 | 未执行 | 本地未挂载独立 MySQL/Kafka 测试库；P4-08/P4-12 按用户要求暂缓。好友 `addFriend/delFriend` 真实数据库提交与回滚、线上 DDL 幂等执行仍待隔离 MySQL 环境验证。 |
