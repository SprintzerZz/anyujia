# Box-IM P2 双服务器专项压测报告

[返回优化文档索引](../README.md)

> **脱敏声明**：本文档不包含任何真实公网 IP、SSH 凭据或数据库/中间件口令；全部数据均来自双机 VPC 内网真实集成压测及真实本地存储引擎实测，原始记录归档于 [`bench/raw-results/p2/`](../../../bench/raw-results/p2/)。

---

## 一、测试环境与部署拓扑

| 角色 | 硬件规格 | 操作系统 / 内核 | 运行环境与组件 | 内网通信 |
|---|---|---|---|---|
| **Server A（压测机）** | AMD EPYC 9K85 · 8 vCPU · 15,483 MB RAM · 50 GB SSD | Ubuntu 24.04.4 · Linux 6.8.0 | Go 1.22.2（BoxBench）、Node v22.14.0、Python 3 + matplotlib、iperf3 | VPC 私网（`<SERVER_A_PRIVATE_IP>`） |
| **Server B（业务机）** | AMD EPYC 9K85 · 8 vCPU · 15,483 MB RAM · 50 GB SSD | Ubuntu 24.04.4 · Linux 6.8.0 | JDK 17.0.21、Docker 29.1.3、Nginx 1.24.0；`im-platform ×2`、`im-server ×2`、Kafka 3.8.0、Redis 7.2、MySQL 8.0、MinIO | VPC 私网（`<SERVER_B_PRIVATE_IP>`） |

- **内网链路实测**（[`network_env.json`](../../../bench/raw-results/p2/network_env.json)）：
  - `ping`：min `0.039 ms` / **avg `0.071 ms`** / max `0.190 ms`（`0%` 丢包）
  - `iperf3 -P 4`：A→B **`5.88 Gbps`**、B→A **`5.86 Gbps`**
- **安全隔离**：MySQL（3306）、Redis（6379）、Kafka（9092）、MinIO（9000）全部仅绑定 `127.0.0.1`，不暴露公网或内网非本机访问；Prometheus 抓指标端口仅经 Nginx 暴露于 VPC 私网。
- **基线数据**：200,000 用户、50,000 条好友关系、16 个群（`10×100`、`2×500`、`3×1000`、`1×5000`）、10,000 条群成员区间回填记录；压测 C 专项额外构造 **510,275 行** `im_group_member_interval` 真实 B+Tree 规模。
- **本地存储基准**：App 端使用真实磁盘 WAL SQLite（Node），Web 端使用本机 **Chromium 158** 真实 IndexedDB（`Dexie v6` + 实际 [`im-web/src/db/indexedDb.ts`](../../../im-web/src/db/indexedDb.ts)）。

---

## 二、专题 A：Kafka 多分区与消费并行度优化

![Kafka 多分区与消费并行度对照](../charts/p2_01_kafka_multipartition_ab.png)

原始数据：[`p2_kafka_all_summaries.json`](../../../bench/raw-results/p2/kafka/p2_kafka_all_summaries.json) · [`dlq_multipartition_alignment.json`](../../../bench/raw-results/p2/kafka/dlq_multipartition_alignment.json)

### 2.1 对照矩阵核心数据（17 组实测）

