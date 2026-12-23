#!/usr/bin/env python3
"""
Topic 1 Runner: Group Fanout & Lock-Free Batch Write Benchmarks
Executes:
  - P0 Ablation A / B / C / D / E on 100-member hot group (with 3 repeats on A & E, plus 30s+120s sustained on E)
  - P0 Group Scale sweep: 100, 500, 1000 (single hot + multi-group + 50% partial online + 3 repeats + 30s+120s sustained), 5000
  - P1 Concurrency sweep (10, 50, 100, 200 senders on 1000-member group)
  - P1 Message size sweep (128B, 512B, 1KB on 1000-member group)
  - P1 Burst vs Sustained & Rate-Limit ON vs OFF capacity test
Every run captures:
  - 1s Server A + Server B resource/JVM/Redis/MySQL/pending monitors
  - Dual im-platform /bench/fault/metrics (batch flushes & average batch size)
  - MySQL persisted row count & seqNo gap verification (persistence completeness)
  - Kafka consumer lag snapshot
"""
import json
import os
import sys
import time
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "bench" / "scripts"))
import ssh_helper  # noqa: E402

RAW_DIR = ROOT / "bench" / "raw-results" / "topic1"
RAW_DIR.mkdir(parents=True, exist_ok=True)

WS_ALL = (
    "ws://172.27.0.12:8878/im,ws://172.27.0.12:8888/im,"
    "ws://172.27.0.12:8871/im,ws://172.27.0.12:8881/im,"
    "ws://172.27.0.12:8872/im,ws://172.27.0.12:8882/im"
)
HTTP_BASE = "http://172.27.0.12:8080"


class DualSSH:
    def __init__(self):
        self.a = ssh_helper.open_ssh("A", timeout=30)
        self.b = ssh_helper.open_ssh("B", timeout=30)

    def close(self):
        self.a.close()
        self.b.close()

    def exec(self, which: str, cmd: str, timeout: int = 300, check: bool = True):
        c = self.a if which == "A" else self.b
        _, out, err = c.exec_command(cmd, timeout=timeout)
        rc = out.channel.recv_exit_status()
        so = out.read().decode("utf-8", "replace")
        se = err.read().decode("utf-8", "replace")
        if check and rc != 0:
            raise RuntimeError(f"[{which}] rc={rc} cmd={cmd[:120]}\nOUT:{so[-400:]}\nERR:{se[-400:]}")
        return rc, so, se

    def get(self, which: str, remote: str, local: Path):
        c = self.a if which == "A" else self.b
        local.parent.mkdir(parents=True, exist_ok=True)
        sftp = c.open_sftp()
        try:
            sftp.get(remote, str(local))
        finally:
            sftp.close()


def configure_server_b(d: DualSSH, env_vars: dict, reset_state: bool = True):
    env_str = " ".join(f"{k}={v}" for k, v in env_vars.items())
    action = "reset-state" if reset_state else "start all"
    print(f"\n[ServerB] Reconfiguring ({action}): {env_str}")
    if not reset_state:
        d.exec("B", "bash /opt/boxim/manage_server_b.sh stop all", timeout=90)
    d.exec("B", f"{env_str} bash /opt/boxim/manage_server_b.sh {action}", timeout=180)
    _, st, _ = d.exec("B", "bash /opt/boxim/manage_server_b.sh status", timeout=30)
    print(st.strip())


