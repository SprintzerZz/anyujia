#!/usr/bin/env python3
"""
Generate all 14 publication-grade benchmark charts strictly from real raw results.
Runs with Python 3 + matplotlib + numpy (available on Server A or locally).
"""
import json
import os
import sys
from pathlib import Path
import numpy as np
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

# Use CJK font if installed, fallback cleanly to DejaVu Sans
plt.rcParams["font.sans-serif"] = ["WenQuanYi Micro Hei", "Noto Sans CJK SC", "SimHei", "DejaVu Sans"]
plt.rcParams["axes.unicode_minus"] = False
plt.rcParams["figure.dpi"] = 180
plt.rcParams["axes.grid"] = True
plt.rcParams["grid.alpha"] = 0.25

RAW = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("bench/raw-results")
OUT = Path(sys.argv[2]) if len(sys.argv) > 2 else Path("docs/optimization/charts")
OUT.mkdir(parents=True, exist_ok=True)


def load_json(p: Path):
    if not p.exists():
        return None
    return json.loads(p.read_text(encoding="utf-8"))


def load_jsonl(p: Path):
    if not p.exists():
        return []
    return [json.loads(ln) for ln in p.read_text(encoding="utf-8").splitlines() if ln.strip()]


def save(fig, name: str):
    path = OUT / name
    fig.tight_layout()
    fig.savefig(path, dpi=180, bbox_inches="tight")
    plt.close(fig)
    print(f"  [CHART] Generated {path}")


def chart_01_group_size_vs_throughput():
    t1 = RAW / "topic1"
    # Pick representative full-opt E runs for 100, 500, 1000, 5000
    specs = [
        ("100人\n(单热群)", "ablation_E_full_opt_r1_summary.json"),
        ("100人×10\n(多群并发)", "g100_multi10_s10each_summary.json"),
        ("500人\n(单热群)", "g500_hot_s50_summary.json"),
        ("1000人\n(单热群)", "g1000_hot_s50_r1_summary.json"),
        ("1000人\n(50%在线)", "g1000_partial50_online_summary.json"),
        ("1000人×3\n(多群并发)", "g1000_multi3_s20_summary.json"),
        ("5000人\n(超大群)", "g5000_hot_s50_summary.json"),
    ]
    labels, send_tps, push_k, e2e_p99 = [], [], [], []
    for lbl, fname in specs:
        d = load_json(t1 / fname)
        if not d:
            continue
        b = d.get("boxbench", {})
        labels.append(lbl)
        send_tps.append(b.get("send_qps", 0))
        push_k.append(b.get("push_rate", 0) / 1000.0)
        e2e_p99.append(b.get("e2e_latency", {}).get("p99_ms", 0))
    if not labels:
        return
    fig, ax1 = plt.subplots(figsize=(10.5, 5.2))
    x = np.arange(len(labels))
    w = 0.36
    b1 = ax1.bar(x - w/2, push_k, w, color="#2563eb", label="实际终端推送吞吐 (k msg/s)")
    ax1.set_ylabel("实际终端推送吞吐 (千条/秒)", color="#1d4ed8", fontsize=11)
    ax1.set_xticks(x)
    ax1.set_xticklabels(labels, fontsize=9.5)
    ax1.set_title("图1：不同群规模下的发送 TPS 与实际终端推送吞吐量（完整优化版）", fontsize=13, fontweight="bold")
    for bar, v in zip(b1, push_k):
        ax1.text(bar.get_x() + bar.get_width()/2, v + max(push_k)*0.015, f"{v:.1f}k", ha="center", va="bottom", fontsize=8.5, color="#1e3a8a")

    ax2 = ax1.twinx()
    b2 = ax2.bar(x + w/2, send_tps, w, color="#16a34a", alpha=0.85, label="HTTP 原始发送 TPS (msg/s)")
    ax2.set_ylabel("HTTP 原始发送 TPS (条/秒)", color="#15803d", fontsize=11)
    for bar, v in zip(b2, send_tps):
        ax2.text(bar.get_x() + bar.get_width()/2, v + max(send_tps)*0.015, f"{v:.0f}", ha="center", va="bottom", fontsize=8.5, color="#14532d")

    h1, l1 = ax1.get_legend_handles_labels()
    h2, l2 = ax2.get_legend_handles_labels()
    ax1.legend(h1 + h2, l1 + l2, loc="upper right", frameon=True)
    save(fig, "01_group_size_vs_throughput.png")