| 配置组 | 场景 | 发送 TPS | 实际推送吞吐 | HTTP P99 | E2E P50 | E2E P99 | 投递完整率 | 落库完整率 | Server B CPU |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `P=1/C=1/Pub=1`（P1 基线） | 10×100 多群并发 | 1,995.4 | 174,510/s | 1,120.4 ms | 10,946.1 ms | 18,390.0 ms | 100.00% | 100.15% | 97.7% |
| `P=2/C=2/Pub=2` | 10×100 多群并发 | 1,728.8 | 159,231/s | 1,219.0 ms | 5,401.4 ms | 10,955.7 ms | 100.00% | 100.36% | 97.5% |
| **`P=4/C=4/Pub=4`（P2 默认）** | **10×100 多群并发** | **1,686.3** | **166,939/s** | **1,518.0 ms** | **582.0 ms** | **1,463.8 ms** | **100.00%** | **100.02%** | **98.2%** |
| `P=8/C=4/Pub=4` | 10×100 多群并发 | 1,688.3 | 165,678/s | 1,376.8 ms | 557.7 ms | 1,410.7 ms | 100.00% | 100.11% | 97.5% |
| `P=1/C=1/Pub=1` | 2×500 多群并发 | 1,241.3 | 436,025/s | 539.2 ms | 18,283.8 ms | 25,749.1 ms | 100.00% | 100.00% | 95.4% |
| `P=2/C=2/Pub=2` | 2×500 多群并发 | 1,285.5 | 420,752/s | 465.3 ms | 25,061.0 ms | 35,334.8 ms | 100.00% | 100.00% | 94.5% |
| `P=4/C=4/Pub=4` | 2×500 多群并发 | 1,091.8 | 408,644/s | 566.8 ms | 14,716.9 ms | 22,858.4 ms | 100.00% | 100.00% | 99.5% |
| `P=8/C=4/Pub=4` | 2×500 多群并发 | 1,410.4 | 288,664/s | 376.1 ms | 36,160.9 ms | 60,000.0 ms | 100.00% | 100.00% | 52.9% |
| `P=1/C=1/Pub=1` | 3×1000 大群并发 | 757.4 | 431,738/s | 926.1 ms | 41,907.1 ms | 53,567.7 ms | 100.00% | 100.00% | 90.3% |
| **`P=2/C=2/Pub=2`** | **3×1000 大群并发** | **601.9** | **477,538/s** | **1,008.1 ms** | **12,063.1 ms** | **27,630.4 ms** | **100.00%** | **100.00%** | **92.8%** |
| `P=4/C=4/Pub=4` | 3×1000 大群并发 | 634.3 | 427,800/s | 1,032.0 ms | 21,359.2 ms | 33,147.9 ms | 100.00% | 100.00% | 84.5% |
| `P=8/C=4/Pub=4` | 3×1000 大群并发 | 689.8 | 426,833/s | 867.0 ms | 28,277.4 ms | 47,870.6 ms | 100.00% | 100.00% | 84.0% |
| `P=1/C=1/Pub=1` | 1×1000 单热群对照 | 560.5 | 557,556/s | 461.3 ms | 1,026.5 ms | 4,677.2 ms | 100.00% | 100.00% | 87.4% |
| `P=2/C=2/Pub=2` | 1×1000 单热群对照 | 549.3 | 546,309/s | 557.4 ms | 1,553.4 ms | 4,850.9 ms | 100.00% | 100.00% | 89.3% |
| **`P=4/C=4/Pub=4`** | **1×1000 单热群对照** | **566.3** | **558,222/s** | **448.4 ms** | **735.7 ms** | **2,442.2 ms** | **100.00%** | **100.00%** | **91.2%** |
| `P=8/C=4/Pub=4` | 1×1000 单热群对照 | 553.6 | 550,578/s | 735.4 ms | 1,406.9 ms | 4,280.3 ms | 100.00% | 100.00% | 87.0% |
| `P=4/C=4/Pub=4`（120s 稳态） | 3×1000 超负荷持续 | 556.0 | 205,383/s | 1,087.7 ms | 53,957.0 ms | 60,000.0 ms | 87.38% | 100.00% | 75.0% |

> **关键发现**：
> 1. **10×100 多群并发收益最显著**：`P=1/C=1` 下单分区队头阻塞导致 `E2E P50 = 10.95 s`、`P99 = 18.39 s`；切至 P2 默认 `P=4/C=4/Pub=4` 后降至 **`E2E P50 = 582.0 ms`（-94.7%）**、**`P99 = 1,463.8 ms`（-92.0%，降低 12.6×）**，全部保持 `100.00%` 终端投递率；`P=8/C=4` 仅微降至 `1,410.7 ms`，验证 8 vCPU 单机上 `C=4` 已达合理拐点。
> 2. **为何 `P=1` 下 HTTP TPS 略高于 `P=4`**：在 Server B CPU 接近 98% 饱和时，`P=1` 的 `im-platform` HTTP 接收线程抢占更多 CPU，将未消化流量堆积在 Kafka 队列（18.4 s 延迟）；`P=4` 的 4 个消费线程实时消耗 CPU，将“隐式积压”转化为 `1.46 s` 的真实端到端投递。
> 3. **单热群负对照保持单分区有序与峰值**：`1×1000` 全部以 `g:{groupId}` 为 key 落入同一分区，`P=4` 推送仍达 **`558,222/s`**（E2E P99 `2,442.2 ms`）。

### 2.2 4 分区 DLQ 对齐实测与超负荷缺陷记录

