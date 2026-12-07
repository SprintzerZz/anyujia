# box-im 内网压测报告

测试时间 2026-11-10，腾讯云成都同可用区内网。所有数字来自 `results.jsonl`（boxbench 每次运行追加一行原始结果）。

## 1. 环境

| 角色 | 规格 | 部署 |
| --- | --- | --- |
| bench-srv 172.27.0.4 | SA5 8C16G，Ubuntu 24.04 | im-platform（4G 堆）、im-server（3G 堆）、MySQL 8.0（buffer pool 4G）、Redis 7.2（无持久化）、Kafka 3.8 KRaft、MinIO，全部同机 |
| bench-lg 172.27.0.7 | SA5 8C16G | boxbench 压测工具（Go，`boxbench/`） |

- 所有服务同机部署，CPU 是共享的：私聊/群聊压测时 MySQL、Redis、Kafka 和两个 Java 进程争用 8 核。数字代表“单机全家桶”的容量，不是分布式集群容量。
- 关闭了限流和离线推送（`application-bench-*.yml`），日志为异步文件日志。
- 数据：20 万用户；用户 1–1000 组成好友环（每人 50 好友）；群 100×10 人、10×100 人、3×1000 人、1×3000 人。
- 端到端延迟（e2e）= 发送方发出 HTTP 请求前写入消息内容的时间戳，到接收方 WebSocket 收到该消息的时间差，两端时钟取自同一台压测机。

## 2. 结果汇总

### 2.1 私聊（1000 在线用户，每条消息需要接收方 ACK）

| 场景 | 发送吞吐 | HTTP p99 | e2e p99 | 丢失/重复 | 服务机 CPU |
| --- | --- | --- | --- | --- | --- |
| 原始代码，不限速 | 5,058 msg/s | 254 ms | — | 0 丢失，1,600 次 ACK 超时重推 | ~96% |
| 优化后，不限速（30 万条） | **7,067 msg/s（+40%）** | 200 ms | 284 ms | 0 / 0 | ~100% |
| 优化后，限速 2000/s | 2,000 | — | 14.8 ms | 0 | ~44% |
| 优化后，限速 4000/s | 4,000 | — | 18.7 ms | 0 | ~72% |
| 优化后，限速 6000/s | 6,000 | — | 36.3 ms | 0 | ~90% |

- 原始代码落库只有约 500 行/s，压测结束时 Redis 中积压 30 万条待落库；优化后 35 万条全部落库，积压在压测结束后排空。
- 一致性校验（`server/seqcheck.sh`）：25,000 个会话，seq 重复 0、断档 0、seq 与自增 id 顺序倒置 0。

### 2.2 群聊扇出（im-server 编码优化前后）

| 群规模 | 发送 msg/s（前→后） | 推送 条/s（前→后） | e2e p99（前→后） | 丢失 |
| --- | --- | --- | --- | --- |
| 10 人 ×100 群 | 2,495 → 2,518 | 19.5k → 22.6k | 22.8 s → 0.94 s | 0 |
| 100 人 ×10 群 | 877 → 1,059 | 58.9k → 103.7k | 13.7 s → 1.77 s | 0 |
| 1000 人 ×3 群 | 206 → 223 | 79k → 221.7k | 24.6 s → 5.3 s | 0 |
| 3000 人 ×1 群 | 60.5 → 73.8 | 78.6k → 219.6k | 14.5 s → 4.4 s | 0 |

- 优化前 im-server 在 8~10 万推送/s 时 CPU 440–600%，瓶颈是每帧新建 `ObjectMapper`、每个接收者重复序列化。
- 优化后 1000/3000 人群推送稳定在约 22 万条/s，此时整机空闲只剩 7–15%（im-server ~320%、im-platform ~250%、网卡 TX ~62 MB/s），已到单机 CPU 上限。
- 10 人群发送吞吐受 im-platform 限制：每条群消息都要按群加分布式锁、同步写 MySQL，整机 CPU 已打满（im-platform 446%、MySQL 195%）。加 `(group_id,user_id)` 联合索引后提升约 5%，属于噪声级别；更大的提升需要把群消息改成和私聊一样的 Redis 暂存 + 批量落库，本轮未做。

### 2.3 长连接容量

| 连接数 | 建连速率 | 失败 | 保持 | im-server 稳态 CPU | 内存 |
| --- | --- | --- | --- | --- | --- |
| 200,000 | 2,000/s | 0 | 120 s 内 0 断开 | — | RSS 3.6G（堆固定 3G） |
| 300,000（两次） | 2,000/s | 0 | 90–120 s 内 0 断开 | ~110%（每 20s 心跳一次，约 1.5 万心跳/s） | Full GC 后老年代约 1 GB，约 3.5 KB/连接（估算） |

