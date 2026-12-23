#!/usr/bin/env python3
"""Print complete, exact audit tables from bench/raw-results/{topic1,topic2,topic3}."""
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RAW = ROOT / "bench" / "raw-results"


def dump_topic1():
    p = RAW / "topic1" / "topic1_all_summaries.json"
    if not p.exists():
        return
    data = json.loads(p.read_text(encoding="utf-8"))
    print("=== TOPIC 1 ALL 27 RUNS ===")
    for d in data:
        b = d["boxbench"]
        bs = d["batch_stats"]
        rows = bs["p1"].get("groupBatchRows", 0) + bs["p2"].get("groupBatchRows", 0)
        fl = bs.get("flushes", 0)
        b_avg = rows / fl if fl > 0 else 0.0
        hl = b.get("http_latency", {})
        el = b.get("e2e_latency", {})
        mb = d.get("monitor_b", {})
        ma = d.get("monitor_a", {})
        pers = d.get("persistence", {})
        up = b.get("upstream_dist", {})
        print(
            f"{d['label']:30s} | g={b.get('group_size',0):4d}x{b.get('groups',1)} on={b.get('online_ratio',1):.1f} "
            f"s={b.get('senders_total',0):3d} sz={b.get('msg_size',0):4d} | "
            f"sent={b.get('send_ok',0):6d} qps={b.get('send_qps',0):6.1f} | "
            f"recv={b.get('recv_group',0):8d} push={b.get('push_rate',0):8.1f} | "
            f"http(avg/50/95/99/max)={hl.get('avg_ms',0):5.1f}/{hl.get('p50_ms',0):5.1f}/{hl.get('p95_ms',0):6.1f}/{hl.get('p99_ms',0):7.2f}/{hl.get('max_ms',0):7.1f} | "
            f"e2e(avg/50/95/99/max)={el.get('avg_ms',0):6.1f}/{el.get('p50_ms',0):6.1f}/{el.get('p95_ms',0):7.1f}/{el.get('p99_ms',0):8.2f}/{el.get('max_ms',0):8.1f} | "
            f"batch={b_avg:5.1f}({fl:4d}) | "
            f"cpuB={mb.get('cpu_avg',0):4.1f}/{mb.get('cpu_p95',0):4.1f}% cpuA={ma.get('cpu_avg',0):4.1f}% | "
            f"rq={mb.get('redis_qps_avg',0):6.0f}/{mb.get('redis_qps_max',0):6.0f} mq={mb.get('mysql_qps_avg',0):5.0f}/{mb.get('mysql_qps_max',0):5.0f} pgMax={mb.get('pending_group_max',0):4d} | "
            f"p1/p2={up.get('127.0.0.1:18888',0)}/{up.get('127.0.0.1:18898',0)} | "
            f"comp={b.get('delivery_completeness',0)*100:.2f}% pers={pers.get('persistence_completeness_rate',0)*100:.2f}% gaps={pers.get('seq_gaps_total',0)}"
        )