- **干净 4 分区 DLQ 对齐验证**（注入 32 条不同 key 的非法 JSON 毒消息）：
  - `im_kafka_consume_errors_total{topic="im.message.group.node"}` = **`32.0`**
  - `im_kafka_dlq_published_total{topic="im.message.group.node.dlq"}` = **`32.0`**
  - `im.message.group.1.dlq` 分区偏移量分布：**`P0: 9, P1: 7, P2: 7, P3: 8`**（`4s` 采样窗口内落盘 31 条、全部 4 个分区均有精确同分区死信路由）。
- **真实超负荷缺陷发现**：`3×1000` 120s 稳态超负荷（需求 `~600k/s` > 单机承载）在 `35s` 排空窗口结束后断开 3,000 个 WS 连接，剩余 8,258 条 Kafka 积压消息触发 `GroupMessageProcessor` 高频打印 `ClosedChannelException` 堆栈（**5 分钟产生 179 MB 日志**），进而拖慢消费线程并使消费者组退组（`STATE=Empty`）。建议后续为 `ClosedChannelException` 补齐日志采样/限流（或在热路径开关下仅统计计数）。

---

## 三、专题 B：线上可观测性（Prometheus + 告警规则）

![Prometheus 可观测性与指标上报开销](../charts/p2_02_prometheus_observability_storm.png)

原始数据：[`p2_observability.json`](../../../bench/raw-results/p2/observability/p2_observability.json)

| 验证项 | 实测方式 | 实测结果 | 告警/验收结论 |
|---|---|---|---|
| **B1 客户端乱序与重排等待直方图** | 40 真实 WS 客户端 + 200 条消息注入 `45%` / `0~600 ms` 延迟，经 `POST /message/sync/metrics` 上报 | `received=8,000`（`40×200` 零丢），`out_of_order=6,392`（**`79.9%`**），`gap_pull_triggered=195`，`gap_pull_cancelled=229`；直方图估算 `P50=421.9 ms` / **`P99=622.4 ms`**（3,720 样本） | `ImClientOutOfOrderRateHigh` (**✓**) / `ImClientReorderWaitP99High` (**✓**) |
| **B2 服务端滑窗风暴检测** | `STORM_THRESHOLD=30`/实例，120 并发 `/message/group/sync` 打向双 `im-platform` | `sync_accepted_delta=120`，**`storm_burst_window_delta=2`**（双实例各触发 1 次），`sync_duration_p99=165.54 ms` | `ImGroupSyncStormDetected` (**✓**) |
| **B2-RateLimit 限流拒绝联动** | `RATE_LIMIT=true`, `SYNC_GROUP_LIMIT=20/10s`，并发 60 次群补拉 | 放行 `20`，拦截 **`40`**；`im_rate_limit_rejected_total = 40.0`（`10+30`），`im_sync_storm_detected_total{trigger="rate_limit"} = 40.0`（`10+30`） | 精准计数 (**✓**) |
| **B3 异步落库未确认告警** | 空群 `103` 注入 `holdBatchFlush=true` + `failSyncFlush=true`，发起 15 次基线 `/sync` | **`15/15` 响应返回 `confirmed=false`**，`im_sync_requests_total{outcome="unconfirmed"}=+15`，`im_sync_flush_pending_total=+30` | `ImSyncUnconfirmedRatioHigh` (**✓**) |
| **B4 指标基数治理** | 抓取双 `im-platform` + 双 `im-server` 全量指标 | 在线通道 `20+20=40`，`consumer_concurrency=4+4`，`dlq_published_total=32`；动态节点 Topic（如 `.1`/`.2`）全部归一化为 `.node`，**零未归一化高基数标签** | 基数治理 (**✓**) |
| **B5 指标上报吞吐开销** | 10 并发持续 15s 压测 `POST /message/sync/metrics`（模拟 3,000 客户端/30s） | `1,530/1,530` 成功（`0` 错误），实际 **`101.7 QPS`**，`avg=2.99 ms`，`P50=2.73 ms`，`P95=4.64 ms`，**`P99=6.81 ms`** | 低开销可上线 (**✓**) |
| **规则语法校验** | `prom/prometheus:v2.53.0 promtool check rules alert_rules.yml` | `SUCCESS: 6 rules found` | 语法通过 (**✓**) |

---

## 四、专题 C：多次反复进退群可见区间合并

