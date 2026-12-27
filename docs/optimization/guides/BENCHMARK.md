# Box-IM 双服务器全链路压测套件 (`bench/`)

[返回优化文档索引](../README.md)

[压测套件](../../../bench/) 包含部署脚本、负载生成器、[故障注入工具](FAULT_INJECTION.md)和[原始数据](../../../bench/raw-results/)。下方的一键执行命令覆盖前三个专项。P2、P3 的报告与图表见[优化文档索引](../README.md)。

## 目录结构

```text
bench/
├── README.md                                  # 压测文档入口
├── config/
│   └── hosts.env                              # 双机私网/管理配置模板（不含明文密码提交生产）
├── deploy/
│   ├── setup_server_a.sh                      # Server A 系统参数调优与 Go/Node/matplotlib 初始化
│   ├── setup_server_b.sh                      # Server B 系统调优、Docker/JDK17/Nginx 及镜像拉取
│   ├── docker-compose.yml                     # MySQL 8.0 / Redis 7.2 / Kafka 3.8 / MinIO（仅绑定 127.0.0.1）
│   ├── nginx-bench.conf                       # 私网双 im-platform & 双 im-server 负载均衡配置
│   ├── application-bench-platform.yml         # im-platform 压测配置
│   ├── application-bench-server.yml           # im-server 压测配置
│   ├── logback-bench.xml                      # 异步低开销压测日志配置
│   ├── manage_server_b.sh                     # 双 im-platform + 双 im-server 启停/复位/状态脚本
│   └── seed_bench_data.sh                     # 20万用户、5万好友环、100/500/1000/5000人群灌库脚本
├── scripts/
│   ├── ssh_helper.py                          # 直连网卡绑定 SSH/SFTP 工具（兼容本地 TUN 代理环境）
│   ├── deploy_server_b.py                     # 一键部署 Server B 中间件、灌库及双实例集群
│   ├── deploy_server_a.py                     # 一键部署并编译 Server A Go boxbench 与 Node 压测套件
│   ├── smoke_test.mjs                         # 阶段 3.4 端到端全链路冒烟测试
│   ├── monitor_server.py                      # 双机 1s 粒度系统/JVM/GC/Redis/MySQL/队列积压监控
│   ├── summarize_raw.py                       # 原始 JSON/JSONL 指标精确汇总审计脚本
│   ├── generate_charts.py                     # 基于原始数据自动生成全部 14 张 PNG 图表
│   ├── build_all_charts_remote.py             # 在 Server A 渲染中文字体图表并回传本地
│   ├── cleanup_bench.py                       # 清理压测临时进程与测试数据（不销毁云服务器）
│   └── boxbench/                              # 增强版 Go 并发与长连接压测工具（预热/稳态隔离、mixed、drain探针）
├── group-fanout/
│   └── run_topic1.py                          # 专项一：大群扇出与群聊无锁批写（27 组全矩阵）
├── message-ordering/
│   ├── ordering_bench.mjs                     # 专项二：复用真实 MessageReorderCoordinator 的 S1–S10 套件
│   ├── run_topic2.py                          # 专项二主控脚本
│   ├── run_topic2_fixes.py                    # 专项二问题修复与复测脚本
│   └── web_ui_verify.html                     # 真实浏览器 DOM + MutationObserver 展示顺序验证页
├── long-connection/
│   └── run_topic3.py                          # 专项三：30万阶梯长连接、15分钟稳态、心跳 A-D+JFR、SIGTERM/SIGKILL
├── fault-injection/
│   ├── README.md                              # 故障注入与对照开关文档入口
│   └── fault_cli.py                           # 双 im-platform 故障配置与指标聚合 CLI
├── p2/                                       # Kafka、可观测性、群成员区间与本地缓存
├── p3/                                       # 群消息推送、背压与可靠性
└── raw-results/                              # 原始数据、监控日志与浏览器截图
```

## 只用本地数据重新出图

在仓库根目录运行，需 Python 3、NumPy、Matplotlib 和中文字体。以下命令读取已有数据，会覆盖 [charts/](../charts/) 中的同名图片。要保留原图，可依次传入原始数据目录和其他输出目录。

```bash
python bench/scripts/generate_charts.py
python bench/p2/generate_p2_charts.py
python bench/p3/generate_p3_charts.py
```

## 一键执行命令

以下命令会部署服务、写入测试数据并清理测试库。请在仓库根目录执行，仅连接隔离的压测环境。

> 通过环境变量配置测试机地址和凭据。所需变量包括 `BENCH_SERVER_A_PUBLIC_IP`、`BENCH_SERVER_B_PUBLIC_IP`、`BENCH_SSH_PASS`（或 `BENCH_SSH_KEY`）、`DB_PW` 和 `REDIS_PW`。

```bash
# 1. 本地构建最新 im-platform 与 im-server（含 JDK 17 环境）
. .\build-env.ps1; mvn -pl im-platform,im-server -am package

# 2. 一键部署 Server B（中间件仅绑定 127.0.0.1 + 灌库 + 双实例启动）与 Server A（编译 boxbench）
python bench/scripts/deploy_server_b.py
python bench/scripts/deploy_server_a.py

# 3. 执行端到端冒烟验证
python bench/scripts/ssh_helper.py exec A "node /opt/boxbench/scripts/smoke_test.mjs"

# 4. 依次运行三大专项压测（自动开启双机 1s 监控并回传原始数据）
python bench/group-fanout/run_topic1.py
python bench/message-ordering/run_topic2.py
python bench/message-ordering/run_topic2_fixes.py
python bench/long-connection/run_topic3.py

# 5. 生成全部 14 张实测图表并汇总原始数据表
python bench/scripts/build_all_charts_remote.py
python bench/scripts/summarize_raw.py

# 6. 清理压测临时任务与数据（不关机、不销毁云服务器）
python bench/scripts/cleanup_bench.py --reset-db
```
