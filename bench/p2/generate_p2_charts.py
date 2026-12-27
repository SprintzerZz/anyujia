#!/usr/bin/env python3
"""
Generate 4 publication-grade P2 benchmark charts strictly from real raw results under bench/raw-results/p2/.
"""
import json
import sys
from pathlib import Path
import numpy as np
import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt

plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "WenQuanYi Micro Hei", "Noto Sans CJK SC", "DejaVu Sans"]
plt.rcParams["axes.unicode_minus"] = False
plt.rcParams["figure.dpi"] = 180
plt.rcParams["axes.grid"] = True
plt.rcParams["grid.alpha"] = 0.25

RAW = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("bench/raw-results/p2")
OUT = Path(sys.argv[2]) if len(sys.argv) > 2 else Path("docs/optimization/charts")
OUT.mkdir(parents=True, exist_ok=True)


def load_json(p: Path):
    if not p.exists():
        return None
    return json.loads(p.read_text(encoding="utf-8"))


def save(fig, name: str):
    path = OUT / name
    fig.tight_layout()
    fig.savefig(path, dpi=180, bbox_inches="tight")
    plt.close(fig)
    print(f"  [CHART] Generated {path}")


def chart_p2_01_kafka_multipartition():
    d = load_json(RAW / "kafka" / "p2_kafka_all_summaries.json")
    if not d:
        print("  [SKIP] kafka summaries not found")
        return
    runs = d.get("runs", [])
    by_key = {(r["config"], r["case"]["name"]): r for r in runs}

    cfgs = [
        ("P2_A_1p_1c_1pub", "P=1 / C=1\n(P1 基线)", "#94a3b8"),
        ("P2_B_2p_2c_2pub", "P=2 / C=2\n(2分区)", "#60a5fa"),
        ("P2_C_4p_4c_4pub", "P=4 / C=4\n(P2 默认)", "#2563eb"),
        ("P2_D_8p_4c_4pub", "P=8 / C=4\n(8分区)", "#1d4ed8"),
    ]
    cases = [
        ("multi10_g100_s100", "10×100人\n多群并发"),
        ("multi2_g500_s100", "2×500人\n多群并发"),
        ("multi3_g1000_s60", "3×1000人\n大群并发"),
        ("hot1_g1000_s50", "1×1000人\n单热群(对照)"),
    ]

    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(13.5, 5.2))
    x = np.arange(len(cases))
    w = 0.19

    for idx, (cfg_key, cfg_lbl, color) in enumerate(cfgs):
        push_vals = []
        p99_vals = []
        for cname, _ in cases:
            r = by_key.get((cfg_key, cname))
            bb = r.get("boxbench", {}) if r else {}
            push_vals.append(bb.get("push_rate", 0) / 1000.0)
            p99_vals.append(bb.get("e2e_latency", {}).get("p99_ms", 0))
        offset = (idx - 1.5) * w
        bars1 = ax1.bar(x + offset, push_vals, w, label=cfg_lbl, color=color)
        for b, v in zip(bars1, push_vals):
            if v > 0:
                ax1.text(b.get_x() + b.get_width() / 2, v + max(push_vals) * 0.015, f"{v:.0f}k", ha="center", va="bottom", fontsize=7.5)

        bars2 = ax2.bar(x + offset, p99_vals, w, label=cfg_lbl, color=color)
        for b, v in zip(bars2, p99_vals):
            if v > 0:
                ax2.text(b.get_x() + b.get_width() / 2, v + max(p99_vals) * 0.015, f"{v:.0f}", ha="center", va="bottom", fontsize=7.5)

    ax1.set_title("图P2-1a：Kafka 分区与消费并行度 vs 实际终端推送吞吐 (k msg/s)", fontsize=11.5, fontweight="bold")
    ax1.set_ylabel("实际终端推送吞吐 (千条/秒)", fontsize=10.5)
    ax1.set_xticks(x)
    ax1.set_xticklabels([c[1] for c in cases], fontsize=9.5)
    ax1.legend(loc="upper left", fontsize=8.5, frameon=True)

    ax2.set_title("图P2-1b：Kafka 分区与消费并行度 vs 端到端 P99 延迟 (ms)", fontsize=11.5, fontweight="bold")
    ax2.set_ylabel("E2E P99 延迟 (ms)", fontsize=10.5)
    ax2.set_xticks(x)
    ax2.set_xticklabels([c[1] for c in cases], fontsize=9.5)
    ax2.legend(loc="upper right", fontsize=8.5, frameon=True)

    save(fig, "p2_01_kafka_multipartition_ab.png")


