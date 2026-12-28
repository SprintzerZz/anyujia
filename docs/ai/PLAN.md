# 技术方案

## P5 私聊性能与架构收敛（2026-12-27）

本节取代下文旧版 ACK 迁移与回滚方案。只使用 WAIT_V2、META、近期确认桶及 V2 异常记录，不再读取或写入旧队列。不自动清理任何旧数据。

- 首发续租脚本检查撤回标记和暂存状态。已刷盘或无法解析时保留原回源检查。多个网关按原路由顺序提交，共享一次 Kafka 确认等待预算。超时只表示结果未知，可能发生重复投递，仍依赖幂等及终端 ACK。
- 同一入队脚本增加收发用户的临时有序集合与范围计数，刷盘确认或隔离时同步移除。历史和合同证据只刷会话两个方向，离线按当前用户和固定 ID 上界处理。后台与前台仍共用每批最多 500 条的落库锁，单次大范围请求可有多批。
- 已读在一个 Lua 中核对全局数量、META 数量、方向数量和方向最小 Pending/DLQ。可信时不扫描全局成员。异常时保留有界核查并复核版本，前台不修复或发布健康快照。后台持锁按页补回缺失的方向及用户索引。计数与成员同时被篡改且数量不变时，单靠快路径无法证明集合相等。
- 新索引要求同版本写入，未实现旧数据转换。发布前如部署前提变化，先核对暂存与 ACK 数据，不能直接混跑。

## 第五轮整改方案（已实施，待复审）