def chart_02_ablation_throughput_p99():
    t1 = RAW / "topic1"
    def avg_runs(fnames):
        ds = [load_json(t1 / f) for f in fnames]
        ds = [d for d in ds if d]
        if not ds:
            return None
        return {
            "send_qps": np.mean([d["boxbench"].get("send_qps", 0) for d in ds]),
            "push_k": np.mean([d["boxbench"].get("push_rate", 0) / 1000.0 for d in ds]),
            "http_p99": np.mean([d["boxbench"].get("http_latency", {}).get("p99_ms", 0) for d in ds]),
            "e2e_p99": np.mean([d["boxbench"].get("e2e_latency", {}).get("p99_ms", 0) for d in ds]),
        }

    groups = [
        ("A: 原始群锁\n(100人)", ["ablation_A_legacy_lock_r1_summary.json", "ablation_A_legacy_lock_r2_summary.json", "ablation_A_legacy_lock_r3_summary.json"]),
        ("B: Lua发号\n+异步批写", ["ablation_B_lua_batch_summary.json"]),
        ("C: B+序列化\n与帧复用", ["ablation_C_frame_reuse_summary.json"]),
        ("D/E: 完整优化\n+日志降噪", ["ablation_E_full_opt_r1_summary.json", "ablation_E_full_opt_r2_summary.json", "ablation_E_full_opt_r3_summary.json"]),
        ("A: 原始群锁\n(1000人)", ["g1000_ablation_A_legacy_lock_summary.json"]),
        ("E: 完整优化\n(1000人)", ["g1000_hot_s50_r1_summary.json", "g1000_hot_s50_r2_summary.json", "g1000_hot_s50_r3_summary.json"]),
    ]
    labels, tps, hp99, ep99 = [], [], [], []
    for lbl, fns in groups:
        m = avg_runs(fns)
        if not m:
            continue
        labels.append(lbl)
        tps.append(m["send_qps"])
        hp99.append(m["http_p99"])
        ep99.append(m["e2e_p99"])
    if not labels:
        return
    fig, ax1 = plt.subplots(figsize=(10.5, 5.2))
    x = np.arange(len(labels))
    bars = ax1.bar(x, tps, width=0.45, color=["#ef4444", "#f59e0b", "#3b82f6", "#16a34a", "#dc2626", "#15803d"][:len(labels)], alpha=0.88, label="HTTP 发送 TPS (msg/s)")
    ax1.set_ylabel("HTTP 发送 TPS (条/秒)", fontsize=11)
    ax1.set_xticks(x)
    ax1.set_xticklabels(labels, fontsize=9.5)
    ax1.set_title("图2：大群扇出与无锁批写优化前后吞吐量与 P99 延迟对照", fontsize=13, fontweight="bold")
    for b, v in zip(bars, tps):
        ax1.text(b.get_x() + b.get_width()/2, v + max(tps)*0.02, f"{v:.0f}/s", ha="center", va="bottom", fontsize=9, fontweight="bold")

    ax2 = ax1.twinx()
    ax2.plot(x, hp99, "o-", color="#7c3aed", lw=2.2, ms=7, label="HTTP 发送 P99 (ms)")
    ax2.plot(x, ep99, "s--", color="#0f172a", lw=2.0, ms=6, label="端到端 E2E P99 (ms)")
    ax2.set_ylabel("P99 延迟 (ms)", fontsize=11)
    for xi, v in zip(x, hp99):
        ax2.annotate(f"{v:.1f}ms", (xi, v), textcoords="offset points", xytext=(0, 8), ha="center", fontsize=8.5, color="#6d28d9")

    h1, l1 = ax1.get_legend_handles_labels()
    h2, l2 = ax2.get_legend_handles_labels()
    ax1.set_ylim(0, max(tps) * 1.24)
    ax2.set_ylim(-600, max(ep99 + hp99) * 1.22)
    ax1.legend(h1 + h2, l1 + l2, loc="upper center", ncol=3, frameon=True, fontsize=9)
    save(fig, "02_ablation_throughput_p99.png")


def chart_03_stage_cpu_utilization():
    t1 = RAW / "topic1"
    specs = [
        ("A: 群锁(100)", "ablation_A_legacy_lock_r1_summary.json"),
        ("B: Lua批写(100)", "ablation_B_lua_batch_summary.json"),
        ("C: 帧复用(100)", "ablation_C_frame_reuse_summary.json"),
        ("E: 完整优化(100)", "ablation_E_full_opt_r1_summary.json"),
        ("500人热群", "g500_hot_s50_summary.json"),
        ("1000人热群", "g1000_hot_s50_r1_summary.json"),
        ("5000人超大群", "g5000_hot_s50_summary.json"),
    ]
    labels, b_avg, b_p95, a_avg = [], [], [], []
    for lbl, fn in specs:
        d = load_json(t1 / fn)
        if not d:
            continue
        mb = d.get("monitor_b", {})
        ma = d.get("monitor_a", {})
        labels.append(lbl)
        b_avg.append(mb.get("cpu_avg", 0))
        b_p95.append(mb.get("cpu_p95", 0))
        a_avg.append(ma.get("cpu_avg", 0))
    if not labels:
        return
    fig, ax = plt.subplots(figsize=(10.5, 5.0))
    x = np.arange(len(labels))
    w = 0.27
    ax.bar(x - w, b_avg, w, color="#2563eb", label="业务机 Server B CPU 均值 (%)")
    ax.bar(x, b_p95, w, color="#dc2626", label="业务机 Server B CPU P95 (%)")
    ax.bar(x + w, a_avg, w, color="#16a34a", label="压测机 Server A CPU 均值 (%)")
    ax.set_ylabel("CPU 使用率 (%)")
    ax.set_ylim(0, 105)
    ax.set_xticks(x)
    ax.set_xticklabels(labels, fontsize=9.5)
    ax.set_title("图3：专项一各优化阶段及不同群规模 CPU 使用率对比（业务机 vs 压测机）", fontsize=13, fontweight="bold")
    for xi, v in zip(x - w, b_avg):
        ax.text(xi, v + 1.5, f"{v:.1f}%", ha="center", fontsize=8)
    for xi, v in zip(x, b_p95):
        ax.text(xi, v + 1.5, f"{v:.1f}%", ha="center", fontsize=8)
    ax.legend(loc="upper left")
    save(fig, "03_stage_cpu_utilization.png")