def dump_topic2():
    t2 = RAW / "topic2"
    if not t2.exists():
        return
    print("\n=== TOPIC 2 S1 ===")
    for fn in ["s1_g100_d50_r10_s10.json", "s1_g100_10k_d200_r30_s50.json", "s1_g100_d500_r50_s100.json", "s1_g1000_d200_r30_s50.json"]:
        p = t2 / fn
        if not p.exists():
            continue
        d = json.loads(p.read_text(encoding="utf-8"))
        wl = d["reorderWaitLatency"]
        print(
            f"{fn:32s} | sent={d['sentOK']:5d} raw={d['rawArrivalTotal']:7d} rawOOO={d['rawArrivalOutOfOrder']:7d} ({d['rawArrivalOutOfOrderRate']*100:5.2f}%) "
            f"| com={d['finalCommitTotal']:7d} comOOO={d['finalCommitOutOfOrder']} ({d['finalCommitOutOfOrderRate']*100:.2f}%) "
            f"| rec={d['fullyRecoveredClients']}/{d['params']['connectedClients']} | wait(avg/50/95/99/max)={wl['avg_ms']:.1f}/{wl['p50_ms']}/{wl['p95_ms']}/{wl['p99_ms']}/{wl['max_ms']} "
            f"| buf(avg/max)={d['avgBufferLen']:.1f}/{d['maxBufferLen']} | syncs={d['totalSyncCalls']}"
        )
    print("\n=== TOPIC 2 S6 STORM ABLATION (A / B / C / D_200 / D_500) ===")
    for tag, fn in [
        ("A_fixed300", "s6_group_A.json"),
        ("B_jitter", "s6_group_B.json"),
        ("C_sf_cd_g3", "s6_group_C.json"),
        ("D_lim200_def", "s6_group_D.json"),
        ("D_lim500_fix", "s6_group_D_fixed500.json"),
    ]:
        p = t2 / fn
        if not p.exists():
            continue
        d = json.loads(p.read_text(encoding="utf-8"))
        for r in d.get("runs", []):
            sl = r.get("syncApiLatency", {})
            print(
                f"{tag:14s} delay={r['delayMs']:4d} | rec={r['recoveredCount']:4d}/{r['clients']} ({r['allRecoveredMs']:5d}ms) | "
                f"cliInit={r['clientInitiatedSyncReqs']:4d} cancel={r['autoCancelledPulls']:3d} srvAcc={r['serverSyncAccepted']:4d} srvRL={r['serverSyncRateLimited']:4d} dbQ={r['serverDbQueries']:4d} flush={r['serverFlushPendingCalls']} | "
                f"pk10={r['peakPer10ms']:3d} pk100={r['peakPer100ms']:3d} pk1s={r['peakPer1s']:4d} | p99={sl.get('p99_ms',0):6.2f}ms"
            )


