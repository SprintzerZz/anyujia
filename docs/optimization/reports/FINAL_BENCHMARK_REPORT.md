# Box-IM 双服务器全链路性能优化与专项压测总报告

[返回优化文档索引](../README.md)

> **报告日期**：2026-12-22  
> **源码基线**：Git Commit `41ea31f6e89432f6663106bb646ea1d7cfe7efe1` + 工作区最新未提交改动（含 P0/P1 消息保序改造、默认关闭的压测对照组开关及 `group-sync.limit: 500` 调优修复）  
> **压测原则**：全部指标 100% 源自双台腾讯云独立主机（Server A / Server B）私网真实 MySQL 8.0 / Redis 7.2 / Kafka 3.8 KRaft / Nginx / Netty WebSocket 全链路实测原始文件，**严禁估算、插值或编造数据**。

---

## 一、执行摘要与三大核心技术亮点总览

| 专项主题 | 核心验证场景 | 关键优化前基线 | 关键优化后实测结果 | 量化收益 | 完整率 / 正确性 | 详细报告 |
|---|---|---|---|---|---|---|
| **专项一：大群扇出与群聊无锁批写** | 100人 / 500人 / 1000人 / 5000人热群与多群（共 27 组压测，含 A–E 对照与 120s 稳态） | 100人热群 Group A（`@RedisLock`+同步写）：`314.6 TPS`、`30,940 push/s`、HTTP P99 `750.1 ms`、E2E P99 `744.9 ms`；1000人 Group A：`94.0 TPS` | 100人热群 Group E（120s稳态）：**`2,352.0 TPS`**、**`232,456 push/s`**、HTTP P99 **`30.98 ms`**、E2E P99 **`30.97 ms`**、批写 **`224.2 条/批`**；1000人热群：**`587.5 TPS`**、**`585,937 push/s`**（2 分钟实收 7,047 万帧） | 100人发送 **7.48× (+647.6%)**、E2E P99 **-95.8%**、SQL 写次 **-99.55%**；1000人发送 **6.25× (+525.0%)**、HTTP P99 **-79.9%** | 27/27 组 **100.00%** 终端送达率、**100.00%** MySQL 持久化完整率、**0** `seqNo` 缺口 | [GROUP_FANOUT_BENCHMARK.md](GROUP_FANOUT_BENCHMARK.md) |
| **专项二：消息有序性与可靠性保障** | S1–S10 全场景复用真实客户端 `MessageReorderCoordinator` + 真实 Chromium Web UI DOM 验证 | 无保序直接 `push`：真实并发到达乱序 `52.6%~71.1%`（Web UI 注入 `78.6%`）；千人群固定 300ms 补拉 100ms 峰值 `977 req`、`/sync` P99 `203.9 ms`；默认限流 `200/10s` 全员丢帧仅恢复 `60.1%` | 最终提交与真实浏览器 DOM 展示乱序率 **`0.00%`**；10,000 条 1%–30% 重复注入 **`0` 重复展示**；10 类一致性场景 **`0` 非法跳过**；随机抖动+单飞将 100ms 峰值压至 **`208 req`**、P99 **`6.70 ms`**；限流调优至 `500/10s` 后 **`1000/1000`** 恢复；保序额外延迟仅 `avg 2.14 ms / P99 13 ms` | 到达乱序 **100% 归零**；补拉 100ms 峰值 **`-78.7%`**、P99 **`-96.7%`**；瞬时延迟自动取消 **`59.9%~78.5%`** 补拉；客户端额外 CPU 仅 **`+2.9%`** | 乱序/重复/非法跳过均为 **`0`**；中间/尾部/溢出/断线重启恢复率 **`100.00%`** | [MESSAGE_ORDERING_BENCHMARK.md](MESSAGE_ORDERING_BENCHMARK.md) |
| **专项三：海量长连接调优与优雅下线** | 100→300,000 阶梯真实鉴权 WS + 15 分钟稳态 + 心跳 A–D+JFR + 活跃混合 + SIGTERM/SIGKILL 对照 | 心跳 Group A（NIO+普通心跳，10万连接 2万 hb/s）：双 `im-server` CPU **`49.9%`**、单机 Eden 分配 **`113.1 MB/s`**、YGC 5 次（104ms）；10k `SIGKILL` 瞬时断连 `5,000`、重连洪峰 **`3,980 conn/s`**、E2E Max `55,001 ms`、9 重复 | 双 `im-server` 承载 **`300,000` 真实鉴权连接 15 分钟稳态**：存活率 **`99.966%`**、心跳 **`100.00%`**（648 万次）、稳态 CPU **`8.30%`**（P95 `12.45%`）；心跳 Group C/D CPU **`30.1%~30.7%`**、Eden **`11.1 MB/s`**；1k/10k/50k `SIGTERM` 迁移 **`100.00%`**、0 不可用窗口、重连峰值 **`1,024 conn/s`** | 心跳 CPU **`-38.5%~-39.7%`**、Eden 分配 **`-90.2%`**、YGC 停顿 **`-72.1%`**、5万建连 P99 **`-73.7%`**；优雅下线较 SIGKILL 削减 **`74.3%`** 重连洪峰、异常断连归零 | 30万释放后 `channels=0/0`；10万在线活跃混合 E2E P99 **`12.4~14.2 ms`**；SIGTERM 1k/10k/50k 迁移 **`100%`** | [LONG_CONNECTION_BENCHMARK.md](LONG_CONNECTION_BENCHMARK.md) |