def chart_04_redis_staging_mysql_backlog():
    t1 = RAW / "topic1"
    rows = load_jsonl(t1 / "mon_b_g1000_hot_120s_sustained.jsonl")
    if not rows:
        rows = load_jsonl(t1 / "mon_b_g1000_hot_s50_r1.jsonl")
    if not rows:
        return
    secs = [r["sec"] for r in rows if "pending_group" in r]
    pending = [r["pending_group"] for r in rows if "pending_group" in r]
    redis_qps = [r.get("redis_qps", 0) for r in rows if "pending_group" in r]
    mysql_qps = [r.get("mysql_qps", 0) for r in rows if "pending_group" in r]

    fig, (ax1, ax2) = plt.subplots(2, 1, figsize=(10.5, 6.2), sharex=True)
    ax1.plot(secs, pending, color="#dc2626", lw=2.0, label="Redis 待落库群消息积压 (pending_group)")
    ax1.fill_between(secs, pending, alpha=0.18, color="#dc2626")
    ax1.set_ylabel("待落库积压条数")
    ax1.set_title("图4：千人群持续高并发压测下 Redis 暂存积压与 Redis/MySQL QPS 变化曲线", fontsize=12.5, fontweight="bold")
    ax1.legend(loc="upper right")

    ax2.plot(secs, redis_qps, color="#2563eb", lw=1.8, label="Redis QPS (ops/s)")
    ax2_r = ax2.twinx()
    ax2_r.plot(secs, mysql_qps, color="#16a34a", lw=1.8, linestyle="--", label="MySQL QPS (queries/s)")
    ax2.set_xlabel("压测时间 (秒)")
    ax2.set_ylabel("Redis QPS", color="#2563eb")
    ax2_r.set_ylabel("MySQL QPS", color="#16a34a")
    h1, l1 = ax2.get_legend_handles_labels()
    h2, l2 = ax2_r.get_legend_handles_labels()
    ax2.legend(h1 + h2, l1 + l2, loc="upper right")
    save(fig, "04_redis_staging_mysql_backlog.png")


def chart_05_kafka_consumer_lag():
    t1 = RAW / "topic1"
    specs = [
        ("A: 100人群锁", "ablation_A_legacy_lock_r1_summary.json"),
        ("E: 100人优化", "ablation_E_full_opt_r1_summary.json"),
        ("500人热群", "g500_hot_s50_summary.json"),
        ("1000人热群", "g1000_hot_s50_r1_summary.json"),
        ("1000人120s持续", "g1000_hot_120s_sustained_summary.json"),
        ("1000人突发", "g1000_burst_spike_summary.json"),
        ("5000人超大群", "g5000_hot_s50_summary.json"),
    ]
    labels, drain_secs, lag_vals = [], [], []
    for lbl, fn in specs:
        d = load_json(t1 / fn)
        if not d:
            continue
        b = d.get("boxbench", {})
        labels.append(lbl)
        drain_secs.append(b.get("drain_seconds", 0))
        # Parse total LAG from kafka_lag_snapshot text
        total_lag = 0
        for line in d.get("kafka_lag_snapshot", "").splitlines():
            ps = line.split()
            if len(ps) >= 6 and ps[5].isdigit():
                total_lag += int(ps[5])
        lag_vals.append(total_lag)
    if not labels:
        return
    fig, ax1 = plt.subplots(figsize=(10.5, 4.8))
    x = np.arange(len(labels))
    w = 0.38
    b1 = ax1.bar(x - w/2, drain_secs, w, color="#f59e0b", label="压测结束后排空耗时 (秒)")
    ax1.set_ylabel("排空窗口耗时 (秒)", color="#b45309")
    ax1.set_xticks(x)
    ax1.set_xticklabels(labels, fontsize=9.5)
    ax1.set_title("图5：各场景 Kafka 消费排空耗时与结束后残余 Consumer Lag 检查", fontsize=13, fontweight="bold")
    for bar, v in zip(b1, drain_secs):
        ax1.text(bar.get_x() + bar.get_width()/2, v + 0.05, f"{v:.2f}s", ha="center", va="bottom", fontsize=8.5)

    ax2 = ax1.twinx()
    b2 = ax2.bar(x + w/2, lag_vals, w, color="#2563eb", label="排空后 Kafka Consumer Lag (条)")
    ax2.set_ylabel("排空后残余 Consumer Lag (条)", color="#1d4ed8")
    ax2.set_ylim(0, max(5, max(lag_vals) * 1.3))
    for bar, v in zip(b2, lag_vals):
        ax2.text(bar.get_x() + bar.get_width()/2, v + 0.1, f"{v}", ha="center", va="bottom", fontsize=8.5)
    h1, l1 = ax1.get_legend_handles_labels()
    h2, l2 = ax2.get_legend_handles_labels()
    ax1.legend(h1 + h2, l1 + l2, loc="upper left")
    save(fig, "05_kafka_consumer_lag.png")