def chart_p2_02_observability():
    d = load_json(RAW / "observability" / "p2_observability.json")
    if not d:
        print("  [SKIP] observability json not found")
        return
    sc = d.get("scenarios", {})
    b1 = sc.get("B1_client_ordering_metrics", {})
    b2 = sc.get("B2_server_storm_detection", {})
    b2rl = sc.get("B2_rate_limit_rejection_live", {})
    b5 = sc.get("B5_metrics_ingest_overhead", {})

    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(13.2, 5.0))

    # Left: Reorder wait histogram cumulative buckets from Prometheus
    buckets = b1.get("histogram_buckets", {})
    pts = [(float(k) * 1000.0, v) for k, v in buckets.items() if k != "+Inf"]
    pts.sort(key=lambda t: t[0])
    total = buckets.get("+Inf", pts[-1][1] if pts else 1) or 1
    if pts:
        # Focus on <= 2000ms buckets for readable CDF
        xs = [p[0] for p in pts if p[0] <= 2500]
        ys = [p[1] / total * 100.0 for p in pts if p[0] <= 2500]
        ax1.plot(xs, ys, marker="o", linewidth=2.2, color="#2563eb", label="Prometheus 直方图累计分布 (CDF)")
        ax1.axhline(99.0, color="#dc2626", linestyle="--", linewidth=1.2, label=f"P99 估算 = {b1.get('reorder_wait_p99_ms', 0):.0f} ms")
        ax1.axvline(500.0, color="#f59e0b", linestyle=":", linewidth=1.4, label="告警阈值 (500 ms)")
        ax1.set_title(f"图P2-2a：客户端重排等待直方图 (乱序率 {b1.get('out_of_order_rate',0)*100:.1f}%)", fontsize=11.5, fontweight="bold")
        ax1.set_xlabel("重排等待时间上限 le (ms)", fontsize=10)
        ax1.set_ylabel("累计占比 (%)", fontsize=10)
        ax1.set_ylim(0, 105)
        ax1.legend(loc="lower right", fontsize=8.5)

    # Right: Metrics ingest latency + live alert verification bars
    labels = ["上报 Avg", "上报 P50", "上报 P95", "上报 P99", "上报 Max"]
    vals = [
        b5.get("latency_avg_ms", 0),
        b5.get("latency_p50_ms", 0),
        b5.get("latency_p95_ms", 0),
        b5.get("latency_p99_ms", 0),
        b5.get("latency_max_ms", 0),
    ]
    colors = ["#38bdf8", "#2563eb", "#1d4ed8", "#7c3aed", "#9333ea"]
    bars = ax2.bar(labels, vals, color=colors, width=0.52)
    for b, v in zip(bars, vals):
        ax2.text(b.get_x() + b.get_width() / 2, v + max(vals) * 0.02, f"{v:.2f}ms", ha="center", va="bottom", fontsize=9)
    subtitle = (
        f"POST /message/sync/metrics ({b5.get('actual_qps',0):.1f} QPS, 错误={b5.get('error_count',0)})\n"
        f"风暴检测={b2.get('storm_burst_window_delta',0):.0f}次 | 限流拦截={b2rl.get('rejected',0)}/{b2rl.get('fired',0)}"
    )
    ax2.set_title(f"图P2-2b：指标上报链路开销与实时告警验证\n{subtitle}", fontsize=10.5, fontweight="bold")
    ax2.set_ylabel("请求耗时 (ms)", fontsize=10)

    save(fig, "p2_02_prometheus_observability_storm.png")