---

## 二、实际服务器硬件配置、系统调优与私网性能

### 2.1 双服务器硬件与内核实测对比

| 检查项 | 压测服务器 Server A | 业务服务器 Server B | 说明 |
|---|---|---|---|
| **公网 IP（仅 SSH/文件传输）** | `<SERVER_A_PUBLIC_IP>`（已脱敏） | `<SERVER_B_PUBLIC_IP>`（已脱敏） | 严禁承载压测业务流量 |
| **内网 VPC IP（全部压测流量）** | `172.27.0.3` | `172.27.0.12` | 同可用区低延迟私网 |
| **CPU 型号与核心** | AMD EPYC 9K85 · 8 vCPU (4C × 2T) | AMD EPYC 9K85 · 8 vCPU (4C × 2T) | 双机硬件完全一致，按预定职责分工 |
| **内存容量** | 15 GiB (`15,483 MB`) | 15 GiB (`15,483 MB`) | Server B 需单机同宿全栈中间件 + 4 JVM |
| **磁盘与直写吞吐** | 50G SSD (`dd oflag=direct` **207 MB/s**) | 50G SSD (`dd oflag=direct` **220 MB/s**) | 独立 `/data/mysql`、`/data/kafka` 数据目录 |
| **操作系统与内核** | Ubuntu 24.04.4 LTS / `Linux 6.8.0-138-generic` | Ubuntu 24.04.4 LTS / `Linux 6.8.0-138-generic` | 原生支持 Netty `epoll` |
| **时间同步状态** | NTP synced (`Asia/Shanghai`) | NTP synced (`Asia/Shanghai`) | 跨机 E2E 延迟测算基线准确 |
| **文件描述符 (`nofile` / `file-max`)** | `1,048,576` / `2,097,152` | `1,048,576` / `2,097,152` | 满足 30 万+ 单机 TCP 句柄 |
| **TCP 端口范围 & 连接队列** | `ip_local_port_range = 10000 65000`、`somaxconn = 65535`、`nf_conntrack_max = 1048576` | 同左，叠加 `tcp_tw_reuse = 1`、`tcp_fin_timeout = 15` | 配合 10 监听端口突破单端口 5.5 万源端口限制 |

### 2.2 私网带宽、RTT 与 TCP 重传实测

