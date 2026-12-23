# Box-IM Java 后端简历亮点（全量数据可追溯）

> **编制规范**：共 3 条 Java 后端核心简历亮点，每条正文严格控制在 **100～150 字**，突出**技术难点 → 解决方案 → 量化成果**；文末附完整指标溯源表，**每个数字均可直接核对至 `bench/raw-results/` 原始实测文件**。

---

## 一、三条可直接写入简历的核心亮点

### 1. 大群扇出与群聊无锁批写

> 针对大群并发群锁争用、同步写库与逐人序列化瓶颈，以Redis Lua发号暂存+MySQL异步批写替代群锁，并做路由聚合与WS广播帧复用。实测100人热群TPS由315升至2352(7.5倍)，端到端P99由745ms降至31ms(-95.8%)；千人群推送58.6万/秒，送达落库100%。

### 2. 消息有序性与可靠性保障

> 针对多实例乱序、丢帧重复及千人群补拉风暴，设计连续序号+Map缓冲、服务端skipRanges缺口确认与300-800ms抖动单飞限流(调优500/10s)。实测66%-78%到达乱序归零、1万条重复零误显、10类一致性零误跳，补拉100ms峰值降78.7%、P99降96.7%，恢复率100%。

### 3. 长连接调优与优雅下线

> 针对WS海量心跳耗CPU与发版惊群，采用Netty Epoll、共享编解码及预编码心跳，结合SmartLifecycle摘流与5s散列迁移。8C15G双节点30万连接15分存活99.97%、CPU 8.3%；10万心跳CPU降39.7%、Eden降90.2%；5万迁移100%，洪峰降74.3%。

---

## 二、全部量化数字原始压测数据溯源表

