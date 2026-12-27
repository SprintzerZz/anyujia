#!/usr/bin/env python3
"""
Generate 4 high-DPI Chinese publication-grade charts for Box-IM P3 Benchmark Report:
  1. p3_01_ab_ablation_3x1000.png      : Single-variable A/B ablation (G0 -> G1 -> G2 -> G3 -> G4 -> G5) on 3x1000
  2. p3_02_multigroup_and_ramp.png     : G0 fixed-rate ramp (150..380 QPS) + Multi-group regression (G0 vs G4)
  3. p3_03_soak_10min_timeseries.png   : 10-min sustained soak (3x1000 @ 450 QPS, 269.7M deliveries) CPU / RSS / stage latency
  4. p3_04_reliability_and_backpressure.png : P2 vs P3 leapfrog scorecard + Slow-client 1%/5% & SYNC_HINT verification
"""
import json
import sys
from pathlib import Path
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np

plt.rcParams["font.sans-serif"] = ["WenQuanYi Micro Hei", "SimHei", "DejaVu Sans"]
plt.rcParams["axes.unicode_minus"] = False
plt.rcParams["figure.dpi"] = 180

DATA_DIR = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("bench/raw-results/p3")
OUT_DIR = Path(sys.argv[2]) if len(sys.argv) > 2 else Path("docs/optimization/charts")
OUT_DIR.mkdir(parents=True, exist_ok=True)

pb = json.loads((DATA_DIR / "ab/p3_phase_b_summaries.json").read_text(encoding="utf-8"))
pc = json.loads((DATA_DIR / "phase_c/p3_phase_c_summary.json").read_text(encoding="utf-8"))
rel = json.loads((DATA_DIR / "reliability/p3_reliability_gates.json").read_text(encoding="utf-8"))
runs = {r["label"]: r for r in pb["runs"]}