| 测试方向 | 实测命令 | 平均吞吐量 | RTT / 丢包 / TCP 重传 | 原始数据文件 |
|---|---|---:|---|---|
| **私网 RTT (`A → B`)** | `ping -c 20 172.27.0.12` | — | min `0.030 ms` / **avg `0.048 ms`** / max `0.193 ms`，`0%` 丢包 | — |
| **内网正向 (`A → B`)** | `iperf3 -c 172.27.0.12 -P 4 -t 10 -J` | **`5.61 Gbps`** | 4 流稳定，无链路抖动 | [iperf_fwd.json](../../../bench/raw-results/iperf_fwd.json) |
| **内网反向 (`B → A`)** | `iperf3 -c 172.27.0.12 -P 4 -t 10 -R -J` | **`11.22 Gbps`** | 满足大群广播下行 1024B 突发流量 | [iperf_rev.json](../../../bench/raw-results/iperf_rev.json) |

---

## 三、实际部署拓扑、软件版本与安全边界

### 3.1 实际部署拓扑

```mermaid
flowchart LR
    subgraph A["Server A · 压测机 (172.27.0.3)"]
        BB["Go boxbench\n多进程/多线程并发HTTP+WS\n(多端口绑定突破6万源端口)"]
        NODE["Node.js v22 套件\n真实 MessageReorderCoordinator\n(S1-S10 & 冒烟测试)"]
        MONA["1s 资源监控\nCPU/MEM/NET/TCP/FD"]
    end

    subgraph B["Server B · 业务机 (172.27.0.12)"]
        NGX["Nginx (仅私网 172.27.0.12:8080)\n/api -> 2×im-platform 轮询\n/bench-p1,/bench-p2 -> 内部故障/指标"]
        P1["im-platform-1\n127.0.0.1:18888 (mgmt 18889)\n-Xmx1536m G1GC"]
        P2["im-platform-2\n127.0.0.1:18898 (mgmt 18899)\n-Xmx1536m G1GC"]
        S1["im-server-1 (serverId=1)\nWS: 8878,8871-8874 (5端口)\nHealth: 18880 · -Xmx2g~2.8g"]
        S2["im-server-2 (serverId=2)\nWS: 8888,8881-8884 (5端口)\nHealth: 18881 · -Xmx2g~2.8g"]
        subgraph MW["Docker 中间件 (严格仅绑定 127.0.0.1 · 零公网暴露)"]
            MYSQL["MySQL 8.0\n127.0.0.1:3306\n3G BufferPool"]
            REDIS["Redis 7.2\n127.0.0.1:6379\n2.5G · Lua发号/暂存/路由"]
            KAFKA["Kafka 3.8.0 KRaft\n127.0.0.1:9092\n单分区节点Topic+DLQ"]
            MINIO["MinIO\n127.0.0.1:9000"]
        end
        MONB["1s 资源与中间件监控\nJVM/GC/DirectMem/Kafka Lag\nRedis/MySQL QPS/暂存积压"]
    end

    BB -->|私网 HTTP| NGX
    NODE -->|私网 HTTP| NGX
    NGX --> P1 & P2
    P1 & P2 --> REDIS & MYSQL & KAFKA
    KAFKA --> S1 & S2
    REDIS <--> S1 & S2
    BB <-->|私网 WS 直连10端口| S1 & S2
    NODE <-->|私网 WS| S1 & S2
```

### 3.2 软件版本与源码版本

| 组件 | 版本 | 备注 |
|---|---|---|
| **Box-IM 源码** | `box-im 4.0.0` (`41ea31f6` + 工作区改动) | 含 `im-common` / `im-client` / `im-platform` / `im-server` / `im-web` / `im-uniapp` |
| **JDK / Spring Boot** | OpenJDK 17 (`17.0.20` 构建 / Ubuntu `openjdk-17` 运行) / Spring Boot `3.3.1` | 统一 G1GC (`-XX:+UseG1GC -XX:MaxGCPauseMillis=100 -XX:+AlwaysPreTouch`) |
| **核心 Java 依赖** | Netty (`netty-all` + `netty-transport-native-epoll`)、MyBatis-Plus `3.5.7`、Redisson `3.21.3`、Druid `1.1.22` | 见 [pom.xml](../../../pom.xml) 与 [im-server/pom.xml](../../../im-server/pom.xml) |
| **中间件（Docker）** | `mysql:8.0`、`redis:7.2`、`apache/kafka:3.8.0` (KRaft)、`minio/minio:latest` | 均仅绑定 `127.0.0.1`，公网不可达（见 [docker-compose.yml](../../../bench/deploy/docker-compose.yml)） |
| **反向代理与压测工具** | Nginx (`172.27.0.12:8080`)、Go `boxbench`、Node.js `v22.14.0`、Python 3 + `matplotlib` | 预灌 200,000 测试用户、50,000 好友环、10×100 / 2×500 / 3×1000 / 1×5000 测试群 |