def chart_06_raw_vs_final_ooo():
    t2 = RAW / "topic2"
    specs = [
        ("100人群\n0~50ms/10%", "s1_g100_d50_r10_s10.json"),
        ("100人群(1万条)\n0~200ms/30%", "s1_g100_10k_d200_r30_s50.json"),
        ("100人群\n0~500ms/50%", "s1_g100_d500_r50_s100.json"),
        ("1000人群\n0~200ms/30%", "s1_g1000_d200_r30_s50.json"),
    ]
    labels, raw_pct, commit_pct = [], [], []
    for lbl, fn in specs:
        d = load_json(t2 / fn)
        if not d:
            continue
        labels.append(lbl)
        raw_pct.append(d.get("rawArrivalOutOfOrderRate", 0) * 100.0)
        commit_pct.append(d.get("finalCommitOutOfOrderRate", 0) * 100.0)
    web_ui = load_json(t2 / "web_ui_display_order.json")
    if web_ui:
        labels.append("真实 Web UI\nDOM 展示验证")
        raw_pct.append(web_ui.get("rawArrivalOutOfOrderRate", 0) * 100.0)
        commit_pct.append(web_ui.get("domDisplayOutOfOrderRate", 0) * 100.0)
    if not labels:
        return
    fig, ax = plt.subplots(figsize=(10.0, 5.0))
    x = np.arange(len(labels))
    w = 0.35
    b1 = ax.bar(x - w/2, raw_pct, w, color="#ef4444", label="原始到达乱序率 (%)")
    b2 = ax.bar(x + w/2, commit_pct, w, color="#16a34a", label="重排后最终提交/展示乱序率 (%)")
    ax.set_ylabel("乱序率 (%)")
    ax.set_xticks(x)
    ax.set_xticklabels(labels, fontsize=9.5)
    ax.set_title("图6：多实例并发注入延迟下的原始到达乱序率 vs 客户端重排后最终乱序率", fontsize=12.5, fontweight="bold")
    for bar, v in zip(b1, raw_pct):
        ax.text(bar.get_x() + bar.get_width()/2, v + max(raw_pct)*0.02, f"{v:.2f}%", ha="center", va="bottom", fontsize=9, color="#b91c1c", fontweight="bold")
    for bar, v in zip(b2, commit_pct):
        ax.text(bar.get_x() + bar.get_width()/2, v + max(raw_pct)*0.02, f"{v:.2f}%", ha="center", va="bottom", fontsize=9, color="#15803d", fontweight="bold")
    ax.legend(loc="upper right")
    save(fig, "06_raw_vs_final_out_of_order_rate.png")


def chart_07_recovery_rate_and_latency():
    t2 = RAW / "topic2"
    s3 = load_json(t2 / "s3_g100_verified.json") or load_json(t2 / "s3_g100_full.json")
    if not s3:
        return
    cases = s3.get("cases", [])
    labels, rec_rate, p50, p95, p99 = [], [], [], [], []
    for c in cases:
        if c.get("type") == "random_drop":
            labels.append(f"随机丢\n{int(c['dropRatio']*100)}%")
        elif c.get("type") == "consecutive_drop":
            labels.append(f"连续丢\n{c['consecutiveDropSize']}条")
        else:
            continue
        rec_rate.append(c.get("recoverySuccessRate", 0) * 100.0)
        lat = c.get("recoveryLatency", {})
        p50.append(lat.get("p50_ms", 0))
        p95.append(lat.get("p95_ms", 0))
        p99.append(lat.get("p99_ms", 0))
    if not labels:
        return
    fig, ax1 = plt.subplots(figsize=(10.5, 5.2))
    x = np.arange(len(labels))
    w = 0.24
    ax1.bar(x - w, p50, w, color="#3b82f6", label="恢复延迟 P50 (ms)")
    ax1.bar(x, p95, w, color="#f59e0b", label="恢复延迟 P95 (ms)")
    ax1.bar(x + w, p99, w, color="#dc2626", label="恢复延迟 P99 (ms)")
    ax1.set_ylabel("缺失消息恢复延迟 (ms)")
    ax1.set_xticks(x)
    ax1.set_xticklabels(labels, fontsize=9.5)
    ax1.set_title("图7：中间消息随机/连续缺失场景下的恢复成功率与延迟分布（真实重排协调器）", fontsize=12.5, fontweight="bold")

    ax2 = ax1.twinx()
    ax2.plot(x, rec_rate, "D-", color="#16a34a", lw=2.2, ms=7, label="恢复成功率 (%)")
    ax2.set_ylabel("恢复成功率 (%)", color="#15803d")
    ax2.set_ylim(90, 102)
    for xi, v in zip(x, rec_rate):
        ax2.annotate(f"{v:.1f}%", (xi, v), textcoords="offset points", xytext=(0, 6), ha="center", fontsize=8.5, color="#15803d", fontweight="bold")
    h1, l1 = ax1.get_legend_handles_labels()
    h2, l2 = ax2.get_legend_handles_labels()
    ax1.legend(h1 + h2, l1 + l2, loc="upper left", ncol=2)
    save(fig, "07_recovery_rate_and_latency.png")