# ==================== Chart 1: Single-Variable A/B Ablation on 3x1000 ====================
def chart_01():
    keys = [
        ("B2_G0_unthrottled", "G0\nP2基线"),
        ("B2_G1_result_mode_unthrottled", "G1\n+P3-05回执精简"),
        ("B2_G2_eventloop_batch_unthrottled", "G2\n+P3-06批量写"),
        ("B2_G3_flush_coalesce_unthrottled", "G3\n+P3-07合并Flush"),
        ("B2_G4_backpressure_unthrottled", "G4\n+P3-08背压水位"),
        ("B2_G5_fanout_unthrottled", "G5\n+P3-09扇出限流"),
    ]
    labels = [x[1] for x in keys]
    steady_k = [runs[k]["boxbench"]["steady_delivery_rate"] / 1000.0 for k, _ in keys]
    qps_v = [runs[k]["boxbench"]["send_qps"] for k, _ in keys]
    p50_v = [runs[k]["boxbench"]["e2e_latency"]["p50_ms"] for k, _ in keys]
    p99_v = [runs[k]["boxbench"]["e2e_latency"]["p99_ms"] for k, _ in keys]
    s1_ygc = [runs[k]["monitor_b"].get("server1_ygc_delta", 0) for k, _ in keys]
    fgc_tot = [sum(runs[k]["monitor_b"].get(f"{j}_fgc_delta", 0) for j in ("server1", "server2", "platform1", "platform2")) for k, _ in keys]

    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(15.5, 5.8))
    fig.suptitle("Box-IM P3 单变量递进 A/B 消融对照（3×1000 人群 · 3,000 连接 · 90s 不限速极限压测）", fontsize=14, fontweight="bold", y=0.98)

    x = np.arange(len(labels))
    colors = ["#7f8c8d", "#e67e22", "#3498db", "#2ecc71", "#16a085", "#8e44ad"]
    bars = ax1.bar(x, steady_k, width=0.58, color=colors, edgecolor="#2c3e50", linewidth=0.8)
    ax1.set_xticks(x)
    ax1.set_xticklabels(labels, fontsize=9.5)
    ax1.set_ylabel("发送期稳态终端接收吞吐 (千条/s)", fontsize=10.5)
    ax1.set_title("① 稳态接收吞吐演变（G4 达 680.4k/s，为 G0 的 2.63×）", fontsize=11, fontweight="bold")
    ax1.set_ylim(0, 880)
    ax1.grid(axis="y", linestyle="--", alpha=0.4)
    for b, val, q in zip(bars, steady_k, qps_v):
        note = f"{val:.1f}k/s\n(QPS={q:.0f})"
        ax1.text(b.get_x() + b.get_width() / 2, val + 15, note, ha="center", va="bottom", fontsize=8.5, fontweight="bold")
    ax1.annotate("仅去回执释放Platform CPU\n输入暴涨至785 QPS打穿旧Netty", xy=(1, 210), xytext=(-0.35, 690),
                 arrowprops=dict(arrowstyle="->", color="#c0392b", lw=1.3),
                 fontsize=8.3, color="#c0392b", bbox=dict(boxstyle="round,pad=0.3", fc="#fdecea", ec="#e74c3c"))
    ax1.annotate("限流保护(320k/s配额)\n拒率86.3%保低延迟", xy=(5, 405), xytext=(4.05, 555),
                 arrowprops=dict(arrowstyle="->", color="#6c3483", lw=1.2),
                 fontsize=8.3, color="#6c3483", bbox=dict(boxstyle="round,pad=0.3", fc="#f5eef8", ec="#8e44ad"))

    w = 0.35
    b1 = ax2.bar(x - w / 2, p50_v, width=w, label="E2E P50 (ms)", color="#5dade2", edgecolor="#1b4f72", linewidth=0.7)
    b2 = ax2.bar(x + w / 2, p99_v, width=w, label="E2E P99 (ms)", color="#e74c3c", edgecolor="#78281f", linewidth=0.7)
    ax2.set_yscale("log")
    ax2.set_xticks(x)
    ax2.set_xticklabels(labels, fontsize=9.5)
    ax2.set_ylabel("端到端延迟 ms（对数刻度，无 60s 封顶）", fontsize=10.5)
    ax2.set_title("② E2E 延迟与 GC 改善（G4 P99=671.8ms，较 G0 降 71.5×）", fontsize=11, fontweight="bold")
    ax2.axhline(3000, color="#27ae60", linestyle="--", linewidth=1.3, label="P3 目标线 (3,000 ms)")
    ax2.set_ylim(50, 450000)
    ax2.grid(axis="y", linestyle="--", alpha=0.4)
    ax2.legend(loc="upper right", fontsize=9)
    for b, val in zip(b2, p99_v):
        txt = f"{val/1000:.1f}s" if val >= 10000 else f"{val:.0f}ms"
        ax2.text(b.get_x() + b.get_width() / 2, val * 1.18, txt, ha="center", va="bottom", fontsize=8.3, fontweight="bold", color="#922b21")
    for idx, (ygc, fgc) in enumerate(zip(s1_ygc, fgc_tot)):
        ax2.text(idx, 62, f"YGC:{ygc}\nFGC:{fgc}", ha="center", va="bottom", fontsize=7.5, color="#34495e",
                 bbox=dict(boxstyle="round,pad=0.18", fc="#f8f9f9", ec="#bdc3c7", alpha=0.9))

    plt.tight_layout(rect=[0, 0, 1, 0.94])
    plt.savefig(OUT_DIR / "p3_01_ab_ablation_3x1000.png")
    plt.close()