def chart_p2_03_intervals():
    d = load_json(RAW / "intervals" / "p2_intervals_summary.json")
    if not d:
        print("  [SKIP] intervals summary not found")
        return
    perf = d.get("sql_perf_500k_rows_warm") or d.get("sql_perf_500k_rows", {})
    stints = [("1_stint", "1 段\n(常态成员)"), ("5_stints", "5 段\n(高频进退)"), ("20_stints", "20 段\n(极端测试)")]

    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(12.8, 4.9))
    x = np.arange(len(stints))
    w = 0.34

    sync_qps = [perf.get(f"{k}_sync", {}).get("qps", 0) for k, _ in stints]
    hist_qps = [perf.get(f"{k}_history", {}).get("qps", 0) for k, _ in stints]
    sync_p99 = [perf.get(f"{k}_sync", {}).get("p99_ms", 0) for k, _ in stints]
    hist_p99 = [perf.get(f"{k}_history", {}).get("p99_ms", 0) for k, _ in stints]

    b1 = ax1.bar(x - w / 2, sync_qps, w, label="/message/group/sync", color="#2563eb")
    b2 = ax1.bar(x + w / 2, hist_qps, w, label="/message/group/history", color="#16a34a")
    for bars in (b1, b2):
        for bar in bars:
            v = bar.get_height()
            ax1.text(bar.get_x() + bar.get_width() / 2, v + max(sync_qps + hist_qps) * 0.015, f"{v:.0f}", ha="center", va="bottom", fontsize=9)
    ax1.set_title("图P2-3a：50 万区间记录表下不同进退段数 QPS（40并发）", fontsize=11.5, fontweight="bold")
    ax1.set_ylabel("吞吐量 (QPS)", fontsize=10.5)
    ax1.set_xticks(x)
    ax1.set_xticklabels([s[1] for s in stints], fontsize=9.5)
    ax1.legend(loc="upper right")

    b3 = ax2.bar(x - w / 2, sync_p99, w, label="/sync P99 (ms)", color="#f59e0b")
    b4 = ax2.bar(x + w / 2, hist_p99, w, label="/history P99 (ms)", color="#dc2626")
    for bars in (b3, b4):
        for bar in bars:
            v = bar.get_height()
            ax2.text(bar.get_x() + bar.get_width() / 2, v + max(sync_p99 + hist_p99) * 0.015, f"{v:.1f}ms", ha="center", va="bottom", fontsize=9)
    ax2.set_title("图P2-3b：50 万区间记录表下不同进退段数 P99 延迟（索引命中）", fontsize=11.5, fontweight="bold")
    ax2.set_ylabel("P99 响应延迟 (ms)", fontsize=10.5)
    ax2.set_xticks(x)
    ax2.set_xticklabels([s[1] for s in stints], fontsize=9.5)
    ax2.legend(loc="upper left")

    save(fig, "p2_03_multi_rejoin_500k_sql_perf.png")


