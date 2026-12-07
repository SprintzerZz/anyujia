---
name: java-backend-review
description: 审查 Java/Spring 后端 Git Diff，关注正确性、事务、并发、数据一致性与回归；用于只读代码审查。
---

# java-backend-review

先读 AGENTS.md 和 Git 状态，再按项目的 graphify 约定定位受影响调用链。审查差异及必要上下文，确认问题由变更引入或直接影响变更。
检查 Spring 代理/事务、自调用/异步边界、异常回滚；Redis 锁与失效顺序；消息重复投递、确认/重试；SQL 索引与锁；WebSocket/Netty 线程和缓冲区生命周期。
仅报告可说明触发条件与实际影响的问题，给出文件行号、证据、优先级和最小建议。不修改源码。不将缺乏证据的猜测作为缺陷；说明测试覆盖限制。