def chart_08_storm_fixed_vs_jitter():
    t2 = RAW / "topic2"
    fig, ax = plt.subplots(figsize=(10.5, 5.0))
    styles = [
        ("A", "s6_group_A.json", "#dc2626", "Group A: 固定 300ms 补拉"),
        ("B", "s6_group_B.json", "#f59e0b", "Group B: 300~800ms 随机抖动"),
        ("C", "s6_group_C.json", "#2563eb", "Group C: B + 单飞/冷却/全局限流3"),
        ("D", "s6_group_D_fixed500.json", "#16a34a", "Group D: C + 服务端限流(500/10s)与退避"),
    ]
    plotted = False
    for tag, fn, color, label in styles:
        d = load_json(t2 / fn)
        if not d:
            continue
        # Pick complete-drop (-1) run for full 1000-client pull wave comparison (fallback to 1000ms delay)
        run = next((r for r in d.get("runs", []) if r.get("delayMs") == -1), None) or (d.get("runs") or [None])[-1]
        if not run:
            continue
        b100 = run.get("client100msBuckets", {})
        if not b100:
            continue
        max_k = min(30, max(int(k) for k in b100.keys()) + 1)
        xs = [k * 100 for k in range(max_k)]
        ys = [b100.get(str(k), 0) for k in range(max_k)]
        ax.plot(xs, ys, marker="o", ms=4, lw=2.0, color=color, label=f"{label} (峰值={run.get('peakPer100ms', 0)}/100ms)")
        plotted = True
    if not plotted:
        plt.close(fig)
        return
    ax.set_xlabel("缺口触发后经过时间 (ms，100ms 分桶)")
    ax.set_ylabel("每 100ms 窗口补拉请求数")
    ax.set_title("图8：千人群同序号全丢场景下固定补拉 vs 随机抖动/限流时间分布（100ms 粒度）", fontsize=12.5, fontweight="bold")
    ax.legend(loc="upper right")
    save(fig, "08_storm_fixed_vs_jitter_distribution.png")


def chart_09_storm_peak_reduction():
    t2 = RAW / "topic2"
    groups = ["A", "B", "C", "D"]
    data = {
        "A": load_json(t2 / "s6_group_A.json"),
        "B": load_json(t2 / "s6_group_B.json"),
        "C": load_json(t2 / "s6_group_C.json"),
        "D": load_json(t2 / "s6_group_D_fixed500.json") or load_json(t2 / "s6_group_D.json"),
    }
    if not any(data.values()):
        return
    delays = [200, 400, 500, 700, 1000, -1]
    d_labels = ["延迟200ms", "延迟400ms", "延迟500ms", "延迟700ms", "延迟1000ms", "完全丢失"]
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(12.0, 5.0))
    x = np.arange(len(delays))
    w = 0.2
    colors = {"A": "#dc2626", "B": "#f59e0b", "C": "#2563eb", "D": "#16a34a"}
    for idx, g in enumerate(groups):
        if not data[g]:
            continue
        runs_map = {r["delayMs"]: r for r in data[g].get("runs", [])}
        peaks = [runs_map.get(dl, {}).get("peakPer100ms", 0) for dl in delays]
        totals = [runs_map.get(dl, {}).get("clientInitiatedSyncReqs", 0) for dl in delays]
        offset = (idx - 1.5) * w
        ax1.bar(x + offset, peaks, w, color=colors[g], label=f"Group {g}")
        ax2.bar(x + offset, totals, w, color=colors[g], label=f"Group {g}")

    ax1.set_xticks(x)
    ax1.set_xticklabels(d_labels, fontsize=8.5, rotation=15)
    ax1.set_ylabel("峰值请求数 (req / 100ms)")
    ax1.set_title("千人群补拉峰值对比 (req/100ms)", fontsize=11.5, fontweight="bold")
    ax1.legend()

    ax2.set_xticks(x)
    ax2.set_xticklabels(d_labels, fontsize=8.5, rotation=15)
    ax2.set_ylabel("客户端发起补拉总量 (次)")
    ax2.set_title("补拉请求总量对比（含自然到达自动取消效果）", fontsize=11.5, fontweight="bold")
    ax2.legend()
    fig.suptitle("图9：千人群补拉风暴治理 A/B/C/D 四组削峰与总量下降效果对比", fontsize=13, fontweight="bold")
    save(fig, "09_storm_peak_reduction_ratio.png")


def chart_10_ordering_overhead():
    t2 = RAW / "topic2"
    d = load_json(t2 / "s10_regression.json")
    if not d:
        return
    base = d.get("baseline", {})
    ord_ = d.get("ordered", {})
    metrics = ["发送 TPS\n(msg/s)", "提交吞吐\n(k msg/s)", "E2E P99\n(ms)", "客户端 CPU\n(ms/10)", "客户端堆增量\n(MB)"]
    v_base = [
        base.get("sendQps", 0),
        base.get("commitThroughput", 0) / 1000.0,
        base.get("e2eLatency", {}).get("p99_ms", 0),
        base.get("clientCpuMs", 0) / 10.0,
        max(0, base.get("clientHeapDeltaMB", 0)),
    ]
    v_ord = [
        ord_.get("sendQps", 0),
        ord_.get("commitThroughput", 0) / 1000.0,
        ord_.get("e2eLatency", {}).get("p99_ms", 0),
        ord_.get("clientCpuMs", 0) / 10.0,
        max(0, ord_.get("clientHeapDeltaMB", 0)),
    ]
    fig, ax = plt.subplots(figsize=(10.0, 5.0))
    x = np.arange(len(metrics))
    w = 0.35
    b1 = ax.bar(x - w/2, v_base, w, color="#64748b", label="保序改造前（直接 push）")
    b2 = ax.bar(x + w/2, v_ord, w, color="#2563eb", label="完整 P0/P1 保序协调器")
    ax.set_xticks(x)
    ax.set_xticklabels(metrics, fontsize=9.5)
    ax.set_ylabel("指标数值（详见柱顶标注单位）")
    ax.set_title("图10：引入完整 P0/P1 保序机制前后的吞吐、E2E P99 与客户端资源开销对比", fontsize=12.5, fontweight="bold")
    for bar, v in zip(b1, v_base):
        ax.text(bar.get_x() + bar.get_width()/2, v + max(v_base + v_ord)*0.02, f"{v:.1f}", ha="center", fontsize=8.5)
    for bar, v in zip(b2, v_ord):
        ax.text(bar.get_x() + bar.get_width()/2, v + max(v_base + v_ord)*0.02, f"{v:.1f}", ha="center", fontsize=8.5)
    ax.legend()
    save(fig, "10_ordering_overhead_regression.png")