### 3.3 阶段 3.4 端到端冒烟验证（[smoke.json](../../../bench/raw-results/smoke.json)）

压测启动前实测通过全部 10 项全链路校验：
- 双 `im-platform` 均分流量：`18888` 与 `18898` 精确 `26 : 26`；双 `im-server` 均分连接：`node0` 与 `node1` 精确 `50 : 50`；
- 10 人私聊发送/接收/ACK/撤回（`20/20`、`recallCode=200`）；
- 100 人群聊发送/接收/撤回/序列连续校验（`990/990`、`seqsContinuous=true`）；
- 离线消息拉取、断线重连、`/sync` 补拉、`/sync/tail` 校验及真实 `MessageReorderCoordinator` 串行提交（`strictOrder=true`、`coordContinuousSeqNo=6`）。

---

## 四、三大专项核心图表与实测结果全景

### 4.1 专项一：大群扇出与群聊无锁批写（图 1 – 图 5）

- **100 人热群优化演进（50 并发、128B）**：
  - Group A（原始 `@RedisLock` + 同步写库，3 轮均值）：`314.6 TPS` / `30,940 push/s` / HTTP P99 `750.1 ms` / E2E P99 `744.9 ms`；
  - Group B（Lua 无锁发号 + Redis 暂存 + MySQL 批写）：`786.4 TPS (+150%)` / HTTP P99 `121.0 ms (-83.9%)`，但因下游逐人序列化导致业务机 CPU 冲顶 `99.9%`、E2E P99 飙升至 `11,602.3 ms`；
  - Group C（叠加路由聚合 + `EncodedSendInfo` 广播帧预编码复用）：`1,260.2 TPS` / `123,928 push/s` / E2E P99 骤降 **`-99.1%`** 至 `101.7 ms`；
  - Group E（叠加日志降噪，30s 预热 + 120s 持续稳态）：**`2,352.0 TPS`（7.48× A）**、**`232,456 push/s`（7.51× A）**、HTTP P99 **`30.98 ms`（-95.9%）**、E2E P99 **`30.97 ms`（-95.8%）**、批写均值 **`224.2 条/批`**（SQL 写入降 **`99.55%`**）。
- **1000 人与 5000 人大群容量**：1000 人热群 120s 稳态达成 **`587.5 TPS`（6.25× Group A）**、实际终端推送 **`585,937 条/秒`**（2 分钟实收 **70,470,459 帧**）；10 并发发送下 E2E P99 仅 **`47.5 ms`**（`344,390 push/s`）；5000 人超大群稳定推送 **`371,590 条/秒`**。全部 27 组测试送达率与 MySQL 持久化完整率均 **`100.00%`**。

![图1：群规模与推送吞吐量](../charts/01_group_size_vs_throughput.png)
![图2：优化前后吞吐量与P99](../charts/02_ablation_throughput_p99.png)
![图3：各阶段CPU使用率](../charts/03_stage_cpu_utilization.png)
![图4：Redis暂存及MySQL落库积压](../charts/04_redis_staging_mysql_backlog.png)
![图5：Kafka消费积压](../charts/05_kafka_consumer_lag.png)

### 4.2 专项二：消息有序性与可靠性保障（图 6 – 图 10）