# ==================== Chart 2: G0 Rate Ramp + Multi-Group Regression (G0 vs G4) ====================
def chart_02():
    ramp_qps = [150, 200, 250, 300, 350, 380]
    ramp_recv = [runs[f"B1_G0_qps{q}"]["boxbench"]["steady_delivery_rate"] / 1000.0 for q in ramp_qps]
    ramp_p99 = [runs[f"B1_G0_qps{q}"]["boxbench"]["e2e_latency"]["p99_ms"] for q in ramp_qps]
    ramp_cpu = [runs[f"B1_G0_qps{q}"]["monitor_b"]["cpu_avg"] for q in ramp_qps]

    mg_names = ["10×100\n多群并发", "2×500\n中大群", "1×1000\n单热群", "3×1000\n千人多群"]
    mg_g0 = ["B3_G0_multi10_g100", "B3_G0_multi2_g500", "B3_G0_single1_g1000", "B2_G0_unthrottled"]
    mg_g4 = ["B3_G4_multi10_g100", "B3_G4_multi2_g500", "B3_G4_single1_g1000", "B2_G4_backpressure_unthrottled"]

    g0_thr = [runs[k]["boxbench"]["steady_delivery_rate"] / 1000.0 for k in mg_g0]
    g4_thr = [runs[k]["boxbench"]["steady_delivery_rate"] / 1000.0 for k in mg_g4]
    g0_p99 = [runs[k]["boxbench"]["e2e_latency"]["p99_ms"] for k in mg_g0]
    g4_p99 = [runs[k]["boxbench"]["e2e_latency"]["p99_ms"] for k in mg_g4]

    fig, (ax1, ax2, ax3) = plt.subplots(1, 3, figsize=(17.2, 5.4))
    fig.suptitle("Box-IM P3 基线阶梯探顶与多群全场景回归对比（G4 P3全开 vs G0 P2基线）", fontsize=14, fontweight="bold", y=0.98)

    # Panel 1: G0 Ramp
    ax1.plot(ramp_qps, ramp_p99, marker="o", lw=2.2, color="#e74c3c", label="G0 E2E P99 (ms)")
    ax1.set_xlabel("固定输入速率 (QPS)", fontsize=10)
    ax1.set_ylabel("E2E P99 延迟 (ms)", fontsize=10, color="#c0392b")
    ax1.set_ylim(50, 260)
    ax1.set_title("① G0 基线阶梯探顶 (3×1000)", fontsize=11, fontweight="bold")
    ax1.grid(True, linestyle="--", alpha=0.4)
    ax1_r = ax1.twinx()
    ax1_r.plot(ramp_qps, ramp_cpu, marker="s", lw=2.0, linestyle="--", color="#2980b9", label="Server B CPU (%)")
    ax1_r.set_ylabel("Server B 平均 CPU (%)", fontsize=10, color="#1f618d")
    ax1_r.set_ylim(0, 105)
    for q, p, c in zip(ramp_qps, ramp_p99, ramp_cpu):
        ax1.text(q, p + 8, f"{p:.0f}ms", ha="center", fontsize=8, color="#922b21")
    lines1, labels1 = ax1.get_legend_handles_labels()
    lines2, labels2 = ax1_r.get_legend_handles_labels()
    ax1.legend(lines1 + lines2, labels1 + labels2, loc="upper left", fontsize=8.5)

    # Panel 2: Multi-group throughput
    x = np.arange(len(mg_names))
    w = 0.36
    b1 = ax2.bar(x - w / 2, g0_thr, width=w, label="G0 (P2基线)", color="#95a5a6", edgecolor="#2c3e50")
    b2 = ax2.bar(x + w / 2, g4_thr, width=w, label="G4 (P3全开)", color="#16a085", edgecolor="#0e6251")
    ax2.set_xticks(x)
    ax2.set_xticklabels(mg_names, fontsize=9.5)
    ax2.set_ylabel("发送期稳态接收吞吐 (千条/s)", fontsize=10)
    ax2.set_title("② 多群场景稳态吞吐对比（全线 +12% ~ +163%）", fontsize=11, fontweight="bold")
    ax2.set_ylim(0, 930)
    ax2.grid(axis="y", linestyle="--", alpha=0.4)
    ax2.legend(loc="upper left", fontsize=9)
    for i in range(len(mg_names)):
        gain = (g4_thr[i] / g0_thr[i] - 1.0) * 100.0
        ax2.text(x[i] - w / 2, g0_thr[i] + 15, f"{g0_thr[i]:.0f}k", ha="center", fontsize=8.3, color="#566573")
        ax2.text(x[i] + w / 2, g4_thr[i] + 15, f"{g4_thr[i]:.0f}k\n(+{gain:.0f}%)", ha="center", fontsize=8.3, fontweight="bold", color="#0e6251")

    # Panel 3: Multi-group E2E P99
    b3 = ax3.bar(x - w / 2, g0_p99, width=w, label="G0 (P2基线)", color="#e59866", edgecolor="#784212")
    b4 = ax3.bar(x + w / 2, g4_p99, width=w, label="G4 (P3全开)", color="#2980b9", edgecolor="#154360")
    ax3.set_yscale("log")
    ax3.set_xticks(x)
    ax3.set_xticklabels(mg_names, fontsize=9.5)
    ax3.set_ylabel("E2E P99 延迟 ms（对数刻度）", fontsize=10)
    ax3.set_title("③ 多群场景 E2E P99 对比（全线 < 700 ms）", fontsize=11, fontweight="bold")
    ax3.set_ylim(40, 140000)
    ax3.grid(axis="y", linestyle="--", alpha=0.4)
    ax3.legend(loc="upper left", fontsize=9)
    for i in range(len(mg_names)):
        drop = (1.0 - g4_p99[i] / g0_p99[i]) * 100.0
        t0 = f"{g0_p99[i]/1000:.1f}s" if g0_p99[i] >= 5000 else f"{g0_p99[i]:.0f}ms"
        ax3.text(x[i] - w / 2, g0_p99[i] * 1.15, t0, ha="center", fontsize=8.3, color="#784212")
        ax3.text(x[i] + w / 2, g4_p99[i] * 1.15, f"{g4_p99[i]:.0f}ms\n(-{drop:.0f}%)", ha="center", fontsize=8.3, fontweight="bold", color="#154360")

    plt.tight_layout(rect=[0, 0, 1, 0.94])
    plt.savefig(OUT_DIR / "p3_02_multigroup_and_ramp.png")
    plt.close()


