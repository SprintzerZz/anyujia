# 性能优化与压测

[全部文档](../README.md) / 性能优化与压测

先读[双机全链路总报告](reports/FINAL_BENCHMARK_REPORT.md)，了解大群扇出、消息保序和长连接三个专项。后续的 [P2 专项报告](reports/P2_BENCHMARK_REPORT.md)、[P3 推送可靠性报告](reports/P3_BENCHMARK_REPORT.md)和 [P5 私聊全链路压测报告](reports/P5_PRIVATE_BENCHMARK_REPORT.md)分别记录了新的测试场景与实测优化闭环。跨阶段比较时，请先核对各报告的机器规格、群规模和限流配置。

## 报告与图表

点击报告查看测试条件和结论，点击图名打开原图。共 [26 张 PNG](charts/)，每组最后一列链接到生成这些图表的原始数据。

| 专项报告 | 图表 | 原始数据 |
| --- | --- | --- |
| [大群扇出与无锁批写](reports/GROUP_FANOUT_BENCHMARK.md) | [群规模与吞吐量](charts/01_group_size_vs_throughput.png) · [吞吐量与 P99](charts/02_ablation_throughput_p99.png) · [CPU 使用率](charts/03_stage_cpu_utilization.png) · [Redis 暂存与 MySQL 积压](charts/04_redis_staging_mysql_backlog.png) · [Kafka 消费积压](charts/05_kafka_consumer_lag.png) | [专项一](../../bench/raw-results/topic1/) |
| [消息保序与恢复](reports/MESSAGE_ORDERING_BENCHMARK.md) | [乱序率](charts/06_raw_vs_final_out_of_order_rate.png) · [恢复率与延迟](charts/07_recovery_rate_and_latency.png) · [补拉请求分布](charts/08_storm_fixed_vs_jitter_distribution.png) · [补拉峰值降幅](charts/09_storm_peak_reduction_ratio.png) · [保序开销](charts/10_ordering_overhead_regression.png) | [专项二](../../bench/raw-results/topic2/) |
| [长连接与优雅下线](reports/LONG_CONNECTION_BENCHMARK.md) | [CPU 与内存](charts/11_long_conn_cpu_memory.png) · [心跳开销](charts/12_heartbeat_cpu_ablation.png) · [迁移延迟](charts/13_graceful_drain_migration_latency.png) · [SIGTERM 与 SIGKILL](charts/14_sigterm_vs_sigkill_recovery.png) | [专项三](../../bench/raw-results/topic3/) |
| [P2 消费并行度与存储](reports/P2_BENCHMARK_REPORT.md) | [Kafka 多分区](charts/p2_01_kafka_multipartition_ab.png) · [监控开销](charts/p2_02_prometheus_observability_storm.png) · [进退群区间查询](charts/p2_03_multi_rejoin_500k_sql_perf.png) · [本地分片缓存](charts/p2_04_local_sharded_cache_bench.png) | [P2](../../bench/raw-results/p2/) |
| [P3 推送与可靠性](reports/P3_BENCHMARK_REPORT.md) | [逐项优化对照](charts/p3_01_ab_ablation_3x1000.png) · [多群与阶梯加压](charts/p3_02_multigroup_and_ramp.png) · [10 分钟稳态](charts/p3_03_soak_10min_timeseries.png) · [可靠性与背压](charts/p3_04_reliability_and_backpressure.png) | [P3](../../bench/raw-results/p3/) |
| [P5 私聊全链路](reports/P5_PRIVATE_BENCHMARK_REPORT.md) | [B01 阶梯与 P5-OPT 整改](charts/p5_01_b01_ramp_and_opt.png) · [A/B 专项收益与混流](charts/p5_02_ab_special_gains.png) · [4.2 万积压隔离与范围刷盘](charts/p5_03_b06_b07_pending_isolation.png) · [30 分钟稳态监控](charts/p5_04_b10_soak_30min.png) | [P5](../../bench/raw-results/p5/) |

## 设计与历史对照

- [消息推送集群架构图](diagrams/消息推送集群化.jpg)和[已读回执交互时序图](diagrams/im_read_receipt_flow.html)展示消息链路。查看交互效果时，请用浏览器打开本地 HTML 文件。
- [P3 改造方案](reports/P3_PUSH_RELIABILITY_PLAN.md)记录设计目标与验收条件。实测范围和遗留问题见 [P3 报告](reports/P3_BENCHMARK_REPORT.md)。
- [2026-11-10 内网压测基线](reports/BASELINE_2026-11-10.md)记录早期私聊、群聊、长连接与登录测试，附 [boxbench 原始记录](../../deploy/bench/results.jsonl)。

## 压测复现

[压测套件指南](guides/BENCHMARK.md)包含本地出图命令和双机复现步骤。模拟乱序、丢帧等场景时，参见[故障注入与对照开关](guides/FAULT_INJECTION.md)。