def run_group_case(d: DualSSH, label: str, extra_args: str, timeout: int = 360):
    print(f"\n==================== TOPIC1 CASE: {label} ====================")
    out_remote = f"/opt/boxbench/results/t1_{label}.jsonl"
    mon_a_remote = f"/opt/boxbench/results/mon_a_t1_{label}.jsonl"
    mon_b_remote = f"/opt/boxim/logs/mon_b_t1_{label}.jsonl"

    # Reset platform fault metrics before run
    d.exec("A", f"curl -sf -X POST {HTTP_BASE}/bench-p1/bench/fault/resetMetrics >/dev/null; curl -sf -X POST {HTTP_BASE}/bench-p2/bench/fault/resetMetrics >/dev/null", timeout=15)
    # Count pre-existing DB rows in im_group_message
    _, pre_sql, _ = d.exec(
        "B",
        'set -a; . /opt/boxim/.env; set +a; sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" -N im_platform -e "SELECT COUNT(*) FROM im_group_message;"',
        timeout=20,
    )
    pre_rows = int(pre_sql.strip().splitlines()[-1] or 0)

    # Start 1s monitors on both A and B
    d.exec("A", f"rm -f {out_remote} {mon_a_remote}; nohup python3 /opt/boxbench/scripts/monitor_server.py --role loadgen --out {mon_a_remote} --interval 1 >/dev/null 2>&1 & echo $! > /tmp/mon_a.pid", timeout=15)
    d.exec("B", f"rm -f {mon_b_remote}; nohup python3 /opt/boxim/monitor_server.py --role business --out {mon_b_remote} --interval 1 >/dev/null 2>&1 & echo $! > /tmp/mon_b.pid", timeout=15)

    cmd = (
        f"ulimit -n 1048576 || true; "
        f"/opt/boxbench/boxbench/boxbench -mode group "
        f"-http {HTTP_BASE} -ws {WS_ALL} -groups /opt/boxbench/groups.json "
        f"-label {label} -out {out_remote} {extra_args}"
    )
    print(f"[A] CMD: {cmd}")
    t0 = time.time()
    rc, so, se = d.exec("A", cmd, timeout=timeout, check=False)
    elapsed = time.time() - t0
    print(f"[A] Finished {label} in {elapsed:.1f}s (rc={rc})")

    # Wait up to 8s for async batch writer to drain completely to MySQL
    d.exec("A", f"curl -sf -X POST {HTTP_BASE}/bench-p1/bench/fault/flushNow >/dev/null || true; curl -sf -X POST {HTTP_BASE}/bench-p2/bench/fault/flushNow >/dev/null || true", timeout=20, check=False)
    time.sleep(2)

    # Stop monitors
    d.exec("A", "kill $(cat /tmp/mon_a.pid) 2>/dev/null || true", timeout=10, check=False)
    d.exec("B", "kill $(cat /tmp/mon_b.pid) 2>/dev/null || true", timeout=10, check=False)

    # Collect post-run metrics: platform fault metrics (batch stats), MySQL persistence & seqNo continuity, Kafka lag
    _, m1_raw, _ = d.exec("A", f"curl -sf {HTTP_BASE}/bench-p1/bench/fault/metrics", timeout=15, check=False)
    _, m2_raw, _ = d.exec("A", f"curl -sf {HTTP_BASE}/bench-p2/bench/fault/metrics", timeout=15, check=False)
    _, post_sql, _ = d.exec(
        "B",
        'set -a; . /opt/boxim/.env; set +a; sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" -N im_platform -e "'
        'SELECT COUNT(*) FROM im_group_message; '
        'SELECT COALESCE(SUM(cnt),0), COALESCE(SUM(max_seq - min_seq + 1 - cnt),0) FROM '
        '(SELECT group_id, COUNT(*) cnt, MIN(seq_no) min_seq, MAX(seq_no) max_seq FROM im_group_message GROUP BY group_id) t;"',
        timeout=30,
        check=False,
    )
    _, kafka_lag, _ = d.exec(
        "B",
        "sudo docker exec boxim-kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server 127.0.0.1:9092 --all-groups --describe 2>/dev/null | head -n 40",
        timeout=30,
        check=False,
    )

    # Download boxbench result and both monitors
    local_res = RAW_DIR / f"{label}.jsonl"
    local_mon_a = RAW_DIR / f"mon_a_{label}.jsonl"
    local_mon_b = RAW_DIR / f"mon_b_{label}.jsonl"
    try:
        d.get("A", out_remote, local_res)
        d.get("A", mon_a_remote, local_mon_a)
        d.get("B", mon_b_remote, local_mon_b)
    except Exception as e:
        print(f"WARN downloading results for {label}: {e}")

    # Parse and save enriched summary
    parsed_res = {}
    if local_res.exists() and local_res.read_text(encoding="utf-8").strip():
        parsed_res = json.loads(local_res.read_text(encoding="utf-8").strip().splitlines()[-1])

    sql_lines = [ln.strip() for ln in post_sql.strip().splitlines() if ln.strip()]
    post_rows = int(sql_lines[0]) if sql_lines else pre_rows
    seq_gaps = 0
    if len(sql_lines) >= 2:
        parts = sql_lines[1].split()
        if len(parts) >= 2:
            seq_gaps = int(parts[1])

    p1m = json.loads(m1_raw).get("data", {}) if m1_raw.strip().startswith("{") else {}
    p2m = json.loads(m2_raw).get("data", {}) if m2_raw.strip().startswith("{") else {}
    total_flushes = int(p1m.get("groupBatchFlushes", 0)) + int(p2m.get("groupBatchFlushes", 0))
    total_batched_msgs = int(p1m.get("groupBatchMessages", 0)) + int(p2m.get("groupBatchMessages", 0))
    avg_batch = round(total_batched_msgs / total_flushes, 2) if total_flushes > 0 else 0

    sent_total_incl_warmup = int(parsed_res.get("send_ok", 0)) + int(parsed_res.get("warmup_send_ok", 0))
    persisted_delta = post_rows - pre_rows
    persist_rate = round(persisted_delta / sent_total_incl_warmup, 6) if sent_total_incl_warmup > 0 else 1.0

    # Compute Server B & A monitor summary
    def summarize_mon(path: Path):
        if not path.exists():
            return {}
        rows = [json.loads(ln) for ln in path.read_text(encoding="utf-8").splitlines() if ln.strip()]
        if not rows:
            return {}
        cpus = [r.get("cpu_pct", 0) for r in rows]
        cpus_s = sorted(cpus)
        out = {
            "samples": len(rows),
            "cpu_avg": round(sum(cpus) / len(cpus), 2),
            "cpu_p95": round(cpus_s[int(0.95 * (len(cpus_s) - 1))], 2),
            "cpu_max": round(max(cpus), 2),
            "cpu_steal_avg": round(sum(r.get("cpu_steal_pct", 0) for r in rows) / len(rows), 2),
            "load1_max": round(max(r.get("load1", 0) for r in rows), 2),
            "mem_used_mb_max": max(r.get("mem_used_mb", 0) for r in rows),
            "net_tx_mb_s_max": round(max(r.get("tx_mb_s", 0) for r in rows), 2),
            "net_rx_mb_s_max": round(max(r.get("rx_mb_s", 0) for r in rows), 2),
            "tcp_retrans_pct_max": round(max(r.get("tcp_retrans_pct", 0) for r in rows), 4),
            "open_fds_max": max(r.get("open_fds", 0) for r in rows),
            "ctxt_s_avg": round(sum(r.get("ctxt_s", 0) for r in rows) / len(rows), 1),
        }
        if any("jvms" in r for r in rows):
            rq = [r["redis_qps"] for r in rows if "redis_qps" in r]
            mq = [r["mysql_qps"] for r in rows if "mysql_qps" in r]
            pg = [r["pending_group"] for r in rows if "pending_group" in r]
            pp = [r["pending_private"] for r in rows if "pending_private" in r]
            out["redis_qps_max"] = max(rq) if rq else 0
            out["redis_qps_avg"] = round(sum(rq) / len(rq), 1) if rq else 0
            out["mysql_qps_max"] = max(mq) if mq else 0
            out["mysql_qps_avg"] = round(sum(mq) / len(mq), 1) if mq else 0
            out["pending_group_max"] = max(pg) if pg else 0
            out["pending_private_max"] = max(pp) if pp else 0
            out["jvms_end"] = rows[-1].get("jvms", {})
            for jname in ("platform1", "platform2", "server1", "server2"):
                jc = [r.get("jvms", {}).get(jname, {}).get("cpu_pct", 0) for r in rows if jname in r.get("jvms", {})]
                if jc:
                    out[f"{jname}_cpu_avg"] = round(sum(jc) / len(jc), 1)
                    out[f"{jname}_cpu_max"] = round(max(jc), 1)
        return out

    enriched = {
        "label": label,
        "cmd": cmd,
        "boxbench": parsed_res,
        "batch_stats": {
            "flushes": total_flushes,
            "batched_msgs": total_batched_msgs,
            "avg_batch_size": avg_batch,
            "p1": p1m,
            "p2": p2m,
        },
        "persistence": {
            "pre_rows": pre_rows,
            "post_rows": post_rows,
            "persisted_delta": persisted_delta,
            "sent_incl_warmup": sent_total_incl_warmup,
            "persistence_completeness_rate": persist_rate,
            "seq_gaps_total": seq_gaps,
        },
        "kafka_lag_snapshot": kafka_lag.strip(),
        "monitor_a": summarize_mon(local_mon_a),
        "monitor_b": summarize_mon(local_mon_b),
    }
    (RAW_DIR / f"{label}_summary.json").write_text(json.dumps(enriched, indent=2, ensure_ascii=False), encoding="utf-8")
    print(
        f"  => {label}: send_qps={parsed_res.get('send_qps', 0):.1f}/s | "
        f"push_rate={parsed_res.get('push_rate', 0):.1f}/s | "
        f"http_p99={parsed_res.get('http_latency', {}).get('p99_ms', 0):.2f}ms | "
        f"e2e_p99={parsed_res.get('e2e_latency', {}).get('p99_ms', 0):.2f}ms | "
        f"deliver_comp={parsed_res.get('delivery_completeness', 0)*100:.2f}% | "
        f"persist={persist_rate*100:.2f}% | avg_batch={avg_batch} | "
        f"B_cpu_avg={enriched['monitor_b'].get('cpu_avg', 0)}%"
    )
    return enriched