- 单个源 IP 到同一个 ip:port 最多约 6 万个连接，所以 im-server 增加了可选配置 `websocket.extra-ports`，压测时监听 7 个端口。
- 30 万连接保持期间，两台机器的公网 SSH 都会超时，内网连接不受影响，结束后恢复。原因推测是云主机连接数配额，未进一步确认。
- 没有测试 30 万以上：服务机剩余可用内存约 2.5G，im-platform、MySQL 也占用同一台机器的内存。

### 2.4 HTTP 接口

| 接口 | 并发 | QPS | p50 / p99 | 瓶颈 |
| --- | --- | --- | --- | --- |
| 登录 `/login` | 50 | 82 | 617 ms / 998 ms | 99.9% CPU 花在 BCrypt（cost 10），属于设计内成本 |
| 登录 `/login` | 200 | 57 | 2.4 s / 12.5 s | 同上，排队更严重 |
| 离线拉取 `loadOfflineMessage` | 100 | 258 | 361 ms / 1.7 s | MySQL 260%；用户 1–1000 每人有数百条历史消息，单次响应约 400 KB |

## 3. 压测中发现并修复的问题

1. **启动循环依赖**：`IMClient` ↔ `OfflinePushService` / `DeliveryAckTracker`，应用无法启动。改为 `@Lazy` 注入。
2. **Kafka 消费类型解析错误，导致推送数为 0**：`MQConsumerStarter` 没有解析 `AbstractPullMessageTask<T>` 的类型变量，im-server 收到 `JSONObject` 后抛出 `ClassCastException`，消息全部推送失败。已修复并补充单测 `MQConsumerStarterTypeTest`。
3. **Netty `SO_BACKLOG` 为 5**：建连风暴时 SYN 被丢弃，客户端要等 1 s 以上重传。改为 1024。
4. **私聊发送链路**（+40%）：去掉每会话 `@RedisLock`，改为一个 Lua 脚本同时分配 id/seq、暂存消息、写入待落库集合；批量落库每批 500 条，单次最多循环 1 s；ACK 回执合并成一次 HMGET + 一条 `UPDATE ... IN`；`XssUtil` 先做关键字预筛再跑正则（正则原本占 13% CPU，补充了 2 万条随机用例的等价性测试）。
5. **im-server 推送编码**：WS/TCP 编码器原本每帧 `new ObjectMapper()`；群消息改为只序列化一次，所有接收者共用同一份字节（`EncodedSendInfo`）。推送能力从 ~8 万条/s 提升到 ~22 万条/s，群聊 e2e p99 从十几秒降到 1–5 秒。
6. **群成员查询走 index_merge**：`findByGroupAndUserId` 同时命中两个单列索引，取交集。新增联合索引 `idx_group_user_id(group_id,user_id)`，替换 `idx_group_id`（`db/更新脚本/v_4.3_group_member_index.sql`）。

压测工具自身的问题（已在 boxbench 修复）：
- 建连阶段不发心跳，建连超过 60 s 时，早建立的连接会被服务端判定为心跳超时而断开。
- 单 IP 超过约 15 万连接后，内核分配临时端口时扫描端口表，压测机 sys CPU 达到 98%。改为 `-bindports` 显式指定源端口（`SO_REUSEADDR`，不同目标端口复用同一源端口）。

## 4. 已知问题（未修改）

- 用户上下线时，im-server 对每个不在线的好友都打一条 ERROR 日志“未找到channel”。压测期间两个应用共产生约 7 GB 日志，生产环境建议降级为 DEBUG 或按批汇总。
- 群消息发送仍然是“按群加锁 + 同步写库”，是 10 人小群场景的吞吐瓶颈。
- 登录吞吐受 BCrypt 限制，约 80 QPS/8 核。如需提升，应依赖 refresh token 减少密码登录次数，或独立扩容登录服务，不建议降低 cost。

## 5. 复现

```bash
# 服务机：/opt/boxim 下放 server/ 中的文件和 .env(DB_PW、REDIS_PW)
docker compose up -d
bash run.sh platform; bash run.sh server
# 压测机
cd boxbench && go build -o boxbench .
bash bench.sh priv_max -mode private -from 1 -to 1000 -rounds 7 -qps 0 -drain 30s
bash bench.sh grp1000 -mode group -groups groups.json -gsize 1000 -senders 100 -rounds 30 -qps 0 -drain 60s
bash bench.sh conn300k -mode conn -bindports -from 1 -to 300000 -rate 2000 -hold 120s \
  -ws ws://172.27.0.4:8878/im,ws://172.27.0.4:8871/im,ws://172.27.0.4:8872/im,ws://172.27.0.4:8873/im,ws://172.27.0.4:8874/im,ws://172.27.0.4:8875/im,ws://172.27.0.4:8876/im
bash bench.sh login -mode login -from 1 -to 200000 -c 50 -d 50s
```