# ==================== Chart 3: 10-Minute Sustained Soak Time-Series ====================
def chart_03():
    mon_b_path = DATA_DIR / "phase_c/C2_G4_soak_600s_qps450_mon_b.jsonl"
    mon_a_path = DATA_DIR / "phase_c/C2_G4_soak_600s_qps450_mon_a.jsonl"
    rows_b = [json.loads(l) for l in mon_b_path.read_text(encoding="utf-8").splitlines() if l.strip()]
    rows_a = [json.loads(l) for l in mon_a_path.read_text(encoding="utf-8").splitlines() if l.strip()]

    t0_b = rows_b[0]["ts"]
    tb = [(r["ts"] - t0_b) / 60.0 for r in rows_b]
    cpu_b = [r["cpu_pct"] for r in rows_b]
    s1_rss = [r.get("jvms", {}).get("server1", {}).get("rss_mb", np.nan) for r in rows_b]
    s2_rss = [r.get("jvms", {}).get("server2", {}).get("rss_mb", np.nan) for r in rows_b]
    p1_rss = [r.get("jvms", {}).get("platform1", {}).get("rss_mb", np.nan) for r in rows_b]
    p2_rss = [r.get("jvms", {}).get("platform2", {}).get("rss_mb", np.nan) for r in rows_b]

    t0_a = rows_a[0]["ts"]
    ta = [(r["ts"] - t0_a) / 60.0 for r in rows_a]
    cpu_a = [r["cpu_pct"] for r in rows_a]

    sk = pc["soak_test"]
    stages = sk["prometheus_delta"]["platform_send_stage_avg_ms"]

    fig, (ax1, ax2, ax3) = plt.subplots(1, 3, figsize=(17.2, 5.2))
    fig.suptitle("Box-IM P3 10 分钟连续长稳压测（3×1000 @ 450 QPS · 累计 2.697 亿次终端送达 · 100% 完整 · 0 Full GC）", fontsize=13.5, fontweight="bold", y=0.98)

    # Panel 1: CPU curve
    ax1.plot(tb, cpu_b, lw=1.6, color="#e74c3c", label=f"Server B 业务机 CPU (均 {sk['monitor_b']['cpu_avg']:.1f}%)")
    ax1.plot(ta, cpu_a, lw=1.5, color="#3498db", alpha=0.85, label=f"Server A 压测机 CPU (均 {sk['monitor_a']['cpu_avg']:.1f}%)")
    ax1.axhline(80, color="#2980b9", linestyle=":", lw=1.1, label="压测机 80% 警戒线")
    ax1.set_xlabel("运行时间 (分钟)", fontsize=10)
    ax1.set_ylabel("CPU 使用率 (%)", fontsize=10)
    ax1.set_title("① 双机 CPU 稳定性曲线（无衰减/无压测机饱和）", fontsize=10.8, fontweight="bold")
    ax1.set_ylim(0, 108)
    ax1.grid(True, linestyle="--", alpha=0.35)
    ax1.legend(loc="lower right", fontsize=8.3)

    # Panel 2: JVM RSS flat line (zero memory leak)
    ax2.plot(tb, s1_rss, lw=1.8, color="#16a085", label="server1 RSS (2509→2512 MB)")
    ax2.plot(tb, s2_rss, lw=1.8, color="#2ecc71", linestyle="--", label="server2 RSS (max 2582 MB)")
    ax2.plot(tb, p1_rss, lw=1.8, color="#2980b9", label="platform1 RSS (2131→2166 MB)")
    ax2.plot(tb, p2_rss, lw=1.8, color="#8e44ad", linestyle="--", label="platform2 RSS (max 2172 MB)")
    ax2.set_xlabel("运行时间 (分钟)", fontsize=10)
    ax2.set_ylabel("JVM 常驻内存 RSS (MB)", fontsize=10)
    ax2.set_title("② 四 JVM 内存平稳曲线（0 Full GC · 零泄漏）", fontsize=10.8, fontweight="bold")
    ax2.set_ylim(1800, 2850)
    ax2.grid(True, linestyle="--", alpha=0.35)
    ax2.legend(loc="lower right", fontsize=8.2)

    # Panel 3: End-to-end latency breakdown (P3-11 stage instrumentation)
    stage_labels = ["鉴权校验", "幂等查重", "入口限流", "Redis入队", "Kafka发布", "EventLoop排队", "Netty写完成"]
    stage_vals = [
        stages["validate_auth"],
        stages["idempotency"],
        stages["rate_limit"],
        stages["redis_enqueue"],
        stages["kafka_publish"],
        sk["prometheus_delta"]["eventloop_queue_wait_avg_ms"],
        sk["prometheus_delta"]["push_write_duration_avg_ms"],
    ]
    st_colors = ["#5dade2", "#48c9b0", "#f4d03f", "#eb984e", "#e74c3c", "#9b59b6", "#2ecc71"]
    y = np.arange(len(stage_labels))
    bars = ax3.barh(y, stage_vals, color=st_colors, edgecolor="#2c3e50", height=0.62)
    ax3.set_yticks(y)
    ax3.set_yticklabels(stage_labels, fontsize=9.5)
    ax3.invert_yaxis()
    ax3.set_xlabel("阶段平均耗时 (ms)", fontsize=10)
    ax3.set_title("③ P3-11 全链路分阶段耗时拆解 (总 E2E P50=57.6ms / P99=213.9ms)", fontsize=10.2, fontweight="bold")
    ax3.set_xlim(0, max(stage_vals) * 1.28)
    ax3.grid(axis="x", linestyle="--", alpha=0.35)
    for b, val in zip(bars, stage_vals):
        ax3.text(val + 0.9, b.get_y() + b.get_height() / 2, f"{val:.2f} ms", va="center", fontsize=8.8, fontweight="bold")

    plt.tight_layout(rect=[0, 0, 1, 0.93])
    plt.savefig(OUT_DIR / "p3_03_soak_10min_timeseries.png")
    plt.close()