def dump_topic3():
    t3 = RAW / "topic3"
    if not t3.exists():
        return
    print("\n=== TOPIC 3 STEPPED + 15-MIN SOAK ===")
    for fn in [
        "step_100_3min", "step_1000_3min", "step_5000_3min", "step_10000_3min",
        "step_50000_3min", "step_100000_3min", "step_200000_3min", "step_300000_3min",
        "soak_15min_300000",
    ]:
        p = t3 / f"{fn}_summary.json"
        if not p.exists():
            continue
        d = json.loads(p.read_text(encoding="utf-8"))
        b = d["boxbench"]
        mb = d["monitor_b"]
        cl = b.get("connect_latency", {})
        # Pure steady CPU & host memory delta from mon_b jsonl
        mp = t3 / f"mon_b_{fn}.jsonl"
        pure_cpu, pure_p95, mem_peak = mb.get("cpu_avg", 0), mb.get("cpu_p95", 0), mb.get("mem_used_mb_max", 0)
        if mp.exists():
            rows = [json.loads(l) for l in mp.read_text(encoding="utf-8").splitlines() if l.strip()]
            steady = [r for r in rows if r.get("tcp_estab", 0) >= d["target_conns"] * 0.98]
            if len(steady) >= 10:
                steady = steady[5:-2]
                cs = [r["cpu_pct"] for r in steady]
                cs_s = sorted(cs)
                pure_cpu = sum(cs) / len(cs)
                pure_p95 = cs_s[int(0.95 * (len(cs_s) - 1))]
        print(
            f"{fn:20s} | ok={b.get('conn_ok',0):6d}/{d['target_conns']:6d} alive={b.get('alive_at_end',0):6d} cls={b.get('conn_closed',0):3d} "
            f"rate={b.get('connect_rate',0):5.0f}/s clP99={cl.get('p99_ms',0):6.2f}ms hb={b.get('hb_sent',0):7d}/{b.get('hb_pong',0):7d} | "
            f"pureCPU={pure_cpu:5.2f}/{pure_p95:5.2f}% memB={mem_peak:7.1f}MB "
            f"s1/s2_rss={mb.get('server1_rss_mb_max',0):6.1f}/{mb.get('server2_rss_mb_max',0):6.1f} "
            f"s1/s2_old={mb.get('server1_old_mb_max',0):5.1f}/{mb.get('server2_old_mb_max',0):5.1f} "
            f"ygc={mb.get('server1_ygc_delta',0)}/{mb.get('server2_ygc_delta',0)} ygct={mb.get('server1_ygct_delta_s',0):.3f}/{mb.get('server2_ygct_delta_s',0):.3f}s "
            f"fd={mb.get('open_fds_max',0)} retr={mb.get('tcp_retrans_pct_max',0):.4f}%"
        )

    print("\n=== TOPIC 3 SIGTERM vs SIGKILL ===")
    for fn in ["drain_SIGTERM_1000", "drain_SIGTERM_10000", "drain_SIGTERM_50000", "crash_SIGKILL_10000"]:
        p = t3 / f"{fn}_summary.json"
        if not p.exists():
            continue
        d = json.loads(p.read_text(encoding="utf-8"))
        b = d["boxbench"]
        rl = b.get("reconnect_latency", {})
        print(
            f"{fn:22s} | tgt={b.get('target_on_drain_node',0):5d} sig6={b.get('reconnect_signals',0):5d} "
            f"ok={b.get('reconnect_ok',0):5d} fail={b.get('reconnect_fail',0):2d} "
            f"probe={b.get('probe_verified_recv',0)}/{b.get('probe_sent',0)} | "
            f"rl(avg/50/95/99/max)={rl.get('avg_ms',0):.1f}/{rl.get('p50_ms',0):.1f}/{rl.get('p95_ms',0):.1f}/{rl.get('p99_ms',0):.1f}/{rl.get('max_ms',0):.1f} | "
            f"sent={b.get('send_ok',0)} recv={b.get('recv_private',0)} lossRT={b.get('loss_realtime',0)} dup={b.get('dup_recv',0)} ooo={b.get('out_of_order_recv',0)} "
            f"syncReq={b.get('sync_pull_reqs',0)} syncRec={b.get('sync_recovered_msgs',0)} comp={b.get('final_completeness',0)*100:.2f}% "
            f"exit={d.get('sig_to_exit_ms',0)}ms zeroSec={d.get('unavailable_zero_recv_secs',0)}"
        )

    print("\n=== TOPIC 3 ACTIVE MIXED LOAD ===")
    for fn in [
        "mixed_10000_act1pct", "mixed_10000_act5pct", "mixed_10000_act10pct",
        "mixed_50000_act1pct", "mixed_50000_act5pct", "mixed_50000_act10pct",
        "mixed_100000_act1pct", "mixed_100000_act5pct",
    ]:
        p = t3 / f"{fn}_summary.json"
        if not p.exists():
            continue
        d = json.loads(p.read_text(encoding="utf-8"))
        b = d["boxbench"]
        mb = d["monitor_b"]
        hl = b.get("http_latency", {})
        el = b.get("e2e_latency", {})
        print(
            f"{fn:22s} | conn={b.get('conn_ok',0):6d} act={b.get('active_senders',0):4d} qps={b.get('send_qps',0):5.1f} | "
            f"httpP99={hl.get('p99_ms',0):5.2f}ms e2e(50/95/99)={el.get('p50_ms',0):4.1f}/{el.get('p95_ms',0):4.1f}/{el.get('p99_ms',0):5.2f}ms | "
            f"loss={b.get('loss',0):3d} churn={b.get('churn_triggered',0)}/{b.get('reconnect_ok',0)} | cpuB={mb.get('cpu_avg',0):5.2f}/{mb.get('cpu_p95',0):5.2f}%"
        )


if __name__ == "__main__":
    dump_topic1()
    dump_topic2()
    dump_topic3()