def chart_11_long_conn_cpu_memory():
    t3 = RAW / "topic3"
    all_t3 = load_json(t3 / "topic3_all_summaries.json")
    steps = (all_t3 or {}).get("stepped_conn", [])
    if not steps:
        # fallback: load individual step_*_summary.json
        steps = [load_json(p) for p in sorted(t3.glob("step_*_summary.json"))]
        steps = [s for s in steps if s]
    if not steps:
        return
    steps.sort(key=lambda r: r.get("target_conns", 0))
    conns = [r["boxbench"].get("alive_at_end", r.get("target_conns", 0)) / 1000.0 for r in steps]
    cpu_avg = [r.get("monitor_b", {}).get("cpu_avg", 0) for r in steps]
    cpu_p95 = [r.get("monitor_b", {}).get("cpu_p95", 0) for r in steps]
    rss_total = [r.get("monitor_b", {}).get("server1_rss_mb_max", 0) + r.get("monitor_b", {}).get("server2_rss_mb_max", 0) for r in steps]

    fig, ax1 = plt.subplots(figsize=(10.5, 5.2))
    ax1.plot(conns, cpu_avg, "o-", color="#2563eb", lw=2.2, ms=7, label="业务机稳态 CPU 均值 (%)")
    ax1.plot(conns, cpu_p95, "s--", color="#dc2626", lw=1.8, ms=6, label="业务机稳态 CPU P95 (%)")
    ax1.set_xlabel("真实在线长连接数 (千连接 / k)")
    ax1.set_ylabel("稳态 CPU 使用率 (%)", color="#1d4ed8")
    ax1.set_title("图11：阶梯式真实 WebSocket 长连接规模与业务机 CPU、双 im-server 内存关系", fontsize=12.5, fontweight="bold")

    ax2 = ax1.twinx()
    ax2.plot(conns, rss_total, "^-", color="#16a34a", lw=2.2, ms=7, label="双 im-server 总 RSS 内存 (MB)")
    ax2.set_ylabel("双 im-server 总 RSS 内存 (MB)", color="#15803d")
    for cx, rm in zip(conns, rss_total):
        ax2.annotate(f"{rm:.0f}MB", (cx, rm), textcoords="offset points", xytext=(0, 8), ha="center", fontsize=8.5, color="#15803d")
    h1, l1 = ax1.get_legend_handles_labels()
    h2, l2 = ax2.get_legend_handles_labels()
    ax1.legend(h1 + h2, l1 + l2, loc="upper left")
    save(fig, "11_long_conn_cpu_memory.png")