参见[交付边界](REQUIREMENTS.md#fix5-scope)与[复审证据](REVIEW.md#fix5-review)。以下为原定方案，具体 Redis 数据结构以兼容性验证结果为准。

<a id="fix5-01"></a>

### P4-FIX5-01　ACK 人工恢复（P1-01）

区分孤立调度与导出诊断。仅允许恢复经核实的孤立记录，拒绝 active_lease、来源冲突及未识别原因。给异常记录分配唯一标识，恢复时在同一 Lua 内核对标识、当前 WAIT_V2、META、旧队来源和确认状态。有有效任务或租约、已确认或取消、预算及代次无法核实时，拒绝写入并返回原因。保存成功后只清理本次匹配的异常。

用真实 Lua 复现活跃租约被覆盖。再覆盖审核后新任务到达、ACK 先到、重复恢复和异常记录被替换。拒绝时原任务各字段不变，合法恢复只入队一次，次数与代次不得倒退。

<a id="fix5-02"></a>

### P4-FIX5-02　旧版重试后的迁移往返（P1-02）

保留旧队四段式格式，按消息、用户、终端建立稳定来源关联，另存导出批次、完整代次、初始次数和截止时间。迁入与到期领取共用判定。精确成员失配时追溯稳定来源，只有来源唯一且代次匹配才应用确认。多来源、缺失或不可判定时保留证据并隔离。归并同一任务的最大次数，保留旧端重试产生的有效退避时间。兼容已有 EXPORT_META，禁止仅凭旧确认删除来源存疑的任务。

切换前暂停相关写入和扫描，核清租约。旧端恢复消费后，验证重试一次、多次、旧端确认、跨页、重复迁入和中断续跑。分别走主动迁入与到期领取，逐终端核对两队、确认、异常和来源。未确认的新任务恰好保留一份，已确认任务不复活。对账不符时暂停切换，保留源记录，核清后再回收兼容数据。

<a id="fix5-03"></a>

### P4-FIX5-03　持续写入下的 Pending 核查（P2-01）

每轮固定最大 ID，持久化上界、游标和变更进度。新增高位消息按正常写入原子维护索引，已扫描区间的补写、刷盘、隔离及回放记录受影响范围，分页复核。发布时原子检查锁所有权、核查进度与变更覆盖范围，禁止直接忽略版本变化。只复用仍有完整性依据的已核实范围，未核实部分保守限制推进。

构造 2001 条完整积压，每页之间都插入并刷盘，断言游标前进且本轮可以完成。覆盖核查耗时超过快照 TTL、进程重启、锁过期接管、低位回放及发布前并发变更。验证旧执行者不能覆盖新进度，无关会话可恢复推进。

<a id="fix5-04"></a>

### P4-FIX5-04　推进区间完整性与方向隔离（P2-02）

复用 03 的核查进度。抽样用于发现异常，已读和同步推进须有区间完整性依据。旧端混写或存在绕过版本的改动时，从权威 Pending 集合分段核对成员与方向，单次预算不足时仅推进至连续核实边界。方向明确时仅限制关联方向，未知归属从最早缺口保守拦截。批量读取可用 Pipeline 或有界 Lua，发布前复核并发变化。

复现中段等量替换，断言相关已读上界不超过 999，同步不越过缺口。另测仅删除其他方向索引、未知归属、修复后恢复推进。记录每页 Redis 调用次数，避免逐成员串行往返。

<a id="fix5-05"></a>

### P4-FIX5-05　撤回通知身份与序号（P2-03）

先读取 JSON 原始值，按协议接受正整数及兼容的规范十进制整数字符串，精确检查 Long 范围。拒绝小数、布尔值、溢出和非规范输入。核对会话双方、类型、localId、原消息 ID、通知 ID 与正序号。缓存、Pending、DLQ、主表和归档统一执行。证据不足返回 INDETERMINATE，保留意图并退避，禁止写入零序号或重复发号。

验证 42.9 不匹配 42，补充空值、超界、错误收件人和缺序号。异常时不完成恢复，不分配新 ID。修复后复用原 ID 和序号，合法历史格式继续可读。

<a id="fix5-06"></a>

### P4-FIX5-06　群聊 FIFO 间歇性失败（T-01）

核对最后一次写入回调、队列出队、目标计数及字节计数释放顺序。用可控事件循环或完成信号固定时序。若测试提前观察，等待明确的清理完成信号。若生产路径漏减或重复释放，修复对应分支并补异常用例。

保留 FIFO、队列上限和两项归零断言，禁止用固定休眠或删除断言消除失败。定向重复执行并记录次数、失败明细及全模块结果。未复现时保留未定结论。

## 第四轮整改方案（已实施，复审遗留项转第五轮）

<a id="fix4-01"></a>

### P4-FIX4-01　连接身份

**P1-01 跨网关踢线**　登录消息携带登记脚本返回的 prevConnGen。消费端核对并关闭同一 Channel 实例。区分登录互踢和管理员命令。先升级消费者，旧互踢缺目标代次时拒绝误踢并记录。验证跨网关乱序、重复消费、正常踢旧连接及管理员下线。

<a id="fix4-02"></a>

### P4-FIX4-02　ACK 到期领取

**P1-02 孤立调度**　领取前验证键类型，原子保存成员、原始到期值和原因，核实隔离成功后移出热队列。隔离失败保留源。验证异常队首不阻塞后页、重复隔离、ACK 先到和人工核对后恢复。

**P1-03 重试预算**　领取与主动迁入共用逻辑身份和最大 attempt 规则。跨页未核清时暂缓补推，已有租约保留令牌与截止时间，计次前核实合并预算。验证乱序、跨页、活跃租约、达到上限及不同终端独立计次。

<a id="fix4-03"></a>

### P4-FIX4-03　迁移与回滚

**P1-04 迁移往返**　导出时原子保存来源、完整代次、次数及截止时间，兼容旧成员格式。迁入和到期领取都核对确认所属代次。来源冲突或身份不可判定时隔离核对。验证旧确认不复活、新任务不丢失、导出中断重跑和重复迁入。切换前停写停扫并核清租约，逐终端对账后再回收兼容记录。

<a id="fix4-04"></a>

### P4-FIX4-04　Pending 健康核查

**P2-01 积压核查**　接入有界后台核查，复用持久游标，多实例互斥且按令牌释放。按方向记录可定位缺口，未知归属保守拦截。验证 2001 条完整积压、快照过期、任务重启及无关会话恢复推进。

**P2-02 快照失效**　写入、刷盘、隔离、回放和回填原子维护索引版本或失效标记。核查前后版本一致才发布，读取时核对版本。旧写入端未覆盖期间禁用不可信快照。对绕过版本的修改补充关键范围成员核对。验证快照后等量替换、方向索引缺失和核查期间并发写入。

<a id="fix4-05"></a>

### P4-FIX4-05　撤回恢复

**P2-03 撤回身份**　统一核对会话、发送者、类型、localId 和原消息 ID。缺字段、解析失败和冲突返回 INDETERMINATE，保留意图并退避。只有完整查空才能发号。覆盖缓存命中、Pending、DLQ、主表和归档，验证异常时不发号、不完成，恢复后复用原 ID 和序号。

以下保留第三轮原始设计。

## 第三轮整改方案

第二轮代码已完成本地基线回归，复审后仍有八项待处理。参见[任务清单](TASKS.md#fix3-tasks)和[复现记录](REVIEW.md#fix3-review)。以下为待实施设计。

<a id="fix3-01"></a>

### P4-FIX3-01　ACK 租约与实际执行时间

**P1-01**　修改 `DeliveryAckTracker.processDueTimeouts`、`handleClaimedBatch` 和 `completeClaimedTask`。每次领取、每条补推计次及终结前分别读取注入时钟。领取截止时间和下次重试时间分别从当次读取值计算。扫描时间预算独立处理。保留 Lua 中任务、连接身份、令牌、有效期和次数上限检查。拒绝、空值和异常均停止本次发送，耗尽时只有成功终结者可触发 App 兜底。

**验收**　领任务时为 1001，租约到 16001。在回源中将时钟推进到 16000、16001、18000，分别验证有效、边界拒绝、过期拒绝。无接管时也不能越权计次或清理。再覆盖 B 接管、ACK 已先到、同批后续任务变慢、超时耗尽及正常补推的新截止时间。Mockito 预期与真实时钟同步，禁止仅模拟 Lua 返回成功。

<a id="fix3-02"></a>

### P4-FIX3-02　统一连接身份与路由登记

**P1-02**　新代次使用显式版本、Redis 单调序号和连接唯一标识。分配异常不得回退到本地时间戳。登记失败应关闭本次连接并清理本地临时状态，不发送上线成功事件。旧时间戳与旧自增号无法可靠排序时，依据权威活跃连接核实，否则拒绝覆盖或删除并保留重试。统一登记、ACK、离线清理和近期确认桶的身份规则。

**P1-03**　登录用同一 Lua 完成序号分配、路由与活跃代次登记、相同 TTL 设置，并返回先前路由供踢线判断。兼容 RedisMQTemplate 的数字编码及字符串代次。心跳和断连在同一次脚本中核实网关及完整代次后同时续期或删除两键。本地 Channel 映射按实例条件移除，旧断连不得发布新连接的离线事件。先升级能识别新旧格式的读取端，再切写入端。回退前停止新格式写入并核对存量连接。

**验收**　模拟两网关交错登录、旧心跳、旧断连、同网关重连、分配失败、旧时间戳与新序号混用。验证路由与代次匹配、TTL 一致，旧回调不误清，当前连接 ACK 正常。保留 Web 和 App 独立重试。

<a id="fix3-03"></a>

### P4-FIX3-03　旧 ACK 确认、迁移和反向导出

**P1-04**　统一三段成员和四段成员的逻辑身份。有效 ACK 同时处理 V2、旧 WAIT 及 META。历史重试上限可能不同，不能仅枚举当前上限。对仍待转换的成员保留可核对的确认记录，主动迁移和到期领取都先检查。防止旧 ACK 抑制新连接登记。旧写入停止且存量核清后再回收兼容记录。

**P2-01**　将迁入与反向导出分别改为有界的原子状态转换。先验证参数、成员格式与键类型，Lua 运行时错误不会自动撤销先前写入。核实目标调度和元数据齐全后再移除源。已有 META 缺调度时从源修复，已有有效租约时不得覆盖。缺元数据且无法还原预算时保留原记录待核对。异常成员不能堵住下一页。

**验收与切换**　覆盖 ACK 先到、迁移先到、同一终端多种 attempt、仅 META、仅 WAIT、双写残留、超时重试、重复导出和多页数据。迁移前停旧扫描，回滚前停新版领取和写入，等待或核对活跃租约。按终端逐项比较未确认集合、次数、到期值和孤立记录。保留异常明细，差异未解释时暂停切换。仅在隔离 Redis 演练。

<a id="fix3-04"></a>

### P4-FIX3-04　长期幂等和存量索引

**P2-02**　好友提示用会话、发送者、稳定事件 ID 定位原消息。为 Pending 提供可直接查询的身份索引，与发号暂存原子登记，持久化确认后再按原 ID 清理。存量未建索引时按稳定游标有界分批核查，不能只查最近 500 条。查验不完整或拿锁失败时保留 Outbox 任务等待重试。持锁后复查，失去所有权不得继续发号，解锁校验令牌。最终入队仍依赖原子去重。

**P2-03**　撤回通知以 `recall_{originalId}` 复用同一回查逻辑，覆盖幂等缓存、Pending、主表、归档及尚未解决的隔离记录。核实原消息、类型和会话。区分命中、确定不存在和查询失败。失败时保留恢复意图并退避，禁止把异常当作未命中。仅在确认通知身份和投递恢复依据后完成意图。缓存回填不得把未发布消息标为已发布。

**P2-04**　旧 Pending 按稳定 ID 分页，记录可跨进程恢复的进度，整页处理成功后推进。写回时原子校验载荷仍存在且未变化，避免并发刷盘后重建残留索引。损坏项留存并单独登记，继续处理后页。整轮核对 ID、META 和方向索引差集。同步与已读共用核查结果，禁止只以数量相等判定完整，也避免每次读请求全量扫描。

**验收**　模拟缓存过期、同方向后续积压超过 500 条、并发重放、锁过期、归档异常及恢复。验证两种通知始终复用同一 ID 和序号。准备 1000 条 Pending，每页 200 条，首页长期保留，跨实例中断续跑。覆盖等量不同成员、损坏载荷、并发刷盘和重放，核对未解决缺口未被确认、无关会话仍可推进。

以下保留第二轮原始方案及其历史验收条件。

## 第二轮整改方案

本节供接手编码的模型使用。先读[需求约束](REQUIREMENTS.md)、[第二轮任务清单](TASKS.md#fix2-tasks)和[复现证据](REVIEW.md#fix2-review)。下文是待实现方案，后面的首轮设计保留作背景。源码定位以复审时的工作树为准，修改前核对当前方法和调用方。

**执行顺序**　先确定 FIX2-06 的版本兼容边界，再按 01、02、03、04、05、06 实施。02 的撤回通知复用 03 的投递流程，04 的终端清理需回测 02。每批先加入能暴露原问题的测试，再做小范围修复。保留已生效的 DLQ、Broker 确认、失败目标重试、方向索引、好友事务及回执聚合。

<a id="fix2-01"></a>

### P4-FIX2-01　同步缺口与已读水位

**P1-R01**　修改 `PrivateMessageServiceImpl.syncMessages` 和 `PrivateMessageBatchStore` 的缺口查询。当前最小 DLQ 序号在刷盘前读取，刷盘可把待落库消息移入 DLQ，随后基线会排除刚产生的缺口。

1. 每次 `flushPending()` 后刷新首条可见消息和缺口信息。用原始请求起点核查拟跳过的前缀，基线请求省略 `fromSeqNo` 时也要核查隐含跳过的区间。
2. 在普通返回及空页提前返回前统一判定。核查前缀和本页缺失序号，首个未解决缺口限制 `syncStartSeqNo`，从 `skipRanges` 排除该缺口，受影响的响应返回 `confirmed=false`。大前缀用有界索引查询，避免枚举整个历史范围。
3. 覆盖并发隔离和重放。若查库后缺口已解除而本页还缺行，重新查库或暂缓确认。无法确认 Pending 已处理完时也应保守返回。保留现有删除、过期、分页语义。

**P1-R02**　修改 `ReadPositionStore.computeSafeReadBound`。残留索引清理次数仅限制本轮工作量。退出循环后仍取目标水位、首个 Pending ID 减一、首个 DLQ ID 减一的最小值，缺失的边界忽略。仅在 MySQL 已确认写入时修剪残留。若安全上限不高于旧水位，保留脏区间等待下轮，不回退已读位置。

**验收**　101 在刷盘时隔离、102 落库。基线、增量及空页均不能确认跳过 101，双端连续游标停在缺口之前。修复重放后 101、102 各出现一次，已读状态正确。覆盖清理 7、8、9 条残留及另一会话正常推进，8 条残留后 ID 9 仍 Pending 时目标 15 应截断到 8。

<a id="fix2-02"></a>

### P4-FIX2-02　撤回事件恢复与双端隔离

**P1-R03**　修改 `PrivateMessageServiceImpl.recallMessage`、`buildExistingRecallVo` 以及暂存、投递和 ACK 取消入口。

- 以原消息 ID 构造稳定的 `recall_{originalId}`，限定会话和发送者。区分首次撤回和已授权撤回的恢复，首次仍检查所有权和时限。已撤回、条件更新未命中、并发重复请求均要查证撤回通知，不能仅返回临时 VO。
- 在不可逆的状态更新前留下可扫描的恢复记录。暂存原消息可用 Lua 联动撤回标记与恢复记录，已落库原消息需保证进程中断后仍有恢复依据。若先登记意图，再校验原消息状态后推进投递，避免撤回失败却发出通知。明确哪一步负责重试及完成确认，避免只依赖用户再次点击。
- 幂等取消原待投递、死信和 ACK，禁止旧补偿或离线预览恢复正文。通知复用原子发号与待投递流程，优先复用已存在的 ID 和序号。Redis 与 MySQL 分步失败要能重入，保留未完成记录。不得把独立操作描述成跨库原子事务。

**P1-R08**　Web `chat.ts` 与 UniApp `chatStore.js` 统一按账号、含会话类型的 `convKey` 和消息 ID 隔离撤回记录。写入和查找都用同一规则，退出登录或切换账号清理对应缓存。保留容量上限，覆盖实时、离线及补拉入口。

**验收**　在状态已改、原任务已取消、通知入队前后分别中断，模拟重启和并发重试。恢复后只有一个有效通知 ID 和序号，不重显正文。两端分别验证私聊撤回 7 后群聊 7 正常显示、反向场景、同会话迟到正文和换号场景。

<a id="fix2-03"></a>

### P4-FIX2-03　投递租约与指数退避

**P1-R04**　修改 `PrivateDeliveryCompensationService` 的批量领取、续租、完成、重排与转死信路径，以及 `PrivateMessageServiceImpl.dispatchPrivateMessage` 的首次发布路径。

- 统一时间来源。每条消息发送前及每次写状态时重新取当前时间，续租以本次时间加租期计算。可采用可注入时钟，或核实目标 Redis 版本与脚本复制兼容性后采用服务端时间。
- 首发、撤回通知、幂等重发和后台补偿共享发送前校验。任务存在、令牌匹配、租约仍有效且未撤回才可发送。空返回、校验异常或拒绝均停止本次发送。慢调用按需续租或限制每次领取量。失去所有权后不得删除、重排或改写新持有者任务。
- Broker 确认与 Redis 清理之间仍可能重复投递，保留原身份和分目标去重。重试耗尽转可重放死信，不能按成功清理。

**P1-R05**　`CLAIM_SINGLE_EXPIRED_TASK` 在同一 Lua 中检查载荷、撤回标记、现有租约和 ZSet 到期时间。仅当 `score <= now` 且无有效租约时领取。缺少调度记录时保守拒绝并记录异常。退避期间返回原消息身份，不发布、不计次、不修改原调度时间。

**验收**　使用实际 Lua 加可控时间。批次开始 1001、到期 16001、实际执行 18000 时旧持有者不能续租或发送。到期 6000 的退避任务在 1001 时不可抢占，6000 时并发请求仅一个成功。验证部分目标已确认、重排、死信重放及撤回竞争。

<a id="fix2-04"></a>

### P4-FIX2-04　终端 ACK 的连接身份与领取权限

**P1-R06**　核对 `LoginProcessor`、`PrivateMessageProcessor`、`DeliveryAckProcessor`、发送结果透传、`PrivateMessageListener`、`PrivateMessageDeliveryAckListener` 和 `DeliveryAckTracker`。

- 以 `(userId, terminal)` 为范围，在活跃连接注册时建立跨网关可核对的连接身份，绑定实际写入 Channel。可用共享单调代次加唯一连接标识，或匹配权威的当前连接标识。进程内计数器和本地时间不能独立判定跨实例顺序。
- 在 `TRACK_BATCH` 阻止旧回调覆盖新连接。在 `ACK_BATCH`、近期去重桶、离线回调与清理入口复核身份。时间和序号相同但 Channel 不同也不能互相确认。明确无代次的旧消息与 HTTP 离线拉取语义，禁止空代次无条件删除新连接任务。
- 保持 DB 消息级送达和 Redis 终端级待确认分离。ACK 先到再登记时只抑制同连接同终端的重复登记。Web 已确认后 App 仍可独立重试。

**P1-R07**　将连接身份与本次 Worker 领取令牌分开。`CLAIM_DUE` 原子写入令牌和截止时间并返回领取上下文。`RECORD_RETRY_DISPATCH` 在 Lua 内校验任务、连接、令牌、有效期和实际次数上限，成功时仅消耗一次领取资格。发送失败或丢回调也有上限。Worker 的完成、重排、耗尽及清理均依赖有效领取上下文。客户端 ACK 可按正确连接直接终止任务，旧 Worker 随后不得重建。

**验收**　覆盖跨网关同毫秒重连、旧发送结果及旧 ACK 迟到、旧离线清理、ACK 先于登记。A 超时后 B 接管，A 无法计次、补推、改写截止时间或清理。重复回调不重复计数，App 耗尽时仅触发一次幂等离线兜底。

<a id="fix2-05"></a>

### P4-FIX2-05　好友事件乱序与长期幂等

**P2-R01**　Web `friend.ts` 和 UniApp `friendStore.js` 在好友不存在时仍保存删除版本。实时添加、删除、增量 `append`、本地持久化采用一致的版本判断，不能让被拒绝的旧记录通过批量保存覆盖本地库。明确同版本重投和缺版本兼容策略。核对 `FriendServiceImpl` 两个方向各自的版本与客户端拉取游标，不用错误方向的版本推进游标。

**P2-R02**　`InternalOutboxDispatcher.saveTipMessageIdempotent` 以 `eventId` 作为稳定 `localId`。24 小时缓存失效后，重放前按会话、发送人和事件标识核查原提示。覆盖已暂存、已落库及归档后的查找范围，防止并发查询未命中后重复发号。优先复用持久化事件与消息的关联和现有原子登记。若需补充持久化字段或约束，先记录历史重复检查、兼容及迁移方案，禁止直接将全量历史索引改为唯一。

**验收**　空本地库先收删除 v22 再收添加 v21，重启及增量同步后仍保持删除，添加 v23 可恢复。提示入队后进程退出，模拟幂等键过期再重放，同一事件只有一条提示和一个序号。用隔离数据库验证真实好友调用链中关系与 Outbox 同提交、同回滚，回滚不推送。数据库不可用时明确标记未验证。

<a id="fix2-06"></a>

### P4-FIX2-06　存量兼容、切换和回滚

**P2-R03**　`ReadPositionStore.backfillLegacyPrivateDirtySetIfNeeded` 保存可跨轮次恢复的扫描进度。多实例在现有锁保护下交接进度，批次成功后再推进。按完整 HSCAN 页处理，避免截断页内结果后直接跳到下一游标。集合数量相等不能证明成员一致。允许重复回填，完成整轮后核对差集，避免长期阻塞的前 200 项造成后续方向饥饿。

**P2-R04**　编码前先确认下表的格式与消费者边界。以下为待验证的切换方案，本轮不执行部署。

| 对象 | 风险与升级动作 | 回滚条件 |
| --- | --- | --- |
| ACK WAIT 与 META | 基准版只认四段成员，新版使用三段成员及独立 META。隔离消费键或先停旧扫描器，转换时保留终端、剩余重试预算和到期时间。兼容首轮 META 的 `attempt、createdAtMs、connGen` 顺序。 | 先停止新版领取，排空或转换成旧消费者可识别的格式，核对未确认集合。不能把三段成员直接交给旧版。 |
| 暂存、DLQ 与已读 | 旧 Pending 可能缺少方向和序号元数据。分批补齐索引，无法还原的记录保留待核查。补齐前对无法证明安全的区间暂缓确认。 | 保留原始载荷和新索引，核对未解决缺口、方向最小 ID、脏区间与水位，不以清空队列代替迁移。 |
| 好友 Outbox 与数据库 | 核对 [v4.7 普通索引](../../db/更新脚本/v_4.7_private_message_local_id_idx.sql) 和 [v4.8 建表及补列](../../db/更新脚本/v_4.8_outbox_base_and_conv_key.sql)。新库先检查已有索引，避免重复执行非幂等 DDL。旧 Webhook 轮询器必须隔离内部事件后再写入。 | 保留兼容列、索引和未完成事件，禁止旧外部消费者误领内部事件。核对待发、在途、死信与提示身份，未验证兼容前不直接回退。 |

**验收**　至少两页旧脏记录，前 200 项持续阻塞，后页可刷盘。中断扫描并由另一实例续跑，验证重复回填。预置新旧 ACK、无方向 Pending、未解决 DLQ、内部与外部 Outbox，分别验证升级与回退。记录迁移前后数量、身份、水位及异常清单，覆盖开放平台开启和关闭。未具备隔离环境的项目列为待验证。

## 首轮设计与历史调用链

以下保留首轮规划及当时的调用链。实现差异以当前源码为准，第二轮按上方方案处理。

### 1. 需求与验收
严格遵循 [REQUIREMENTS.md](REQUIREMENTS.md) 中的五项已确认架构决策、验收条件与 10 项真实故障注入/集成验证清单。

### 2. 当前调用链与源码核实证据

#### 2.1 发送、暂存与落库
- `im-platform/src/main/java/com/bx/implatform/controller/PrivateMessageController.java`（L31 `sendMessage`、L37 `recallMessage`、L43 `loadOfflineMessage`、L50 `readedMessage`、L79 `loadHistoryMessage`、L85 `syncMessages`）。
- `im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageServiceImpl.java`：
  - `sendMessage()`（L82-L122）：未用 `localId` 幂等；L108 残留 `AopContext.currentProxy().saveMessage(message)`；L117 显式 `routeKey = "p:" + message.getConvKey()`。
  - `recallMessage()`（L124-L174）：无 `RECALL` 状态幂等校验，且未设 `routeKey`。
  - `loadOfflineMessage()`（L177-L234）：L178 无条件 `flushPending()`；L209-L214 更新 `DELIVERED` 缺少 `status = PENDING` 条件。
  - `readedMessage()`（L236-L276）：推进后发两次私聊消息（自同步 + 对端回执），均未设 `routeKey`。
- `im-platform/src/main/java/com/bx/implatform/service/impl/PrivateMessageBatchStore.java`：
  - `enqueueNew()`（L102-L128）：Lua 仅写 `IM_PRIVATE_MESSAGE_PENDING` 与 `IM_PRIVATE_MESSAGE_PENDING_IDS`，未原子写待投递任务，重试次数仅 3 次（`GroupMessageBatchStore` 为 4 次且已有 3 个存储健康 Gauge）。
  - `flushPending()`（L218-L231）：无 `hasPending()` 快路径直接加全局锁 `IM_LOCK_PRIVATE_MESSAGE_BATCH`。
  - `markDeliveredByReceiver()`（L258-L281）：L260 `recvById.putIfAbsent(id, recvId)` 可被同批伪造回执覆盖合法回执。
  - `markRead()`（L328-L345）：全项目零调用死代码；`flushBatch()`（L334）混用 `redisTemplate` 读取 `StringRedisTemplate` 写入的已读水位。

#### 2.2 路由、Kafka 发布与多端连接模型
- `im-client/src/main/java/com/bx/imclient/sender/IMSender.java`：
  - `sendBatchPrivateMessage()`（L97-L175）：单次 MGET；L150-L165 循环发送无单节点异常隔离；发送方多端未按 `serverId` 合并。
  - `resolvePrivateRouteKey()`（L399-L410）：默认拼接 `p:{min}:{max}`，与普通私聊 `p:{min}_{max}` 分裂；`senderId == recvId` 时拼出 `p:{uid}:{uid}`。
- `im-common/src/main/java/com/bx/imcommon/enums/IMTerminalType.java`（L43-L45）：`codes()` 包含 `UNKNOW(-1)`，导致路由查询每次多查无效的 `-1` 终端键。
- `im-common/src/main/java/com/bx/imcommon/mq/MQPublisher.java`（L78-L83、L91-L102）：`stripeIndex()` 依赖 `routeKey`，分裂路由键在入 Kafka 前即进入不同发布线程；`send()` 同步等待 Broker ACK（5000ms）。
- `im-server/src/main/java/com/bx/imserver/netty/UserChannelCtxMap.java`（L13）与 `LoginProcessor.java`（L63-L107）：
  - 网关侧以 `Map<userId, Map<terminal, ChannelHandlerContext>>` 维护连接，**每个 `(userId, terminal)` 仅保留 1 条活跃连接**；
  - 异地登录按 `ChannelAttrKey.DEVICE_ID`（`loginInfo.getDevId()`）执行踢下线，同设备重连则覆盖 `ChannelHandlerContext`。

#### 2.3 已有 Outbox 基础设施核实
- 表结构：`db/更新脚本/v_open_1.0.sql`（L47-L66 `open_webhook_outbox`）与 `v_open_1.1_outbox_claim.sql`（增加 `claim_token`、`lease_until` 与 `idx_open_webhook_lease`）。
- Mapper：`im-platform/src/main/java/com/bx/implatform/open/mapper/OpenWebhookOutboxMapper.java`（已实现原子 CAS `claim`、`markSent`、`markRetry`、`markDead`、`reclaimExpired`）。
- 服务：`im-platform/src/main/java/com/bx/implatform/open/service/OpenWebhookService.java`：
  - **关键约束 1**：该 Bean 带 `@ConditionalOnProperty(name = "open-platform.enabled", havingValue = "true")`，未开启开放平台时不加载；
  - **关键约束 2**：`retryPendingOutbox()`（L211-L220）目前按 `status = 0 AND next_retry_at <= now` 扫描全表，不区分 `client_id`；若拉到非 OAuth 客户端记录，`claimAndDeliver()`（L238-L246）会直接调用 `markDead()`！因此复用该表时必须严格做通道隔离。

#### 2.4 送达 ACK、已读刷盘、网关推送与周边入口
- `DeliveryAckTracker.java`（L37-L119）：`SCAN_BATCH=200` / `fixedDelay=2000`；多实例无锁竞抢同一批前 200 条；每推送成功终端创建 1 小时 TTL `retryKey` 且 ACK 不清理；`handleTimeout()`（L97）检查消息级 `PENDING` 导致 Web ACK 遮蔽假死 App。
- `PrivateMessageListener.java`（L37-L68）：静默丢弃 `IMSendCode.UNKONW_ERROR`。
- `PrivateMessageDeliveryAckListener.java`（L27-L42）：未清理 `IM_DELIVERY_ACK_WAIT`。
- `ReadPositionStore.java`（L313-L355）：每 200ms 全量 `HGETALL`、无多实例互斥、受全局 `minPendingId <= newId` 拦截。
- `PrivateMessageProcessor.java`（L34-L106）：逐条 `writeAndFlush`、无背压与日志聚合、打印明文 `data`、`sendResult` 误用无界 `ScheduledThreadPoolExecutor`。
- `FriendServiceImpl.java`（L106-L138、L402-L439）：`@Transactional` 内直接发消息、`sendDelTipMessage` 误设 `sender=(friendId, UNKNOW)` 且 `sendToSelf=true` 导致对端双推、控制消息未设 `sendResult(false)`。
- Web `ChatBox.vue`（L546）与 UniApp `chat-box.vue`（L535）重发换新 `localId`；`HomeView.vue`（L589）与 `App.vue`（L92）的 `cmd=8` 仅处理 `groupTails`。

---

### 3. 五项已确认架构决策的详细落地设计

#### 3.1 决策 1：P4-04 + P4-06 + P4-07 统一原子待投递与补偿引擎
1. **Redis 数据结构（待落库与待投递严格解耦）**：
   - **待落库暂存**（既有）：`IM_PRIVATE_MESSAGE_PENDING`（Hash：`id -> messageJson`）+ `IM_PRIVATE_MESSAGE_PENDING_IDS`（ZSet：`score=id, member=id`）。`flushBatch()` 落库后只清理这两个 Key。
   - **独立待投递载荷与调度队列**（新增）：
     - `IM_PRIVATE_DELIVERY_PAYLOAD`（Hash：`taskId -> deliveryPayloadJson`，包含 `messageId, seqNo, convKey, routeKey, sender, recvId, recvTerminals, sendToSelf, sendResult, voJson, idempKey, pendingTargets, attempt, createdAtMs`）；
     - `IM_PRIVATE_DELIVERY_ZSET`（ZSet：`score=nextAvailableMs, member=taskId`）；
     - `IM_PRIVATE_DELIVERY_LEASE`（Hash：`taskId -> claimToken|leaseUntilMs|ownerInstance`）。
   - **生命周期完全独立**：`PrivateMessageBatchStore.flushBatch()` 落库完成并清理待落库 Hash/ZSet 时，**完全不触碰** `IM_PRIVATE_DELIVERY_PAYLOAD` / `ZSET` / `LEASE`，彻底保障“已落库未投递”时消息内容完整（满足故障测试 ⑨）。
2. **Lua 原子入队（P4-04 + P4-07 合并）**：
   - 在 `ENQUEUE_IDEMPOTENT_WITH_DELIVERY` 单段 Lua 脚本中一次性原子完成：
     1. 校验幂等键 `im:private:idempotency:{convKey}:{sendId}:{localId}`（已存在返回 `-3` 不消耗发号）；
     2. 校验 ID 计数器、会话 `seqKey` 存在与防溢出；
     3. `INCR id`、`INCR seqNo`；
     4. 写待落库 `PENDING` Hash + `PENDING_IDS` ZSet + 刷新 `maxIdKey`；
     5. 写幂等键（`published=0`）；
     6. **原子写入待投递任务**：写入 `IM_PRIVATE_DELIVERY_PAYLOAD`，并按“初始保护延迟”（如 `now + initialLeaseMs`，例如 5000ms，刚好覆盖主线程同步 Kafka 发布窗口）写入 `IM_PRIVATE_DELIVERY_ZSET` 与主线程 `claimToken` 租约，避免正常路径下后台补偿线程与主线程重复抢发！
3. **主线程投递与 Broker 确认清理**：
   - 主线程通过 `IMSender.sendPrivateMessageWithReport()` 按网关节点与发送方其他终端独立发布 Kafka（同步等待 Broker ACK，单节点失败不中断健康节点）。
   - **全部成功**（含离线终端已正常回调 `OfflinePushService`）：调用 Lua `ACK_DELIVERY_COMPLETE`（校验 `claimToken` 后删除 `PAYLOAD`、`ZSET`、`LEASE`，同时原子将幂等键 `published` 置为 `1`）。
   - **部分失败**：调用 Lua `UPDATE_DELIVERY_PARTIAL` 仅保留尚未成功的 `failedTargets` 与 `selfSyncTargets`（不重复投递已成功终端），更新 `nextAvailableMs = now + BASE_BACKOFF_MS` 并释放主线程租约。
   - **主线程在 Kafka 投递前 `kill -9`**（故障测试 ①）：`initialLeaseMs` 到期后，后台补偿扫描自动回收过期租约并重投完整载荷。
   - **主线程在 Kafka 成功、清理前 `kill -9`**（故障测试 ②）：补偿重投时沿用原 `(id, seqNo)`，客户端基于 `seqNo` 与本地去重吸收，不产生重复业务消息。
4. **多实例原子抢占与租约恢复**：
   - 定时扫描通过 Lua `CLAIM_DUE_DELIVERY` 一次性完成：`ZRANGEBYSCORE` 查找到期任务（含已过 `leaseUntilMs` 的僵尸租约），原子校验并写入新 `claimToken` 与新 `leaseUntilMs = now + leaseDurationMs`，并将 ZSet `score` 推进至 `leaseUntilMs`（防止其他实例重复命中，满足故障测试 ③）。
   - 单个任务处理外层 `try/catch` 异常隔离；重试前重新通过 `IMSender` 查询目标最新在线网关：在线则投递，App 已离线则触发 `OfflinePushService.pushPrivate(vo, false)`；失败按指数退避（`1s -> 2s -> 4s -> 8s -> 16s -> 30s`），超 `maxRetries` 转入告警/终态清理，由客户端 `verifyTails` + `/message/private/sync` 兜底。

#### 3.2 决策 2：`FriendServiceImpl` 复用 `open_webhook_outbox` 事务 Outbox
1. **表复用与通道隔离**：
   - 复用现有 `open_webhook_outbox` 表与 `OpenWebhookOutboxMapper`（无需新建第二套 Outbox 表，保持 `v_open_1.0.sql` / `v_open_1.1_outbox_claim.sql` 兼容；同步把 `open_webhook_outbox` 建表与索引补入基线校验）。
   - 内部好友事件约定固定 `client_id = "internal:im-friend"`（区别于外部 OAuth 客户端 ID），`event_type` 使用 `FRIEND_ADD_TIP`、`FRIEND_DEL_TIP`、`FRIEND_ONLINE_SYNC` 等。
   - **关键隔离改造**：在 `OpenWebhookService.retryPendingOutbox()` 的查询条件中明确排除内部事件（`.notLikeRight(OpenWebhookOutbox::getClientId, "internal:")`），防止开放平台开启时误抢内部事件并 `markDead`。
2. **独立无条件内部投递器 `InternalOutboxDispatcher`**：
   - 不受 `open-platform.enabled` 限制，默认启用。
   - 在 `FriendServiceImpl.addFriend()` / `delFriend()` 的同一个 `@Transactional(rollbackFor = Exception.class)` 事务内写入 `open_webhook_outbox` 行（`event_id` 携带业务唯一幂等标识，如 `friend:{convKey}:{opType}:{version}`），事务回滚时 Outbox 行一并回滚（满足故障测试 ④ 前半段）。
   - 注册 `TransactionSynchronization.afterCommit()` 异步唤醒 `InternalOutboxDispatcher` 立即抢占投递；后台 `@Scheduled(fixedDelay = 2000)` 调用 `reclaimExpired(now)` + 查询 `client_id = 'internal:im-friend'` 待处理事件，实现提交后崩溃自动恢复（满足故障测试 ④ 后半段）。
3. **快速添加/删除顺序与幂等保证**：
   - `payload_json` 记录 `convKey`、`actorId`、`friendId`、`opType(ADD/DEL)`、`friendVersion`（或单调事件 `id`）及固定 `localId = eventId`（复用 P4-04 私聊发送幂等，确保 Outbox 租约超时重放时绝不产生两条重复提示消息！）。
   - `InternalOutboxDispatcher` 对同一 `convKey` 按 `id ASC` 顺序抢占与执行（若同会话存在更早未完成事件则跳过后一条，确保 `ADD -> DEL -> ADD` 严格保序，不发生乱序覆盖），同时修正原 `sendDelTipMessage` 错设 `sender` 导致对端双推的 Bug。

#### 3.3 决策 3：多端送达 ACK（DB 消息级 + Redis 终端级 + 连接代次）
1. **连接代次与终端标识**：
   - 核实网关 `UserChannelCtxMap` 为每 `(userId, terminal)` 单活跃连接，且 `LoginProcessor` 已有 `devId`。在 `LoginProcessor` 绑定通道时生成连接代次 `connGen`（如递增时间戳/短 UUID 写入 `ChannelAttrKey.CONN_GEN` 与 Redis 路由扩展信息，或复用 `devId + loginEpoch`），随 `PrivateMessageProcessor` 推送结果与 `DeliveryAckProcessor` 上行回执携带（旧客户端无感知，协议完全兼容）。
   - 同步修复 `IMTerminalType.codes()`（提供 `validCodes()` 排除 `UNKNOW(-1)`），消除每次路由 `MGET` 的无效 `-1` 终端查询。
2. **Redis 终端级等待结构（彻底消除 1 小时 `retryKey` 爆炸）**：
   - `IM_DELIVERY_ACK_WAIT`（ZSet）：`member = "{messageId}:{userId}:{terminal}"`，`score = deadlineMs`（稳定 member，不再拼 `attempt`）。
   - `IM_DELIVERY_ACK_META`（Hash）：仅存储活跃待确认任务的元数据 `"{messageId}:{userId}:{terminal}" -> "{attempt}|{connGen}|{createdAtMs}"`，**在收到 ACK、重试成功清理或重试耗尽时立即 `HDEL` + `ZREM`**，正常场景零 1 小时残留 Key！
   - `IM_DELIVERY_ACK_RECENT`（短 TTL 确认集合/Hash，如 60s，按时间分桶或单条短 TTL）：处理客户端 `cmd=7` ACK 先于网关 `SUCCESS` 回传到达平台的竞态——`trackBatch()` Lua 脚本若检测到该 `(messageId, userId, terminal)` 已确认则直接跳过登记。
3. **独立终端语义（Web ACK 不遮蔽 App 假死）**：
   - 客户端 `cmd=7` 回执携带真实上行 `terminal`（`DeliveryAckProcessor` 已从 `ChannelAttrKey.TERMINAL_TYPE` 提取 `ack.getTerminal()`）：
     - **DB 侧**：沿用 `batchStore.markDeliveredByReceiver()`（已修复为 `(msgId, recvId)` 二元组集合）将消息状态由 `PENDING` 更新为 `DELIVERED`。
     - **Redis 侧**：`PrivateMessageDeliveryAckListener` 仅按 `(messageId, userId, ack.getTerminal())` 精准清理**该终端**在 `IM_DELIVERY_ACK_WAIT` 与 `IM_DELIVERY_ACK_META` 中的待确认任务，**绝不清理其他终端（如 App）的待确认任务**！
   - `DeliveryAckTracker` 超时处理：
     - 仅在消息已不存在或状态为 `RECALL`（或已被该接收者 `READED`，且可按策略配置）时终止；**不再因为 DB `status == DELIVERED` 就跳过 App 终端的补推与离线兜底**（满足故障测试 ⑤）！
     - 多实例调度采用 Lua 原子抢占 + 租约时间窗口（类似 P4-06/07）并在 500ms 时间预算内分批循环排空，突破 200/2s 单实例上限；批量查询暂存/DB 消息体；登记路径改为单次 Lua 批量脚本。

#### 3.4 决策 4：毒消息隔离（P4-03）与 `ReadPositionStore` 会话方向级安全边界同步改造
1. **毒消息隔离与 DLQ（不视为成功落库）**：
   - 入口校验：`PrivateMessageDTO.localId` 增加 `@Length(max = 32)`。
   - 批量落库隔离：`PrivateMessageBatchStore.insertBatch()` 在 `DataIntegrityViolationException` / 数据格式异常等确定性错误时，将当前批次二分/逐条回退写入：健康消息正常 `INSERT` 并 ACK 清理；确定性失败的毒消息写入独立 DLQ（Redis `IM_PRIVATE_MESSAGE_DLQ` Hash + `IM_PRIVATE_MESSAGE_DLQ_CONV:{convKey}` 集合/索引 + 告警指标，或落地 `im_private_message_dlq` 表）并从待写队列移除，**但保留其所属 `(sendId, recvId)` / `convKey` 的未落库毒消息水位标记 `IM_PRIVATE_DLQ_MIN_ID:{sendId}:{recvId}`**（记录该方向最小未修复毒消息 ID）。
   - 关键保证：毒消息进入 DLQ 后**绝不视为已落库**，不影响其他无关会话批量落库（满足故障测试 ⑥）；提供受控管理/重放接口（修复毒消息字段后重新入库并清除对应方向的 DLQ 阻塞水位，且落库时实时叠加 Redis 最新已读水位 `IM_PRIVATE_READED_POSITION`）。
2. **`ReadPositionStore` 会话方向级安全已读边界 + 多实例安全刷盘**：
   - 在 `PrivateMessageBatchStore` 中同步维护轻量级**按会话方向（`sendId:recvId`）的待落库最小 ID / 计数**（在 Lua 入队时 `ZADD im:private:pending:dir:{sendId}:{recvId} id id`，批量 ACK 时对应 `ZREM`，队列空自动删除，零额外常驻内存），替代原先全局 `IM_PRIVATE_MESSAGE_PENDING_IDS` 的最小 ID 检查。
   - `ReadPositionStore.flushPrivateReadPositions()` 改造：
     - 废弃全量 `HGETALL`：改用 `IM_PRIVATE_READED_DIRTY_SET`（Set）+ `IM_PRIVATE_READED_DIRTY`（Hash）配合 Lua 原子分批弹出/分布式锁（单批 200，时间预算排空），消除大 Key 扫描与多实例并发重复 `UPDATE`。
     - 对每个脏方向 `pair = sendId:recvId`（区间 `(oldId, newId]`）：
       1. 查询该方向自身最小未落库 ID `dirMinPendingId` 及最小未修复毒消息 ID `dirMinDlqId`，取安全上界 `safeBound = min(newId, dirMinPendingId - 1, dirMinDlqId - 1)`（无阻塞时即为 `newId`）。
       2. 仅对 `(oldId, safeBound]` 执行 `UPDATE im_private_message SET status=READED WHERE send_id=? AND recv_id=? AND id>? AND id<=? AND status<>RECALL`；已推进部分通过 `ACK_PRIVATE_DIRTY` Lua 推进脏下界到 `safeBound`，剩余 `(safeBound, newId]` 保留在脏集合中等待所属会话落库或毒消息修复重放后继续刷盘！
     - **结果**：单条毒消息只阻塞所属会话方向 `(safeBound, newId]` 的 DB 落库推进，其他所有会话零阻塞；毒消息修复重放落库时既会在 `insertBatch` 叠加 Redis 最新已读水位，又会解除 `dirMinDlqId` 让剩余脏区间安全刷完，不出现未读数反弹或错误跨越未解决缺口（满足故障测试 ⑥、⑦）。

#### 3.5 决策 5：暂存暂缓分片 + 扩展能力预留 + 压测指标
- `PrivateMessageBatchStore` 抽象 `PendingQueuePartitioner` / `shardKey(convKey)` 接口，P4.1 默认 `shards = 1`（保持原 Redis Key 零迁移风险），后续若 P4.2 实测证实单队列锁成为瓶颈，可通过配置开启 `hash(convKey) % N` 并执行 `1 / 4 / 8 / 16` 分片对照实验（同步补齐全局已落库水位保障离线拉取游标一致性）。
- P4.0/P4.2 补齐以下指标（低基数枚举标签）：
  - Redis Lua 耗时（`im.private.lua.duration`，按 `script=enqueue|ack|delivery_claim|ack_track|blacklist`）；
  - 待落库积压量（`im.private.store.pending.count`）、最老待处理消息年龄（`im.private.store.oldest.age.ms`）、连续失败（`im.private.store.flush.consecutive.failures`）、DLQ 数量（`im.private.store.dlq.count`）；
  - 批量落库耗时与锁等待（`im.private.batch.flush.duration`、`im.private.batch.lock.wait`）、Flush Worker 利用率（`im.private.batch.worker.utilization`）；
  - MySQL 锁等待指标（采集 `InnoDB_row_lock_waits` / `InnoDB_row_lock_time` 或 JDBC 慢/锁等待埋点用于压测对照）；
  - 投递补偿积压量/最老年龄/重试结果（`im.private.delivery.pending.count`、`im.private.delivery.oldest.age.ms`、`im.private.delivery.retry`）；
  - 终端 ACK 延迟、等待数、最老超时年龄、超时率（`im.private.ack.latency`、`im.private.ack.pending.count`、`im.private.ack.oldest.age.ms`、`im.private.ack.timeout`）。

---

### 4. 其他模块与网关改造（P4.1 / P4.2 / P4.3）
- **统一路由键**：新增 `com.bx.imcommon.util.RouteKeyUtil`（`privateRouteKey(uid1, uid2)` -> `p:{min}_{max}`，`groupRouteKey(groupId)` -> `g:{groupId}`），同步修正 `IMSender`、`IMPrivateMessage` Javadoc 及所有私聊/群聊撤回调用点。
- **撤回幂等与离线状态防回退**：`PrivateMessageServiceImpl` 与 `GroupMessageServiceImpl` 的 `recallMessage()` 增加已撤回判重与条件更新 `status <> RECALL`；`loadOfflineMessage()` 更新 `DELIVERED` 追加 `status = PENDING`。
- **黑名单与已读回执窗口**：`BlacklistServiceImpl.checkInteraction()` 合并为单次 Lua 双向查询；私聊已读回执按 `sendId:recvId` 窗口聚合（50~100ms 可配）。
- **双端客户端**：Web `ChatBox.vue` 与 UniApp `chat-box.vue` 失败重发保留原 `localId`；`HomeView.vue` 与 `App.vue` 扩展 `cmd=8` 支持 `privateTails`。
- **Netty 网关**：`PrivateMessageProcessor` 复用 `ChannelFlushCoalescer`、EventLoop 跨消息有界批调度、`PushFailureLogAggregator`、`SlowChannelBackpressureManager`（扩展 `privateTails` 且严禁降级 WebRTC 信令与强制下线）；移除 `sendResult()` 对无界 `ScheduledThreadPoolExecutor` 的冗余包装并轻量化成功结果载荷；`PrivateMessageListener` 处理 `UNKONW_ERROR`，关闭非持久化控制消息 `sendResult`。

---

### 5. 故障注入测试与真实压测设计（对应 10 项强制要求）
复用并扩展项目已有 `BenchRuntimeConfig` / `BenchFaultController` 与 `bench/p3/run_p3_reliability.py` 框架，新增 `bench/p4/run_p4_reliability.py` 与 `bench/p4/run_p4_bench.py`：
- 在 `im.bench.fault.enabled=true`（默认关闭、生产零开销）下提供可控注入点（Lua 后 Kafka 前挂起供外部 `kill -9`、Kafka ACK 后清理前挂起供外部 `kill -9`、好友事务提交后挂起供外部 `kill -9`、毒消息注入开关），配合真实多实例 `im-platform` + `im-server` + MySQL + Redis + Kafka 执行全部 10 项验证并留存原始日志与 Prometheus 指标快照至 `bench/raw-results/p4/`。
- **严禁使用 Mock/单测替代真实集成压测数据**；报告必须区分单元测试结果、真实集成故障注入结果、真实集群压测对比数据与设计预期。

---

### 6. 回滚方案

实际变更涉及 v4.7 索引、v4.8 Outbox 结构及 Redis 数据格式。旧版 ACK 与外部 Webhook 消费者不能直接复用新版任务。各能力的开关、存量处理和回退顺序需逐项核实，详见[第二轮切换与回滚](#fix2-06)。当前未验证无损回滚。

## 首轮工作流记录
- **复杂任务（本轮 P4 适用）**：Gemini 规划 → 用户确认五项架构决策（已完成）→ 编码者按 `TASKS.md` 核实源码并分阶段实现/测试 → Gemini 只读审查 Diff 与真实测试报告（记录到 `docs/ai/REVIEW.md`）→ 修复 → 用户决定合并。
- 普通任务：简短计划 → Codex 实现及必要测试 → 轻量模型整理文档 → 用户审查。
- 简单任务：轻量 Codex 处理 → 相关验证 → 简短说明。