| 所属亮点 | 简历指标表述 | 精确原始实测值 | 原始数据文件与对应字段 |
|---|---|---|---|
| 亮点 1 | 100人热群 TPS 由 315 升至 2352 (7.5倍) | Group A 3 轮均值 `314.6 TPS` (`268.2/324.1/351.6`) → Group E 120s 稳态 `2,352.0 TPS` (`7.48×` / `+647.6%`) | [ablation_A_legacy_lock_r1_summary.json](../raw-results/topic1/ablation_A_legacy_lock_r1_summary.json) (r1–r3)、[g100_hot_120s_sustained_summary.json](../raw-results/topic1/g100_hot_120s_sustained_summary.json) (`boxbench.send_qps`) |
| 亮点 1 | 端到端 P99 由 745ms 降至 31ms (-95.8%) | Group A 3 轮均值 `744.9 ms` → Group E 120s 稳态 `30.97 ms` (`-95.84%`)；HTTP P99 同步由 `750.1 ms` 降至 `30.98 ms` (`-95.87%`) | 同上 (`boxbench.e2e_latency.p99_ms`, `boxbench.http_latency.p99_ms`) |
| 亮点 1 | 千人群推送 58.6万/秒 | 1000 人热群 120s 稳态实际终端接收速率 `585,937 msg/s`（总计实收 `70,470,459` 帧，非人数×发送数估算） | [g1000_hot_120s_sustained_summary.json](../raw-results/topic1/g1000_hot_120s_sustained_summary.json) (`boxbench.push_rate`, `boxbench.recv_group`) |
| 亮点 1 | 送达落库 100% | 专项一全部 27 组实测 `delivery_completeness = 1.0000`、`persistence_completeness_rate = 1.0000`、`seq_gaps_total = 0` | [topic1_all_summaries.json](../raw-results/topic1/topic1_all_summaries.json) |
| 亮点 2 | 66%-78% 到达乱序归零 | 100人 10k 条原始乱序 `66.20%`、1000人 `69.29%`、100人高延迟 `71.09%`、真实 Chrome Web UI `78.61%` → 最终提交与 DOM 插入乱序均为 `0 (0.00%)` | [s1_g100_10k_d200_r30_s50.json](../raw-results/topic2/s1_g100_10k_d200_r30_s50.json)、[s1_g1000_d200_r30_s50.json](../raw-results/topic2/s1_g1000_d200_r30_s50.json)、[web_ui_display_order.json](../raw-results/topic2/web_ui_display_order.json) |
| 亮点 2 | 1万条重复零误显 | 10,000 条消息注入 1%/5%/10%/30%（共 3,818 条重复帧 + 10,000 次 HTTP/WS 回声竞态）→ 最终重复展示数 `0 (0.00%)` | [s2_duplicates_10k.json](../raw-results/topic2/s2_duplicates_10k.json) (`dupDisplayTotal = 0`) |
| 亮点 2 | 10类一致性零误跳 | 中途入群、退群边界、250 天过期、先撤回、删会话、Redis 暂存未落库、1.5s 事务提交前窗口、`flushPending`/Redis/DB 异常全通过，`illegalSkip = 0` | [s5_consistency_verified.json](../raw-results/topic2/s5_consistency_verified.json)、[s5_sub3_expired.json](../raw-results/topic2/s5_sub3_expired.json) |
| 亮点 2 | 补拉 100ms 峰值降 78.7%、P99 降 96.7% | 千人群全员丢帧：固定 300ms (Group A) 100ms 峰值 `977 req`、`/sync` P99 `203.9 ms` → 随机抖动+单飞/冷却/全局3 (Group C) 降至 `208 req (-78.71%)`、P99 `6.70 ms (-96.71%)` | [s6_group_A.json](../raw-results/topic2/s6_group_A.json)、[s6_group_C.json](../raw-results/topic2/s6_group_C.json) |
| 亮点 2 | 限流调优 500/10s，恢复率 100% | 默认 `200/10s` 仅恢复 `601/1000`；调优 `group-sync.limit = 500/10s` 后恢复 `1,000/1,000 (100.00%)`；S3/S4/S8/S9 全场景恢复率 `100.00%` | [s6_group_D.json](../raw-results/topic2/s6_group_D.json)、[s6_group_D_fixed500.json](../raw-results/topic2/s6_group_D_fixed500.json)、[s3_g100_verified.json](../raw-results/topic2/s3_g100_verified.json)、[s4_tail_drop.json](../raw-results/topic2/s4_tail_drop.json) |
| 亮点 3 | 8C15G 双节点 30万连接 15分钟存活 99.97%、CPU 8.3% | AMD EPYC 8 vCPU / 15 GiB 单机双 `im-server` 承载 `300,000` 真实鉴权 WS 连接 900s：结束存活 `299,898/300,000 (99.966%)`、心跳 `100.00%` (647.99 万次)、纯稳态 CPU 均值 `8.30%` (P95 `12.45%`) | [soak_15min_300000_summary.json](../raw-results/topic3/soak_15min_300000_summary.json)、[mon_b_soak_15min_300000.jsonl](../raw-results/topic3/mon_b_soak_15min_300000.jsonl) |
| 亮点 3 | 10万连接心跳 CPU 降 39.7%、Eden 降 90.2% | 10 万连接 5s 心跳 (`20,000 hb/s`，无 JFR 纯稳态)：双 `im-server` CPU 由 Group A `49.9%` 降至 Group C `30.1% (-39.7%)` / Group D `30.7% (-38.5%)`；单机 Eden 分配由 `113.1 MB/s` 降至 `11.1 MB/s (-90.2%)` | [hb_A_nio_normal_hb_100000_summary.json](../raw-results/topic3/hb_A_nio_normal_hb_100000_summary.json)、[hb_C_epoll_shared_codec_100000_summary.json](../raw-results/topic3/hb_C_epoll_shared_codec_100000_summary.json)、[hb_D_epoll_shared_preencoded_hb_100000_summary.json](../raw-results/topic3/hb_D_epoll_shared_preencoded_hb_100000_summary.json) |
| 亮点 3 | 5万连接迁移 100%，重连洪峰降 74.3% | 双节点 `SIGTERM` 1k (`500/500`) / 10k (`5,000/5,000`) / 50k (`24,926/24,926`) 迁移成功率均 `100.00%`、0 不可用窗口；10k 单秒重连洪峰 `1,024 conn/s` vs `SIGKILL` `3,980 conn/s` (`-74.27%`) | [drain_SIGTERM_50000_summary.json](../raw-results/topic3/drain_SIGTERM_50000_summary.json)、[drain_SIGTERM_10000_summary.json](../raw-results/topic3/drain_SIGTERM_10000_summary.json)、[crash_SIGKILL_10000_summary.json](../raw-results/topic3/crash_SIGKILL_10000_summary.json) |