![50 万行区间表 SQL 性能压测](../charts/p2_03_multi_rejoin_500k_sql_perf.png)

原始数据：[`p2_intervals_summary.json`](../../../bench/raw-results/p2/intervals/p2_intervals_summary.json)

### 4.1 六项正确性边界全通过（6/6）

| 用例 | 场景 | 关键断言 | 结果 |
|---|---|---|---|
| **C1** | 真实 `/group/*` API：入群前 → 第 1 段 → 退群 → 离群真空期 → 重入 → 第 2 段 | 可见 `seq=[3,4,5,6,11,12]`，`/sync` 返回 `skipRanges=[{1,2},{7,10}]`；`preSeq=2` 与离群 `away=[7,8,9]` 在 `/sync`、`/history`、`/loadOfflineMessage` **零泄漏**；DB 行数 `2`（1 闭 1 开） | **PASS** |
| **C2** | 5 段不连续进退且当前已退群（`seq 14, 15` 在退群后发出） | `serverMaxSeqNo=13`（精确截断），`visibleSeqs=[3,5,7,9,13]`，`skipRanges=[{1,2},{4,4},{6,6},{8,8},{10,12}]` | **PASS** |
| **C3** | 跨 60 天保留期裁剪（1 段全过期、1 段部分过期、1 段活跃） | `syncStartSeqNo=3`，`visibleSeqs=[3,4,11,12,13,14,15]`，`skipRanges=[{1,2},{5,10}]` | **PASS** |
| **C4** | 成员已在群时重复邀请幂等性 | 接口返回 `200`，DB `quit_time IS NULL` 活跃区间仍保持 **`1` 条** | **PASS** |
| **C5** | 群聊解散关闭全部开放区间 | 解散后 DB `quit_time IS NULL` 剩余 **`0` 条** | **PASS** |
| **C6** | 旧数据无区间记录（表空回退 `createdTime`） | `syncStartSeqNo=11`，`visibleSeqs=[11,12,13,14,15]`，`skipRanges=[{1,10}]` | **PASS** |

### 4.2 510,275 行真实规模 `EXPLAIN` 与 40 并发压测（热态）

- **索引审计（`total_interval_rows = 510,275`）**：
  - `WHERE group_id=990002 AND user_id=60021 ORDER BY join_time ASC`：`type=ref`，命中 **`idx_group_user_join`**，`rows=20`，`Extra=NULL`（无 `filesort`、无全表扫描）。
  - `WHERE user_id=60021 AND group_id IN (990002,700001) ORDER BY join_time ASC`：`type=range`，命中 `idx_group_user_join`，`rows=21`，`Using index condition; Using filesort`。
- **40 并发热态压测（每项 10s，0 错误）**：

| 成员进退段数 | `/message/group/sync` QPS | `/sync` Avg / P50 / P99 | `/message/group/history` QPS | `/history` Avg / P50 / P99 |
|---|---:|---:|---:|---:|
| **1 段（常态成员）** | 1,616.7 | 24.72 / 24.29 / 40.90 ms | 1,962.0 | 20.37 / 5.84 / 152.06 ms |
| **5 段（高频进退）** | 2,301.1 | 17.37 / 17.17 / 25.10 ms | 2,003.6 | 19.95 / 5.67 / 149.70 ms |
| **20 段（极端测试）** | **2,079.9** | **19.22 / 19.03 / 27.54 ms** | **1,803.0** | **22.17 / 7.54 / 154.31 ms** |

> 即使在 **51 万行**区间表 + **20 段不连续区间**极端场景下，`/sync` 仍稳定超过 **`2,079 QPS`**（P99 `27.54 ms`），`/history` 保持 `1,803 QPS` 且延迟曲线与 1 段/5 段几乎完全重合。注：首轮冷态 `1_stint` 因 JVM JIT 与 InnoDB Buffer Pool 预热偏低（`764.5 QPS`），报告采用预热后的同口径热态对照数据，冷态数据亦完整保留于原始 JSON。

---

## 五、专题 D：超大群本地分片持久化存储（Web IndexedDB + App SQLite 双引擎）

![本地分片缓存双引擎压测](../charts/p2_04_local_sharded_cache_bench.png)

原始数据：[`p2_browser_indexeddb_bench.json`](../../../bench/raw-results/p2/local-cache/p2_browser_indexeddb_bench.json) · [`p2_sqlite_sharded_bench.json`](../../../bench/raw-results/p2/local-cache/p2_sqlite_sharded_bench.json)