def extract_pure_steady_hb(mon_path: Path, target_conns: int):
    """Filter 1s monitor strictly to pure steady-state hold after connect & login-event drain."""
    rows = load_jsonl(mon_path)
    if not rows:
        return None
    # Keep rows where tcp_estab >= 98% target_conns
    connected = [r for r in rows if r.get("tcp_estab", 0) >= target_conns * 0.98]
    if len(connected) < 5:
        connected = rows[len(rows)//2:]
    # Prefer rows after platform login-event drain (platform1+platform2 cpu < 20%)
    quiet = [
        r for r in connected
        if (r.get("jvms", {}).get("platform1", {}).get("cpu_pct", 0) +
            r.get("jvms", {}).get("platform2", {}).get("cpu_pct", 0)) < 20.0
    ]
    sample = quiet[1:-1] if len(quiet) >= 6 else connected[len(connected)//3:-1]
    if not sample:
        sample = connected
    s_cpu = [
        r.get("jvms", {}).get("server1", {}).get("cpu_pct", 0) +
        r.get("jvms", {}).get("server2", {}).get("cpu_pct", 0)
        for r in sample
    ]
    h_cpu = [r.get("cpu_pct", 0) for r in sample]
    h_s = sorted(h_cpu)
    s_s = sorted(s_cpu)
    return {
        "n": len(sample),
        "host_cpu_avg": float(np.mean(h_cpu)),
        "host_cpu_p95": float(h_s[int(0.95 * (len(h_s) - 1))]),
        "server_proc_cpu_avg": float(np.mean(s_cpu)),
        "server_proc_cpu_p95": float(s_s[int(0.95 * (len(s_s) - 1))]),
    }


def chart_12_heartbeat_cpu_ablation():
    t3 = RAW / "topic3"
    tags = [
        ("A_nio_normal_hb", "A: 原始 NIO + 普通心跳", "#dc2626"),
        ("B_epoll_only", "B: Epoll", "#f59e0b"),
        ("C_epoll_shared_codec", "C: Epoll + 共享编解码", "#2563eb"),
        ("D_epoll_shared_preencoded_hb", "D: Epoll + 共享 + 预编码心跳", "#16a34a"),
    ]
    scales = [10000, 50000, 100000]
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(12.6, 5.2))
    x = np.arange(len(scales))
    w = 0.2
    any_data = False
    for idx, (tag, lbl, color) in enumerate(tags):
        host_vals, srv_vals = [], []
        for sc in scales:
            mp = t3 / f"mon_b_hb_{tag}_{sc}.jsonl"
            st = extract_pure_steady_hb(mp, sc)
            if st:
                any_data = True
                host_vals.append(st["host_cpu_avg"])
                srv_vals.append(st["server_proc_cpu_avg"])
            else:
                host_vals.append(0)
                srv_vals.append(0)
        offset = (idx - 1.5) * w
        b1 = ax1.bar(x + offset, srv_vals, w, color=color, label=lbl)
        b2 = ax2.bar(x + offset, host_vals, w, color=color, label=lbl)
        for b, v in zip(b1, srv_vals):
            if v > 0:
                ax1.text(b.get_x() + b.get_width()/2, v + 1.0, f"{v:.1f}%", ha="center", va="bottom", fontsize=8)
        for b, v in zip(b2, host_vals):
            if v > 0:
                ax2.text(b.get_x() + b.get_width()/2, v + 0.3, f"{v:.1f}%", ha="center", va="bottom", fontsize=8)
    if not any_data:
        plt.close(fig)
        return
    for ax, ylabel, title in [
        (ax1, "双 im-server 进程合计 CPU (% of 1 core)", "双 im-server 进程纯稳态心跳 CPU 占用"),
        (ax2, "业务机整机稳态 CPU 均值 (%)", "业务机整机纯稳态 CPU 均值"),
    ]:
        ax.set_xticks(x)
        ax.set_xticklabels([f"{sc//10000}万连接\n({sc//5:,} hb/s)" for sc in scales], fontsize=9.5)
        ax.set_ylim(0, ax.get_ylim()[1] * 1.18)
        ax.set_ylabel(ylabel)
        ax.set_title(title, fontsize=11.5, fontweight="bold")
        ax.legend(loc="upper left", fontsize=8.5)
    fig.suptitle("图12：心跳链路四组优化对照实验（纯稳态窗口，剔除建连与登录事件干扰）", fontsize=13, fontweight="bold")
    save(fig, "12_heartbeat_cpu_ablation.png")


def chart_13_graceful_drain_latency():
    t3 = RAW / "topic3"
    all_t3 = load_json(t3 / "topic3_all_summaries.json")
    drains = [r for r in (all_t3 or {}).get("graceful_drain", []) if r.get("signal") == "SIGTERM"]
    if not drains:
        drains = [load_json(p) for p in sorted(t3.glob("drain_SIGTERM_*_summary.json"))]
        drains = [s for s in drains if s]
    if not drains:
        return
    drains.sort(key=lambda r: r.get("n_conns", 0))
    labels = [f"{r['n_conns']:,} 连接\n(迁移 {r['boxbench'].get('reconnect_ok', 0):,})" for r in drains]
    p50 = [r["boxbench"].get("reconnect_latency", {}).get("p50_ms", 0) for r in drains]
    p95 = [r["boxbench"].get("reconnect_latency", {}).get("p95_ms", 0) for r in drains]
    p99 = [r["boxbench"].get("reconnect_latency", {}).get("p99_ms", 0) for r in drains]
    exits = [r.get("sig_to_exit_ms", 0) for r in drains]

    fig, ax1 = plt.subplots(figsize=(10.0, 5.0))
    x = np.arange(len(labels))
    w = 0.24
    ax1.bar(x - w, p50, w, color="#3b82f6", label="迁移重连延迟 P50 (ms)")
    ax1.bar(x, p95, w, color="#f59e0b", label="迁移重连延迟 P95 (ms)")
    ax1.bar(x + w, p99, w, color="#dc2626", label="迁移重连延迟 P99 (ms)")
    ax1.set_xticks(x)
    ax1.set_xticklabels(labels, fontsize=10)
    ax1.set_ylabel("客户端迁移重连耗时 (ms)")
    ax1.set_title("图13：双节点 SmartLifecycle SIGTERM 优雅下线迁移延迟分布与进程退出耗时", fontsize=12.5, fontweight="bold")

    ax2 = ax1.twinx()
    ax2.plot(x, exits, "D-", color="#16a34a", lw=2.2, ms=7, label="SIGTERM 至进程退出耗时 (ms)")
    ax2.set_ylabel("SIGTERM → 进程退出总耗时 (ms)", color="#15803d")
    for xi, v in zip(x, exits):
        ax2.annotate(f"{v:.0f}ms", (xi, v), textcoords="offset points", xytext=(0, 8), ha="center", fontsize=9, color="#15803d", fontweight="bold")
    h1, l1 = ax1.get_legend_handles_labels()
    h2, l2 = ax2.get_legend_handles_labels()
    ax1.legend(h1 + h2, l1 + l2, loc="upper left")
    save(fig, "13_graceful_drain_migration_latency.png")


def chart_14_sigterm_vs_sigkill():
    t3 = RAW / "topic3"
    term = load_json(t3 / "drain_SIGTERM_10000_summary.json")
    kill = load_json(t3 / "crash_SIGKILL_10000_summary.json")
    if not term or not kill:
        return
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(12.2, 5.0))

    tl_t = [r for r in term["boxbench"].get("timeline", []) if r["sec"] <= 46]
    tl_k = [r for r in kill["boxbench"].get("timeline", []) if r["sec"] <= 46]
    ax1.plot([r["sec"] for r in tl_t], [r["recv"] for r in tl_t], color="#16a34a", lw=2.2, label="SIGTERM 优雅下线 (每秒送达)")
    ax1.plot([r["sec"] for r in tl_k], [r["recv"] for r in tl_k], color="#dc2626", lw=2.0, linestyle="--", label="SIGKILL 强制崩溃 (每秒送达)")
    ax1.axvline(8, color="#64748b", linestyle=":", lw=1.5, label="故障注入时刻 (t=8s)")
    ax1.set_xlabel("压测活跃发送时间 (秒)")
    ax1.set_ylabel("实时送达消息数 (条/秒)")
    ax1.set_ylim(140, 215)
    ax1.set_title("10,000 连接下实时送达波动曲线 (200 QPS)", fontsize=11.5, fontweight="bold")
    ax1.legend(loc="lower right")

    # Compute peak 1-second reconnect burst from timeline deltas
    def peak_reconn_1s(tl):
        best = 0
        prev = 0
        for r in tl:
            cur = r.get("reconn_ok", 0)
            best = max(best, cur - prev)
            prev = cur
        return best

    cats = ["单秒重连洪峰\n(conn/s)", "异常断连数\n(conn)", "最大端到端\n延迟(ms/10)", "重复消息\n(条×100)"]
    v_t = [
        peak_reconn_1s(tl_t),
        term["boxbench"].get("conn_closed", 0),
        term["boxbench"].get("e2e_latency", {}).get("max_ms", 0) / 10.0,
        term["boxbench"].get("dup_recv", 0) * 100.0,
    ]
    v_k = [
        peak_reconn_1s(tl_k),
        kill["boxbench"].get("conn_closed", 0),
        kill["boxbench"].get("e2e_latency", {}).get("max_ms", 0) / 10.0,
        kill["boxbench"].get("dup_recv", 0) * 100.0,
    ]
    raw_t = [f"{v_t[0]:.0f}/s", f"{int(v_t[1])}", f"{term['boxbench'].get('e2e_latency',{}).get('max_ms',0):.1f}ms", f"{term['boxbench'].get('dup_recv',0)}条"]
    raw_k = [f"{v_k[0]:.0f}/s", f"{int(v_k[1])}", f"{kill['boxbench'].get('e2e_latency',{}).get('max_ms',0):.0f}ms", f"{kill['boxbench'].get('dup_recv',0)}条"]
    x = np.arange(len(cats))
    w = 0.35
    b1 = ax2.bar(x - w/2, v_t, w, color="#16a34a", label="SIGTERM 优雅下线")
    b2 = ax2.bar(x + w/2, v_k, w, color="#dc2626", label="SIGKILL 异常退出")
    ax2.set_xticks(x)
    ax2.set_xticklabels(cats, fontsize=9.2)
    ax2.set_ylim(0, max(v_t + v_k) * 1.18)
    ax2.set_title("冲击强度与异常指标对比 (10,000 连接)", fontsize=11.5, fontweight="bold")
    for b, txt in zip(b1, raw_t):
        ax2.text(b.get_x() + b.get_width()/2, b.get_height() + max(v_t + v_k)*0.02, txt, ha="center", fontsize=8.5, color="#15803d", fontweight="bold")
    for b, txt in zip(b2, raw_k):
        ax2.text(b.get_x() + b.get_width()/2, b.get_height() + max(v_t + v_k)*0.02, txt, ha="center", fontsize=8.5, color="#b91c1c", fontweight="bold")
    ax2.legend(loc="upper left", frameon=True)
    fig.suptitle("图14：双 im-server 节点 SIGTERM 优雅下线 vs SIGKILL 异常崩溃恢复对比", fontsize=13, fontweight="bold")
    save(fig, "14_sigterm_vs_sigkill_recovery.png")


def main():
    print(f"Generating 14 charts from {RAW} -> {OUT}")
    chart_01_group_size_vs_throughput()
    chart_02_ablation_throughput_p99()
    chart_03_stage_cpu_utilization()
    chart_04_redis_staging_mysql_backlog()
    chart_05_kafka_consumer_lag()
    chart_06_raw_vs_final_ooo()
    chart_07_recovery_rate_and_latency()
    chart_08_storm_fixed_vs_jitter()
    chart_09_storm_peak_reduction()
    chart_10_ordering_overhead()
    chart_11_long_conn_cpu_memory()
    chart_12_heartbeat_cpu_ablation()
    chart_13_graceful_drain_latency()
    chart_14_sigterm_vs_sigkill()
    print("Done generating charts!")


if __name__ == "__main__":
    main()