def main():
    d = DualSSH()
    all_summaries = []
    try:
        # ---------- P0.1: Optimization Ablation A / B / C / D / E on 100-member hot group ----------
        # Group A: Legacy group RedisLock + sync DB + no broadcast frame reuse + fresh ObjectMapper + hot log ON (3 repeats)
        configure_server_b(d, {
            "RATE_LIMIT": "false",
            "GROUP_LEGACY_LOCK": "true",
            "BROADCAST_FRAME_REUSE": "false",
            "WS_FRESH_MAPPER": "true",
            "HOT_LOG_ENABLED": "true",
        }, reset_state=True)
        for rep in (1, 2, 3):
            all_summaries.append(run_group_case(
                d, f"ablation_A_legacy_lock_r{rep}",
                "-gsize 100 -max-groups 1 -senders 50 -msgsize 128 -warmup 10s -duration 30s -drain 20s"
            ))

        # Group B: Lock-free Lua + async batch write (frame reuse OFF, fresh mapper ON, hot log ON)
        configure_server_b(d, {
            "RATE_LIMIT": "false",
            "GROUP_LEGACY_LOCK": "false",
            "BROADCAST_FRAME_REUSE": "false",
            "WS_FRESH_MAPPER": "true",
            "HOT_LOG_ENABLED": "true",
        }, reset_state=True)
        all_summaries.append(run_group_case(
            d, "ablation_B_lua_batch",
            "-gsize 100 -max-groups 1 -senders 50 -msgsize 128 -warmup 10s -duration 30s -drain 20s"
        ))

        # Group C: B + JSON serialization & WS broadcast frame reuse (hot log still ON)
        configure_server_b(d, {
            "RATE_LIMIT": "false",
            "GROUP_LEGACY_LOCK": "false",
            "BROADCAST_FRAME_REUSE": "true",
            "WS_FRESH_MAPPER": "false",
            "HOT_LOG_ENABLED": "true",
        }, reset_state=True)
        all_summaries.append(run_group_case(
            d, "ablation_C_frame_reuse",
            "-gsize 100 -max-groups 1 -senders 50 -msgsize 128 -warmup 10s -duration 30s -drain 20s"
        ))

        # Group D / E: Full optimized version (hot log OFF + frame reuse ON + lock-free Lua + batch)
        # Note: D and E share the final full codebase optimization; we also run 3 repeats + 30s/120s sustained!
        configure_server_b(d, {
            "RATE_LIMIT": "false",
            "GROUP_LEGACY_LOCK": "false",
            "BROADCAST_FRAME_REUSE": "true",
            "WS_FRESH_MAPPER": "false",
            "HOT_LOG_ENABLED": "false",
        }, reset_state=True)
        for rep in (1, 2, 3):
            all_summaries.append(run_group_case(
                d, f"ablation_E_full_opt_r{rep}",
                "-gsize 100 -max-groups 1 -senders 50 -msgsize 128 -warmup 10s -duration 30s -drain 20s"
            ))
        # Formal 30s warmup + 120s sustained on 100-member hot group
        all_summaries.append(run_group_case(
            d, "g100_hot_120s_sustained",
            "-gsize 100 -max-groups 1 -senders 50 -msgsize 128 -warmup 30s -duration 120s -drain 25s",
            timeout=300,
        ))
        # Multi-group 10x100 concurrent
        all_summaries.append(run_group_case(
            d, "g100_multi10_s10each",
            "-gsize 100 -max-groups 10 -senders 10 -msgsize 128 -warmup 10s -duration 30s -drain 25s"
        ))

        # ---------- P0.2: 500-member & 1000-member & 5000-member Scale Matrix (Full Optimized E) ----------
        # Reset clean DB/Redis before 500/1000/5000 scale runs
        configure_server_b(d, {
            "RATE_LIMIT": "false",
            "GROUP_LEGACY_LOCK": "false",
            "BROADCAST_FRAME_REUSE": "true",
            "WS_FRESH_MAPPER": "false",
            "HOT_LOG_ENABLED": "false",
        }, reset_state=True)

        # 500-member hot group & multi-group
        all_summaries.append(run_group_case(
            d, "g500_hot_s50",
            "-gsize 500 -max-groups 1 -senders 50 -msgsize 128 -warmup 10s -duration 30s -drain 25s"
        ))
        all_summaries.append(run_group_case(
            d, "g500_multi2_s50",
            "-gsize 500 -max-groups 2 -senders 50 -msgsize 128 -warmup 10s -duration 30s -drain 25s"
        ))

        # 1000-member hot group: 3 repeats (30s) + 1 formal 30s warmup / 120s sustained!
        for rep in (1, 2, 3):
            all_summaries.append(run_group_case(
                d, f"g1000_hot_s50_r{rep}",
                "-gsize 1000 -max-groups 1 -senders 50 -msgsize 128 -warmup 10s -duration 30s -drain 30s"
            ))
        all_summaries.append(run_group_case(
            d, "g1000_hot_120s_sustained",
            "-gsize 1000 -max-groups 1 -senders 50 -msgsize 128 -warmup 30s -duration 120s -drain 30s",
            timeout=320,
        ))
        # 1000-member multi-group (3x1000), partial online (50%), burst vs sustained
        all_summaries.append(run_group_case(
            d, "g1000_multi3_s20",
            "-gsize 1000 -max-groups 3 -senders 20 -msgsize 128 -warmup 10s -duration 30s -drain 30s"
        ))
        all_summaries.append(run_group_case(
            d, "g1000_partial50_online",
            "-gsize 1000 -max-groups 1 -senders 50 -online-ratio 0.5 -msgsize 128 -warmup 10s -duration 30s -drain 25s"
        ))
        all_summaries.append(run_group_case(
            d, "g1000_burst_spike",
            "-gsize 1000 -max-groups 1 -senders 50 -msgsize 128 -warmup 5s -duration 30s -burst-every 6s -drain 25s"
        ))

        # P1: Sender concurrency sweep (10, 100, 200; 50 already done above)
        for s_cnt in (10, 100, 200):
            all_summaries.append(run_group_case(
                d, f"g1000_senders_{s_cnt}",
                f"-gsize 1000 -max-groups 1 -senders {s_cnt} -msgsize 128 -warmup 5s -duration 25s -drain 30s"
            ))

        # P1: Message size sweep (512B, 1024B; 128B already done above)
        for msz in (512, 1024):
            all_summaries.append(run_group_case(
                d, f"g1000_msgsize_{msz}B",
                f"-gsize 1000 -max-groups 1 -senders 50 -msgsize {msz} -warmup 5s -duration 25s -drain 30s"
            ))

        # P0: 5000-member super group (single hot group, 50 senders, 128B)
        all_summaries.append(run_group_case(
            d, "g5000_hot_s50",
            "-gsize 5000 -max-groups 1 -senders 50 -msgsize 128 -rate 2500 -warmup 10s -duration 30s -drain 35s",
            timeout=300,
        ))

        # Also compare Legacy Lock A on 1000-member group so we have BOTH 100 & 1000 group optimization gains!
        configure_server_b(d, {
            "RATE_LIMIT": "false",
            "GROUP_LEGACY_LOCK": "true",
            "BROADCAST_FRAME_REUSE": "false",
            "WS_FRESH_MAPPER": "true",
            "HOT_LOG_ENABLED": "true",
        }, reset_state=True)
        all_summaries.append(run_group_case(
            d, "g1000_ablation_A_legacy_lock",
            "-gsize 1000 -max-groups 1 -senders 50 -msgsize 128 -warmup 10s -duration 30s -drain 30s"
        ))

        # Rate-limit ON (production default: 30 msg / 10s per user) on 1000-member group
        configure_server_b(d, {
            "RATE_LIMIT": "true",
            "GROUP_LEGACY_LOCK": "false",
            "BROADCAST_FRAME_REUSE": "true",
            "WS_FRESH_MAPPER": "false",
            "HOT_LOG_ENABLED": "false",
        }, reset_state=True)
        all_summaries.append(run_group_case(
            d, "g1000_rate_limit_ON",
            "-gsize 1000 -max-groups 1 -senders 50 -msgsize 128 -warmup 5s -duration 25s -drain 20s"
        ))

        (RAW_DIR / "topic1_all_summaries.json").write_text(json.dumps(all_summaries, indent=2, ensure_ascii=False), encoding="utf-8")
        print(f"\nTOPIC 1 COMPLETE! {len(all_summaries)} runs saved to {RAW_DIR}")
    finally:
        d.close()


if __name__ == "__main__":
    main()