| 场景 / 指标 | Web Chromium 158 IndexedDB (`Dexie v6`) | App SQLite（真实磁盘 WAL） |
|---|---|---|
| **D1 5 万条入库总耗时（500×100批）** | P1 `6,766.0 ms` → P2 **`1,638.1 ms`（-75.79%，4.13× 加速）** | P1 `2,087.9 ms` → P2 **`1,898.7 ms`（-9.06%）** |
| **D1 本地记录数 / 磁盘空间** | `50,000` 条 → **`25` 分片（-99.95%）**；载荷 `16.27 MB` → **`1.64 MB`（-89.93%）** | `50,000` 行 → `25` 分片（保留 5,000 条热消息）；文件 `19.44 MB` → **`2.08 MB`（-89.31%）** |
| **D2 冷启动尾 30 条读取** | P1 avg `2.66 ms`（P99 `5.9 ms`） / P2 avg `8.08 ms`（P50 `3.4 ms`, P99 `242.4 ms`）\* | P1 avg `0.086 ms`（P99 `0.313 ms`） / P2 avg `0.340 ms`（P99 **`0.726 ms`**） |
| **D3 跨分片 20 页上翻（100 次）** | P1 avg `3.01 ms`（P99 `29.5 ms`） → P2 avg **`1.51 ms`（-49.77%）**（P99 **`2.8 ms`**, **-90.5%**） | P1 avg `0.065 ms`（P99 `0.175 ms`） / P2 avg `0.193 ms`（P99 **`0.583 ms`**） |
| **D4 冷启动 `skipRanges` 免回源** | P1 `1` 次冗余 `/sync` → P2 **`0` 次（-100%）**，直接推进至 `1016` | P1 `1` 次冗余 `/sync` → P2 **`0` 次（-100%）**，直接推进至 `1016` |
| **D5 50 超大群全局 LRU（上限 200 片）** | `400` → 淘汰 `200` → `200` 片；活跃尾片 **`50/50`（100%）**，耗时 `1,076.5 ms` | `425` → 淘汰 `225` → `200` 片；活跃尾片 **`50/50`（100%）**，耗时 `113.73 ms` |

> \* **实测优化洞察（D2 IndexedDB `lastAccessAt` 回写）**：在高频连续 8ms 间隔冷启动读取测试中，`findRecentMessagesByConvKey` 每次读取都会异步触发一次 `bulkPut` 更新 `lastAccessAt`，引发浏览器 IndexedDB 读写事务竞争导致 P99 抬升至 `242.4 ms`（P50 仍仅 `3.4 ms`）。生产建议为 `lastAccessAt` 刷新增加节流（如距上次写入超过 `30s` 才回写），可兼顾 LRU 精度与冷启动 P99 稳定性。

---

## 六、复现脚本清单

- `bench/p2/run_p2_kafka.py` — 专题 A Kafka `1p/2p/4p/8p` 全矩阵压测与 DLQ 校验
- `bench/p2/run_p2_bc_orchestrator.py` — 专题 B（含干净 4 分区 DLQ 复测）与专题 C 一键编排
- `bench/p2/run_p2_observability.mjs` — Prometheus 指标采集、告警阈值与 100 QPS 上报压测
- `bench/p2/run_p2_intervals.mjs` — 多次进退群 6 项边界校验与 51 万行 SQL 并发压测
- `bench/p2/run_browser_idb_bench.js` — Chromium 真实 IndexedDB `Dexie v6` 分片压测
- `bench/p2/generate_p2_charts.py` — 从原始 JSON 生成上述 4 张高清中文图表

---

## 七、后续可优化项与未验证边界

1. **热路径断开连接日志限流**：为 `GroupMessageProcessor` 中 `ClosedChannelException` 增加按窗口限流/仅计数，避免客户端提前断开引发日志风暴及消费线程停顿。
2. **IndexedDB `lastAccessAt` 节流写入**：冷启动高频读取时仅在 `now - lastAccessAt > 30s` 时更新访问时间戳，消除尾部读写事务竞争。
3. **跨物理节点多 Kafka Broker**：本次为单机 Docker 1-Broker 多分区验证，生产多 Broker 副本（`RF=3`、`min.insync.replicas=2`）下的 Leader 切换延迟未在本轮测试覆盖。