- **真实客户端重排 + 真实浏览器 DOM 验证**：在双 `im-platform` 发号后、发 Kafka 前注入 `0~200ms / 30%` 及 `0~500ms / 50%` 延迟，实测 100 人（10,000 条）与 1,000 人群原始到达乱序率高达 **`66.20% ~ 71.09%`**（真实 Chrome Web UI 叠加丢帧/重复达 **`78.61%`**），经真实 `MessageReorderCoordinator` 重排后**最终连续提交乱序率与真实 DOM 插入逆序率均为 `0.00%`**，重排等待 P99 `318~424 ms`。
- **端到端可靠性闭环**：
  - 重复幂等（S2）：10,000 条 × 1%/5%/10%/30%（共注入 3,818 条重复帧 + 10,000 次 HTTP/WS 回声竞态）→ **`0` 重复展示**；
  - 缺失与尾部恢复（S3/S4）：100/1000 人随机丢 `1%/5%/10%`、连续丢 `1~200` 条、私聊 ACK 超时重发（`16,172 ms`）、尾丢 `1/5/10` 条 × 4 触发路径（`124~215 ms`）→ 全部 **`100.00%`** 恢复；
  - 异步落库与合法缺口一致性（S5）：10 类场景（中途入群、退群边界、250 天过期、先撤回后原消息、删会话、Redis 未落库、1.5s 事务提交前并发窗口、`flushPending` 异常、Redis 异常、DB 异常）→ **合法缺口误判率 `0.00%`，非法跳过 `0`**；
  - 千人群补拉风暴治理（S6）：300~800ms 随机抖动 + 单飞/冷却/全局 3 并发使完全丢帧的 100ms 补拉峰值由 **`977` 降至 `208`（-78.7%）**、`/sync` P99 由 **`203.9 ms` 降至 `6.70 ms`（-96.7%）**；瞬时 400ms/500ms 延迟下自动取消 **`78.5% / 59.9%`** 无效补拉；
  - 性能回归（S10）：不注入人为延迟的真实双实例并发下，自然到达乱序已达 `52.6%~54.8%`，引入完整 P0/P1 保序机制将其彻底归零，客户端额外延迟仅 **`avg 2.14 ms / P50 0 ms / P99 13 ms`**、额外 CPU 仅 **`+2.9%`**。

![图6：原始乱序率与最终乱序率](../charts/06_raw_vs_final_out_of_order_rate.png)
![图7：消息恢复成功率及延迟分布](../charts/07_recovery_rate_and_latency.png)
![图8：固定补拉与随机抖动请求分布](../charts/08_storm_fixed_vs_jitter_distribution.png)
![图9：补拉峰值下降比例](../charts/09_storm_peak_reduction_ratio.png)
![图10：保序机制额外性能开销](../charts/10_ordering_overhead_regression.png)

### 4.3 专项三：海量长连接与优雅下线（图 11 – 图 14）

- **30 万真实鉴权长连接 15 分钟稳态**：双 `im-server` 各承载 150,000 连接（10 监听端口），建连速率 **`3,996 conn/s`**、建连成功率 **`100.00%`**、15 分钟连续保持存活率 **`99.966%`**（299,898/300,000）、心跳成功率 **`100.00%`**（6,479,897 次）、业务机纯稳态 CPU 均值 **`8.30%`**（P95 `12.45%`），从 100 升至 300,000 连接整机物理内存净增 `1,190 MB`（全栈均摊约 **`4.06 KB/连接`**，双机 Old 区增量 `~7.6 KB/连接`），关闭后句柄与连接 `0/0` 归零。
- **心跳 CPU 消融与 JFR 热点验证**：100,000 连接高频 5s 心跳（`20,000 hb/s`，无 JFR 干扰纯稳态）下，由 Group A（NIO + 独立编解码 + 普通心跳）演进至 Group C/D（Epoll + 共享编解码 + 预编码心跳）：双 `im-server` CPU 由 **`49.9%` 降至 `30.1%~30.7%`（-38.5% ~ -39.7%）**，单机 Eden 分配速率由 **`113.1 MB/s` 骤降至 `11.1 MB/s`（-90.2%）**，YGC 停顿降 **`72.1%`**，双机 RSS 节省 `247 MB`；5 万连接 JFR Profile 证实 Group A 顶层热点（`MessageProtocolEncoder.encode`、`POJOPropertiesCollector.collectAll`、`SelectorImpl.lockAndDoSelect`）在 Group D 中 **100% 消失**，且建连 P99 从 `24.63 ms` 降至 **`6.47 ms`（-73.7%）**。
- **活跃混合容量与优雅下线**：10,000 / 50,000 / 100,000 在线叠加 `1%/5%/10%` 活跃私聊（`479~978 QPS`）及 `5/s` 连接抖动时，E2E P99 稳定在 **`12.4~14.2 ms`**；双 `im-server` 在 1k / 10k / 50k 连接持续 200 QPS 流量下执行 `SIGTERM` 优雅下线，**迁移成功率均 `100.00%`、`0` 异常断连、`0 秒` 不可用窗口、进程退出 `7.56~8.12s`**；相较 10k `SIGKILL` 崩溃（`5,000` 瞬时异常断连、`3,980 conn/s` 3.9× 重连洪峰、9 条重复消息、E2E Max `55,001 ms`），优雅下线将单秒重连洪峰削减 **`74.3%`**（`1,024/s`）并将 E2E Max 压在 **`27.0 ms`**。

