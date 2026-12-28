# AI 协作变更记录

## P5 私聊性能与架构收敛（2026-12-27）

根据未上线、无旧任务的确认移除旧 ACK 队列、迁移、反向导出及人工恢复。保留 V2 重试与多端隔离。调整发送复核和网关确认等待方式，增加会话及用户范围刷盘，已读优先使用方向索引。旧版专用测试随接口退出，补充 V2、索引修复、积压、撤回和多节点发布回归。历史方案和测试数据保留在下文。

## 第五轮实施交接（2026-12-27）

01～06 已实施，最终改动待独立复审。ACK 恢复按异常标识检查租约、预算、确认和活跃代次。旧端重试按稳定来源追溯。Pending 按固定上界分页并复核变更，推进前核查方向缺口。撤回校验原始 JSON 值、双方身份及正序号。群聊测试在成功回调后等待同一事件循环执行后续任务，保留顺序和两项归零断言。

全模块 166 项、双端 Node 28 项通过。独立复审后的 ACK 补修及待核事项见 [复审记录](REVIEW.md)。

## 2026-12-27

### 第四轮独立复审及第五轮交接

新增[复审证据](REVIEW.md#fix5-review)和[第五轮六批任务](TASKS.md#fix5-tasks)。两项 ACK 问题阻断合并，另有三项 P2 及一次群聊 FIFO 间歇性失败待排查。本次只更新交接文档，保留第四轮实施与复测记录。

### 第四轮实施记录

- 完成第四轮私聊链路整改（[P4-FIX4-01 ～ P4-FIX4-05](TASKS.md#fix4-tasks) 全部 7 项问题：4 项 P1 + 3 项 P2）：跨网关登录互踢携带 `prevConnGen` 并与管理员强制下线解耦、ACK `CLAIM_DUE` 键类型预检/孤立异常原子隔离恢复/跨页重试预算归并、ACK 反向导出原子保留连接代次与往返对账（区分新旧连接防旧确认吞新任务）、Pending 后台有界可续跑核查（按方向缺口隔离、原子索引版本快照失效与关键范围成员核对）及撤回通知五层严格身份校验（空/坏 JSON/缺字段/冲突统一返回 `INDETERMINATE` 不重复发号）。
- 第四轮本地回归通过：Maven 全模块 161/161（含隔离 Redis 5.0.14.1 真实 Lua 20 项：`im-platform` 16 项 + `im-server` 4 项，0 跳过）、Web/UniApp Node 28/28、`git diff --check HEAD` 与 `graphify update .` 均退出码 0；结果已更新至 [TASKS.md](TASKS.md#fix4-tasks) 与 [REVIEW.md](REVIEW.md#fix4-results)。P4-08、P4-12 继续暂缓。

### 第三轮独立审核及第四轮交接

新增[七项审核意见](REVIEW.md#fix4-review)及[五批整改任务](TASKS.md#fix4-tasks)。三项 ACK 异常已在隔离 Redis 复现。仅更新文档，第四轮修复与验收待实施。

- 完成第三轮私聊链路整改（[P4-FIX3-01 ～ P4-FIX3-04](TASKS.md#fix3-tasks) 全部 8 项问题：4 项 P1 + 4 项 P2）：ACK 租约每次操作实时重取时钟、显式 `v3` 连接代次与同 Slot 登录/心跳/断连单次原子 Lua、旧四段式 ACK 确认防复活与有界分页原子迁入/反向导出、好友提示与撤回通知统一三态长期幂等（含 Pending/DLQ 身份索引与原子锁校验）及 1000 条稳定游标分页 CAS 回填与共享健康快照。
- 第三轮本地回归通过：Maven 全模块 154/154（含隔离 Redis 5.0.14.1 真实 Lua 14 项：`im-platform` 12 项 + `im-server` 2 项，0 跳过）、Web/UniApp Node 28/28、`git diff --check HEAD` 与 `graphify update .` 均退出码 0；结果已更新至 [TASKS.md](TASKS.md#fix3-tasks) 与 [REVIEW.md](REVIEW.md#fix3-results)。P4-08、P4-12 继续暂缓。
- 记录[第三轮独立复审](REVIEW.md#fix3-review)的 4 项 P1 和 4 项 P2，新增[四批整改交接](TASKS.md#fix3-tasks)。三项已用隔离 Redis 复现，五项来自源码分析。第三轮修复和验收待执行。

- 完成第二轮私聊链路整改（[P4-FIX2-01 ～ P4-FIX2-06](TASKS.md#fix2-tasks) 全部 12 项问题）：同步刷盘后 DLQ 缺口刷新与已读上限保守截断、撤回恢复意图与双端账号/会话/ID 隔离、投递实时时钟租约与退避校验、跨网关单调连接代次与 Worker 领取令牌隔离、好友删除墓碑/双向版本与 24h 过期回查防重、可续跑多页旧脏回填与 ACK V2 队列隔离/回滚导出。
- 本地回归通过：Maven 全模块 144/144（含隔离 Redis 5.0.14.1 真实 Lua 6 项与第二轮回归 10 项）、Web/UniApp 28/28、`git diff --check HEAD` 与 `graphify update .` 均退出码 0；结果已写入 [REVIEW.md](REVIEW.md#fix2-results) 与 [TASKS.md](TASKS.md#fix2-tasks)。P4-08、P4-12 继续暂缓。
- 补充[私聊链路第二轮复审](REVIEW.md#fix2-review)，记录 8 项 P1、4 项 P2 的复现证据与验证限制。区分 Spring 事务回调和实际数据库回滚。
- 整理[六批整改方案](PLAN.md#fix2-01)及[编码交接清单](TASKS.md#fix2-tasks)，标明 ACK、方向索引、Outbox 的升级与回滚风险。
- 本次仅更新文档，第二轮业务修复和回归尚待执行。压测、真实集群故障注入与分片实验暂缓。

## 2026-11-23
- 新增 AI 协作模板与项目 Skills；增补 AGENTS.md，保留原有 graphify 指令。
- 本次未修改业务源码，未运行业务回归测试，未执行 Git 提交。