def chart_p2_04_local_cache():
    sq = load_json(RAW / "local-cache" / "p2_sqlite_sharded_bench.json")
    idb = load_json(RAW / "local-cache" / "p2_browser_indexeddb_bench.json")
    if not sq and not idb:
        print("  [SKIP] local cache jsons not found")
        return

    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(13.2, 5.0))
    engines = []
    p1_ms, p2_ms = [], []
    p1_mb, p2_mb = [], []
    if idb:
        engines.append("Web Chromium\nIndexedDB (Dexie v6)")
        p1_ms.append(idb["D1_supergroup_50k_ingest"]["flat_p1"]["total_ms"])
        p2_ms.append(idb["D1_supergroup_50k_ingest"]["sharded_p2"]["total_ms"])
        p1_mb.append(idb["D1_supergroup_50k_ingest"]["flat_p1"]["estimated_payload_kb"] / 1024.0)
        p2_mb.append(idb["D1_supergroup_50k_ingest"]["sharded_p2"]["payload_kb"] / 1024.0)
    if sq:
        engines.append("App SQLite\n(WAL 真实落盘)")
        p1_ms.append(sq["D1_supergroup_50k_ingest"]["flat_p1"]["total_ms"])
        p2_ms.append(sq["D1_supergroup_50k_ingest"]["sharded_p2"]["total_ms"])
        p1_mb.append(sq["D1_supergroup_50k_ingest"]["flat_p1"]["db_file_kb"] / 1024.0)
        p2_mb.append(sq["D1_supergroup_50k_ingest"]["sharded_p2"]["db_file_kb"] / 1024.0)

    x = np.arange(len(engines))
    w = 0.34
    b1 = ax1.bar(x - w / 2, p1_ms, w, label="P1 全量单表 messages", color="#94a3b8")
    b2 = ax1.bar(x + w / 2, p2_ms, w, label="P2 200条分片 + LRU(25片)", color="#2563eb")
    for b, v in zip(b1, p1_ms):
        ax1.text(b.get_x() + b.get_width() / 2, v + max(p1_ms) * 0.02, f"{v:.0f} ms", ha="center", va="bottom", fontsize=9.5)
    for b, v, base in zip(b2, p2_ms, p1_ms):
        pct = (v - base) / base * 100.0
        ax1.text(b.get_x() + b.get_width() / 2, v + max(p1_ms) * 0.02, f"{v:.0f} ms\n({pct:+.1f}%)", ha="center", va="bottom", fontsize=9, color="#1d4ed8", fontweight="bold")
    ax1.set_title("图P2-4a：超大群 5 万条入库总耗时对比 (500×100批)", fontsize=11.5, fontweight="bold")
    ax1.set_ylabel("入库总耗时 (ms)", fontsize=10.5)
    ax1.set_xticks(x)
    ax1.set_xticklabels(engines, fontsize=10)
    ax1.set_ylim(0, max(p1_ms) * 1.18)
    ax1.legend(loc="upper right", fontsize=9, frameon=True)

    b3 = ax2.bar(x - w / 2, p1_mb, w, label="P1 全量存储 (50,000条)", color="#f87171")
    b4 = ax2.bar(x + w / 2, p2_mb, w, label="P2 分片LRU存储 (25片/5,000条)", color="#16a34a")
    for b, v in zip(b3, p1_mb):
        ax2.text(b.get_x() + b.get_width() / 2, v + max(p1_mb) * 0.02, f"{v:.2f} MB", ha="center", va="bottom", fontsize=9.5)
    for b, v, base in zip(b4, p2_mb, p1_mb):
        pct = (v - base) / base * 100.0
        ax2.text(b.get_x() + b.get_width() / 2, v + max(p1_mb) * 0.02, f"{v:.2f} MB\n({pct:.1f}%)", ha="center", va="bottom", fontsize=9, color="#15803d", fontweight="bold")
    ax2.set_title("图P2-4b：超大群本地存储占用对比 (冷启动 /sync 减少 100%)", fontsize=11.5, fontweight="bold")
    ax2.set_ylabel("本地存储空间 (MB)", fontsize=10.5)
    ax2.set_xticks(x)
    ax2.set_xticklabels(engines, fontsize=10)
    ax2.set_ylim(0, max(p1_mb) * 1.24)
    ax2.legend(loc="upper left", fontsize=9, frameon=True)

    save(fig, "p2_04_local_sharded_cache_bench.png")


def main():
    chart_p2_01_kafka_multipartition()
    chart_p2_02_observability()
    chart_p2_03_intervals()
    chart_p2_04_local_cache()


if __name__ == "__main__":
    main()