![图11：长连接数量与CPU、内存关系](../charts/11_long_conn_cpu_memory.png)
![图12：心跳优化前后CPU对比](../charts/12_heartbeat_cpu_ablation.png)
![图13：优雅下线迁移延迟分布](../charts/13_graceful_drain_migration_latency.png)
![图14：SIGTERM与SIGKILL恢复效果对比](../charts/14_sigterm_vs_sigkill_recovery.png)

---

## 五、资源利用率与全链路瓶颈归因分析

| 压测阶段与负载 | Server B (业务机) CPU / 内存 | Server A (压测机) CPU | 中间件压力 (Redis / MySQL / Kafka) | 精确瓶颈归因 |
|---|---|---|---|---|
| **专项一 Group A（100人热群）** | `52.0%` / 充裕 | `9.2%` | Redis 低 / MySQL 逐条写锁等待 | **`im-platform` 群级 Redisson 分布式锁串行化 + 同步单条写库** |
| **专项一 Group B（无锁但无帧复用）** | **`89.5% / P95 99.9%`** | `17.4%` | Kafka Lag 显著积压 | **`im-server` 逐接收者重复序列化耗尽 CPU**，非生产端瓶颈 |
| **专项一 Group E（1000人 128B 50并发）** | **`92.0% / P95 99.5%`** | **`85.5%`** | Redis `7.6k QPS` / MySQL `1.5k QPS` / 暂存峰 340 | **双端 8 vCPU 协同逼近协议帧与 socket 吞吐拐点（~58.6 万/秒）** |
| **专项一 Group E（1000人 1024B 大包）** | `59.0%` | **`80.8%`** | Redis/MySQL 轻载 | **瓶颈位于压测机 Server A（>320 MB/s JSON 解析与网卡收包）**，业务机仍有余量 |
| **专项一 100/200 并发发送者或 5000 人群** | `64%~75%` | `67%~71%` | Kafka 出现短暂消费积压（排空后归零） | **上游无锁生产速率高于下游单节点 Kafka 单分区串行消费推送速率（~55–58 万/s 上限）** |
| **专项三 30 万真实连接 15 分钟稳态** | **`8.30% / P95 12.45%`**，`13.26 / 15.1 GiB` | `14.8%` | Redis 轻载、FD 峰 `304,352` | **CPU 极充裕，单机上限受 15 GiB 物理内存（含同宿中间件）约束**；若中间件独立部署可线性扩展至更高规模 |
| **专项三 10 万连接 5s 高频心跳 (A vs D)** | A: `11.4%` (`im-server` `49.9%`) → D: `9.4%` (`30.7%`) | `19.2%` | 无外部瓶颈 | **A 组瓶颈在每帧 Jackson 反射分配（`113 MB/s` Eden）与 NIO 锁；C/D 组消除后转入内核 epoll 正常收发** |

---

## 六、压测发现的真实问题、现场保留、修复与回归测试

### 6.1 发现的真实代码/配置问题与修复闭环