# ==================== Chart 4: Reliability Gates & Slow-Client Backpressure Isolation ====================
def chart_04():
    sc = pc["slow_client_tests"]
    s1 = sc["slow_1pct"]
    s5 = sc["slow_5pct"]
    sh = sc["sync_hint_live_probe"]

    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(15.5, 5.5))
    fig.suptitle("Box-IM P3 可靠性治理与慢连接背压隔离实测总览（阶段 A 6/6 全通过 + 阶段 C1 慢连接隔离）", fontsize=13.5, fontweight="bold", y=0.98)

    # Panel 1: Slow-client isolation (healthy P99 & 100% recovery vs server degraded/closed)
    cats = ["1% 慢连接\n(4,504×980B)", "5% 慢连接\n(4,510×980B)", "SYNC_HINT 探针\n(10s关连阈值)"]
    healthy_p99 = [s1["healthy_e2e_p99_ms"], s5["healthy_e2e_p99_ms"], sh["healthy_e2e_p99_ms"]]
    degraded_k = [s1["prometheus_delta"]["backpressure_degraded"] / 1000.0,
                  s5["prometheus_delta"]["backpressure_degraded"] / 1000.0,
                  sh["prometheus_delta"]["backpressure_degraded"] / 1000.0]

    x = np.arange(len(cats))
    b1 = ax1.bar(x - 0.18, healthy_p99, width=0.34, color="#2ecc71", edgecolor="#196f3d", label="健康客户端 E2E P99 (ms)")
    ax1.set_xticks(x)
    ax1.set_xticklabels(cats, fontsize=9.8)
    ax1.set_ylabel("健康端 E2E P99 (ms)", fontsize=10, color="#196f3d")
    ax1.set_ylim(0, 520)
    ax1.set_title("① 慢连接隔离：健康端零拖垮 + 慢端 100% 补拉恢复", fontsize=11, fontweight="bold")
    ax1.grid(axis="y", linestyle="--", alpha=0.35)
    ax1_r = ax1.twinx()
    b2 = ax1_r.bar(x + 0.18, degraded_k, width=0.34, color="#e67e22", edgecolor="#873600", label="服务端背压降级帧数 (千帧)")
    ax1_r.set_ylabel("背压降级帧数 (千帧)", fontsize=10, color="#873600")
    ax1_r.set_ylim(0, 12.5)
    for b, v in zip(b1, healthy_p99):
        ax1.text(b.get_x() + b.get_width() / 2, v + 10, f"{v:.0f}ms\n(100%送达)", ha="center", fontsize=8.3, fontweight="bold", color="#196f3d")
    for b, v, extra in zip(b2, degraded_k, ["断连2/2\n补拉100%", "断连5/5\n补拉100%", "SYNC_HINT=1\n尾消息100%"]):
        ax1_r.text(b.get_x() + b.get_width() / 2, v + 0.25, f"{v:.2f}k帧\n{extra}", ha="center", fontsize=8.2, fontweight="bold", color="#873600")
    l1, lb1 = ax1.get_legend_handles_labels()
    l2, lb2 = ax1_r.get_legend_handles_labels()
    ax1.legend(l1 + l2, lb1 + lb2, loc="upper left", fontsize=8.5)

    # Panel 2: P2 -> P3 Key Reliability & Performance Leapfrog Table/Scorecard
    ax2.axis("off")
    ax2.set_title("② P2 → P3 核心指标与可靠性验收对比总表", fontsize=11, fontweight="bold", pad=12)
    table_data = [
        ["验收维度", "P2 / G0 基线", "P3 实测结果", "改善 / 结论"],
        ["3×1000 稳态接收吞吐", "258.5k 条/s", "680.4k 条/s (G4)", "+163.2% (2.63×)"],
        ["3×1000 E2E P99 延迟", "48,053 ms", "671.8 ms (G4)", "-98.6% (71.5×)"],
        ["10分钟长稳 (2.7亿送达)", "120s 积压断连", "449.3k/s · P99 214ms", "100%送达·0 FGC"],
        ["R1 混合批次毒消息隔离", "存在跳过风险", "6/6 正常消息全送达", "0 跳过 PASS"],
        ["R2 4分区 DLQ 核对", "31/32 (计数超前)", "32/32 (8/8/8/8)+故障拒提交", "100%对齐 PASS"],
        ["R3 双实例 20 并发幂等", "无原子去重", "仅 1 个 seqNo · 冲突拦截", "100%幂等 PASS"],
        ["R4 断连日志风暴体积", "179 MB", "118.7 KB (10s汇总·0脱敏漏)", "-99.93% PASS"],
        ["R5 单节点故障自动补偿", "单节点异常中断", "s1正常5/5 · s2自动补齐5/5", "100%补偿 PASS"],
    ]
    tbl = ax2.table(cellText=table_data, loc="center", cellLoc="center", colWidths=[0.28, 0.22, 0.28, 0.22])
    tbl.auto_set_font_size(False)
    tbl.set_fontsize(8.7)
    tbl.scale(1, 1.85)
    for (row, col), cell in tbl.get_celld().items():
        cell.set_edgecolor("#d5dbdb")
        if row == 0:
            cell.set_facecolor("#2c3e50")
            cell.set_text_props(color="white", fontweight="bold")
        elif row % 2 == 1:
            cell.set_facecolor("#f8f9f9")
        else:
            cell.set_facecolor("#ffffff")
        if row > 0 and col == 3:
            cell.set_text_props(color="#196f3d", fontweight="bold")

    plt.tight_layout(rect=[0, 0, 1, 0.94])
    plt.savefig(OUT_DIR / "p3_04_reliability_and_backpressure.png")
    plt.close()


chart_01()
chart_02()
chart_03()
chart_04()
print("Generated 4 P3 charts cleanly in", OUT_DIR)