1. **【生产配置缺陷】千人群全员缺口补拉下 `group-sync.limit = 200/10s` 触发重试耗尽（恢复率仅 60.1%）**
   - **保留失败现场**：[s6_group_D.json](../../../bench/raw-results/topic2/s6_group_D.json)。1,000 人同时丢失同一条 WS 帧时，客户端 6 次指数退避窗口总时长约 `31s`，而原默认 `200/10s`（20 QPS/群）仅能放行约 `600` 次有效补拉，剩余 `399` 名成员在 6 次重试耗尽后停止自动补拉（恢复率 `601/1000`）。
   - **根因与修复**：将 [application.yml](../../../im-platform/src/main/resources/application.yml#L90-L92) 中 `im.rate-limit.group-sync.limit` 由 `200` 调整为 **`500`**（窗口 `10s`，即 50 QPS/群），同步更新压测部署默认值 [manage_server_b.sh](../../../bench/deploy/manage_server_b.sh#L77)。
   - **复测验证**：[s6_group_D_fixed500.json](../../../bench/raw-results/topic2/s6_group_D_fixed500.json) 实现 **`1,000 / 1,000（100.00%）`** 全员恢复，`/sync` P99 `31.5 ms`，同时将极端风暴下 DB 峰值严格锁死在 50 QPS 以内。
2. **【架构验证发现】无锁批写必须与下游广播帧复用配套生效**
   - Group B 实测暴露：仅消除群级锁而不在 `im-server` 复用预编码广播帧，会导致下游 CPU 飙至 `99.9%`、E2E P99 恶化至 `11.6s`；配套 `EncodedSendInfo` 帧复用（Group C/E）后 E2E P99 立即回落至 `31.0 ms`（`-99.7% vs B`）。
3. **【部署与压测工程问题修复】**
   - Kafka KRaft 挂载目录 `/data/kafka` 属主不匹配导致 `bootstrap.checkpoint.tmp` 权限失败 → 在 [deploy_server_b.py](../../../bench/scripts/deploy_server_b.py) 中增加 `chown -R 1000:1000 /data/kafka`；
   - `AuthInterceptor` 拦截内部压测路径 → 在压测专用配置 [application-bench-platform.yml](../../../bench/deploy/application-bench-platform.yml) 放行 `/bench/fault/**`，并仅通过私网 Nginx 暴露，同时生产默认 `im.bench.fault.enabled=false` 完全关闭该控制器；
   - `boxbench` 压测脚本修复 S9 跨轮历史消息误计入与 S3 连续丢帧发送者分母统计口径，并全量复跑通过。

### 6.2 单元测试回归验证（修改后全量重跑）

| 测试套件 | 执行命令 | 退出码 | 用例统计 | 限制说明 |
|---|---|---:|---|---|
| **Java 后端核心单测** (`im-platform` + `im-server` + 上游模块) | `. .\build-env.ps1; mvn -pl im-platform,im-server -am test` | **`0`** | **41 / 41 通过**（`im-platform` 38 个 + `im-server` 3 个，0 失败 / 0 错误 / 0 跳过） | 纯 Mockito/JUnit 单测，不依赖外部容器 |
| **前端真实保序协调器双端单测** (`im-web` TS + `im-uniapp` JS) | `node --test im-web/tests/messageReorder.test.mjs` | **`0`** | **14 / 14 通过**（`im-web` 7 个 + `im-uniapp` 7 个，0 失败 / 0 跳过） | 真实源码直跑，含并发、溢出、退避、尾校验 |

---

## 七、完整复现命令清单

脚本和配置位于[压测套件](../../../bench/)。请先阅读[复现指南](../guides/BENCHMARK.md)，再按以下顺序在同规格双机测试环境中执行。

```powershell
# 1. 本地构建最新 JAR（含 JDK 17 与全量单测）
. .\build-env.ps1; mvn -pl im-platform,im-server -am package

# 2. 部署 Server B（中间件仅绑 127.0.0.1 + 灌库 + 双实例启动）与 Server A（编译 Go boxbench + Node 套件）
$env:PYTHONUTF8=1; python bench/scripts/deploy_server_b.py
$env:PYTHONUTF8=1; python bench/scripts/deploy_server_a.py

# 3. 阶段 3.4 冒烟测试
$env:PYTHONUTF8=1; python bench/scripts/ssh_helper.py exec A "node /opt/boxbench/scripts/smoke_test.mjs"

# 4. 运行三大专项压测（自动采集双机 1s 监控并回传全部原始数据至 bench/raw-results/）
$env:PYTHONUTF8=1; python bench/group-fanout/run_topic1.py
$env:PYTHONUTF8=1; python bench/message-ordering/run_topic2.py
$env:PYTHONUTF8=1; python bench/message-ordering/run_topic2_fixes.py
$env:PYTHONUTF8=1; python bench/long-connection/run_topic3.py

# 5. 生成全部 14 张实测图表并审计汇总原始指标
$env:PYTHONUTF8=1; python bench/scripts/build_all_charts_remote.py
$env:PYTHONUTF8=1; python bench/scripts/summarize_raw.py

# 6. 回归测试（后端 + 前端）
. .\build-env.ps1; mvn -pl im-platform,im-server -am test
node --test im-web/tests/messageReorder.test.mjs
```

---

## 八、未验证项目、实验限制与诚实声明

1. **单业务机同宿限制**：本次受两台服务器硬件预算约束，Server B 单机（8 vCPU / 15 GiB）同时宿主机运行了 `2×im-platform`、`2×im-server`、MySQL 8.0、Redis 7.2、Kafka 3.8 KRaft、MinIO 及 Nginx；若将中间件与业务节点拆机独立部署，实际吞吐上限与长连接容量将显著高于本报告实测值。
2. **历史基线 `58be3e1f` 的同构还原说明**：Git 历史 `58be3e1f` 为早期 Redis List MQ 架构，不兼容当前 Kafka 拓扑与新协议；为严守“单一变量”原则，专项一 Group A 与专项三 Group A 通过同构开关精确还原其核心瓶颈代码路径（`@RedisLock`+同步写库、每连接独立编解码+每帧 `new ObjectMapper()`+JDK NIO+普通心跳+热路径 `log.info`），所有开关默认关闭，详见 [故障注入与对照开关说明](../guides/FAULT_INJECTION.md)。
3. **专项三 5 万连接 JFR 采样开销声明**：为抓取真实 CPU 热点堆栈，仅在 5 万连接 Group A 与 Group D 开启了 25s `jcmd JFR.start settings=profile`，Profile 采样本身引入约 ~10% CPU 开销；故报告中**全部心跳 CPU 降幅量化口径（`-38.5% ~ -39.7%`）均严格采自无 JFR 干扰的 10 万连接纯净稳态对照组**。
4. **专项二 S5 退群重入业务规则说明**：当前业务代码 `GroupServiceImpl.invite` 对已退群成员通过软删恢复重邀与纯新入群逻辑在压测环境存在好友关系及成员唯一约束前提，本次已完整验证退群后 `quitTime` 历史可见边界截断与中途新入群 `syncStartSeqNo` 跳过机制；复杂多次反复进退群的区间分段合并可作为后续业务迭代增强点。
5. **优雅下线瞬时切链窗说明**：纯 WebSocket 推送不开启客户端 `/sync` 补拉时，`SIGTERM` 优雅迁移在毫秒级“断旧连 → 连新节点覆盖 Redis 路由”窗口内仍存在 `0.29%~1.34%` 实时帧落窗（见专项三表）；实际生产端开启客户端 P0/P1 保序与 `/sync` 补拉（已在专项二 S9 实测验证）可确保该类落窗消息 **100.00%** 补齐且零乱序。
6. **未执行破坏性云操作**：两台计费云服务器均保持运行状态，未自动销毁、释放或关机；Git 仓库未执行任何 `commit` / `push` / `merge`。

---

## 九、全部交付物索引

- 专项一报告：[GROUP_FANOUT_BENCHMARK.md](GROUP_FANOUT_BENCHMARK.md)
- 专项二报告：[MESSAGE_ORDERING_BENCHMARK.md](MESSAGE_ORDERING_BENCHMARK.md)
- 专项三报告：[LONG_CONNECTION_BENCHMARK.md](LONG_CONNECTION_BENCHMARK.md)
- 14 张实测图表：[专项一至三图表](../charts/)
- 全量原始压测数据：[bench/raw-results/](../../../bench/raw-results/)
