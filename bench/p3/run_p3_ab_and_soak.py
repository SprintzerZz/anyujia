#!/usr/bin/env python3
"""
P3 Phase B & Phase C Benchmark Orchestrator:
  Phase B1: Fixed-rate ramp on G0 (P2 baseline, 4p/4c/4pub, P3 switches OFF) at 150 / 200 / 250 / 300 QPS on 3x1000
  Phase B2: Single-variable A/B ablation on 3x1000 at fixed high rate (300 QPS) + unthrottled burst comparison:
            G0 (ALL, no batch, no coalesce, no bp, no fanout)
            G1 (+P3-05 FAILURE_ONLY)
            G2 (+P3-06 EventLoop Batch)
            G3 (+P3-07 Flush Coalesce)
            G4 (+P3-08 Netty Backpressure & Overload SM)
            G5 (+P3-09 Fanout Dynamic Limiter under overload QPS=450 & unthrottled)
  Phase B3: Multi-group regression (10x100, 2x500, 1x1000) comparing G4 vs G0
  Phase C1: Slow-client 1% & 5% isolation + SYNC_HINT (cmd=8) tail recovery (run_p3_slow_client.mjs)
  Phase C2: 10-minute sustained soak test on 3x1000 at steady passing rate (sampling every 5s)
"""
import json
import os
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "bench" / "scripts"))
import ssh_helper  # noqa: E402

B_PRIV = os.environ.get("BENCH_SERVER_B_PRIVATE_IP", "172.27.0.10")
OUT_AB = ROOT / "bench/raw-results/p3/ab"
OUT_C = ROOT / "bench/raw-results/p3/phase_c"
OUT_AB.mkdir(parents=True, exist_ok=True)
OUT_C.mkdir(parents=True, exist_ok=True)


class ResilientSSH:
    def __init__(self, alias: str):
        self.alias = alias
        self.client = None
        self._connect()

    def _connect(self):
        if self.client:
            try:
                self.client.close()
            except Exception:
                pass
        self.client = ssh_helper.open_ssh(self.alias, timeout=30)
        tr = self.client.get_transport()
        if tr:
            tr.set_keepalive(15)

    def ensure(self):
        tr = self.client.get_transport() if self.client else None
        if tr is None or not tr.is_active():
            self._connect()
        return self.client

    def open_sftp(self):
        return self.ensure().open_sftp()

    def close(self):
        if self.client:
            try:
                self.client.close()
            except Exception:
                pass
            self.client = None


def ssh_exec(ssh, cmd: str, timeout: int = 900, check: bool = True):
    last_err = None
    for attempt in range(2):
        try:
            c = ssh.ensure() if isinstance(ssh, ResilientSSH) else ssh
            _, stdout, stderr = c.exec_command(cmd, timeout=timeout)
            out = stdout.read().decode("utf-8", errors="replace")
            err = stderr.read().decode("utf-8", errors="replace")
            rc = stdout.channel.recv_exit_status()
            if rc == -1 and attempt == 0 and isinstance(ssh, ResilientSSH):
                ssh._connect()
                continue
            if check and rc != 0:
                raise RuntimeError(f"rc={rc} cmd={cmd[:140]}\nOUT:{out[-700:]}\nERR:{err[-700:]}")
            return rc, out, err
        except (EOFError, OSError) as e:
            last_err = e
            if attempt == 0 and isinstance(ssh, ResilientSSH):
                ssh._connect()
                continue
            raise
    raise last_err


def parse_monitor_jsonl(path: Path):
    rows = []
    if not path.exists():
        return {}
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if line:
            try:
                rows.append(json.loads(line))
            except Exception:
                pass
    if not rows:
        return {}
    cpus = sorted(r.get("cpu_pct", 0.0) for r in rows)
    def pct(arr, p):
        return arr[min(len(arr) - 1, int(len(arr) * p))]
    res = {
        "samples": len(rows),
        "cpu_avg": round(sum(cpus) / len(cpus), 2),
        "cpu_p95": round(pct(cpus, 0.95), 2),
        "cpu_max": round(cpus[-1], 2),
        "mem_used_mb_max": round(max(r.get("mem_used_mb", 0.0) for r in rows), 1),
        "net_tx_mb_s_max": round(max(r.get("tx_mb_s", 0.0) for r in rows), 2),
        "net_rx_mb_s_max": round(max(r.get("rx_mb_s", 0.0) for r in rows), 2),
        "tcp_retrans_pct_max": round(max(r.get("tcp_retrans_pct", 0.0) for r in rows), 4),
    }
    if any("redis_qps" in r for r in rows):
        rq = [r.get("redis_qps", 0) for r in rows if "redis_qps" in r]
        mq = [r.get("mysql_qps", 0) for r in rows if "mysql_qps" in r]
        res["redis_qps_avg"] = round(sum(rq) / max(1, len(rq)), 1)
        res["mysql_qps_avg"] = round(sum(mq) / max(1, len(mq)), 1)
        res["pending_group_max"] = max((r.get("pending_group", 0) for r in rows), default=0)
        for j in ("platform1", "platform2", "server1", "server2"):
            jc = [r.get("jvms", {}).get(j, {}).get("cpu_pct", 0.0) for r in rows if j in r.get("jvms", {})]
            if jc:
                res[f"{j}_cpu_avg"] = round(sum(jc) / len(jc), 1)
                res[f"{j}_cpu_max"] = round(max(jc), 1)
            jrows = [r["jvms"][j] for r in rows if j in r.get("jvms", {})]
            if jrows:
                res[f"{j}_rss_mb_max"] = round(max(x.get("rss_mb", 0.0) for x in jrows), 1)
                ygcs = [x["ygc"] for x in jrows if "ygc" in x]
                ygcts = [x["ygct_s"] for x in jrows if "ygct_s" in x]
                fgcs = [x["fgc"] for x in jrows if "fgc" in x]
                if len(ygcs) >= 2:
                    res[f"{j}_ygc_delta"] = ygcs[-1] - ygcs[0]
                if len(ygcts) >= 2:
                    res[f"{j}_ygct_delta_s"] = round(ygcts[-1] - ygcts[0], 3)
                if len(fgcs) >= 2:
                    res[f"{j}_fgc_delta"] = fgcs[-1] - fgcs[0]
    return res


def parse_counter(text: str, name: str, label_substr: str = "") -> float:
    s = 0.0
    for ln in text.splitlines():
        if not ln or ln.startswith("#") or not ln.startswith(name):
            continue
        idx = ln.rfind(" ")
        if idx <= 0:
            continue
        head = ln[:idx]
        if head != name and not head.startswith(name + "{"):
            continue
        if label_substr and label_substr not in head:
            continue
        try:
            s += float(ln[idx + 1:])
        except ValueError:
            pass
    return s


def parse_timer_avg_ms(text: str, base_name: str, label_substr: str = "") -> float:
    s_sum = parse_counter(text, base_name + "_seconds_sum", label_substr)
    s_cnt = parse_counter(text, base_name + "_seconds_count", label_substr)
    if s_cnt <= 0:
        return 0.0
    return round((s_sum / s_cnt) * 1000.0, 3)


def scrape_all_prom(ssh_b):
    def safe_curl(port: int, path: str) -> str:
        try:
            _, out, _ = ssh_exec(ssh_b, f"curl -sf --max-time 8 http://127.0.0.1:{port}{path}", timeout=20, check=False)
            return out
        except Exception:
            return ""
    s1 = safe_curl(18880, "/metrics")
    s2 = safe_curl(18881, "/metrics")
    p1 = safe_curl(18889, "/actuator/prometheus")
    p2 = safe_curl(18899, "/actuator/prometheus")
    return {"server": s1 + "\n" + s2, "platform": p1 + "\n" + p2}


def extract_prom_delta(before: dict, after: dict) -> dict:
    sb, sa = before["server"], after["server"]
    pb, pa = before["platform"], after["platform"]

    def sd(n, lbl=""):
        return round(parse_counter(sa, n, lbl) - parse_counter(sb, n, lbl), 2)

    def pd(n, lbl=""):
        return round(parse_counter(pa, n, lbl) - parse_counter(pb, n, lbl), 2)

    stages = {}
    for st in ("validate_auth", "idempotency", "rate_limit", "redis_enqueue", "kafka_publish", "total"):
        lbl = f'stage="{st}"'
        d_sum = parse_counter(pa, "im_group_send_stage_duration_seconds_sum", lbl) - parse_counter(pb, "im_group_send_stage_duration_seconds_sum", lbl)
        d_cnt = parse_counter(pa, "im_group_send_stage_duration_seconds_count", lbl) - parse_counter(pb, "im_group_send_stage_duration_seconds_count", lbl)
        stages[st] = round((d_sum / d_cnt) * 1000.0, 3) if d_cnt > 0 else 0.0

    el_sum = parse_counter(sa, "im_server_push_eventloop_queue_wait_seconds_sum") - parse_counter(sb, "im_server_push_eventloop_queue_wait_seconds_sum")
    el_cnt = parse_counter(sa, "im_server_push_eventloop_queue_wait_seconds_count") - parse_counter(sb, "im_server_push_eventloop_queue_wait_seconds_count")
    wr_sum = parse_counter(sa, "im_server_push_write_duration_seconds_sum") - parse_counter(sb, "im_server_push_write_duration_seconds_sum")
    wr_cnt = parse_counter(sa, "im_server_push_write_duration_seconds_count") - parse_counter(sb, "im_server_push_write_duration_seconds_count")

    return {
        "push_success": sd("im_server_push_results_total", 'outcome="success"'),
        "push_not_find_channel": sd("im_server_push_results_total", 'outcome="not_find_channel"'),
        "push_write_failed": sd("im_server_push_results_total", 'outcome="write_failed"'),
        "kafka_result_published": sd("im_kafka_publish_total", 'topic="im.result.group'),
        "flush_max_frames": sd("im_server_push_flush_coalesced_total", 'reason="max_frames"'),
        "flush_timer": sd("im_server_push_flush_coalesced_total", 'reason="timer"'),
        "flush_high_watermark": sd("im_server_push_flush_coalesced_total", 'reason="high_watermark"'),
        "push_queue_rejected": sd("im_server_push_queue_rejected_total"),
        "backpressure_degraded": sd("im_server_backpressure_degraded_total"),
        "backpressure_closed": sd("im_server_backpressure_closed_total"),
        "backpressure_sync_hints": sd("im_server_backpressure_sync_hints_total"),
        "eventloop_queue_wait_avg_ms": round((el_sum / el_cnt) * 1000.0, 3) if el_cnt > 0 else 0.0,
        "push_write_duration_avg_ms": round((wr_sum / wr_cnt) * 1000.0, 3) if wr_cnt > 0 else 0.0,
        "fanout_rejected_total": pd("im_rate_limit_fanout_rejected_total"),
        "fanout_rejected_group": pd("im_rate_limit_fanout_rejected_total", 'dimension="group"'),
        "fanout_rejected_node": pd("im_rate_limit_fanout_rejected_total", 'dimension="node"'),
        "fanout_rejected_global": pd("im_rate_limit_fanout_rejected_total", 'dimension="global"'),
        "platform_send_stage_avg_ms": stages,
        "overload_state_end": parse_counter(sa, "im_server_overload_state"),
        "overload_budget_factor_end": parse_counter(sa, "im_server_overload_budget_factor"),
    }


CONFIGS = {
    "G0_baseline": {
        "desc": "P2 Baseline (4p/4c/4pub, ALL results, legacy direct write, no coalesce, no bp, no fanout)",
        "env": (
            "KAFKA_NODE_PARTITIONS=4 KAFKA_NODE_CONSUMER_CONCURRENCY=4 KAFKA_SHARED_CONSUMER_CONCURRENCY=2 KAFKA_PUBLISHER_THREADS=4 "
            "RATE_LIMIT=false FAULT_ENABLED=false "
            "IM_PUSH_RESULT_MODE=ALL IM_PUSH_EVENT_LOOP_BATCH_ENABLED=false IM_PUSH_FLUSH_COALESCE_ENABLED=false "
            "IM_PUSH_BACKPRESSURE_ENABLED=false IM_FANOUT_RATE_LIMIT_ENABLED=false"
        ),
    },
    "G1_result_mode": {
        "desc": "+P3-05 FAILURE_ONLY (skip SUCCESS Kafka results)",
        "env": (
            "KAFKA_NODE_PARTITIONS=4 KAFKA_NODE_CONSUMER_CONCURRENCY=4 KAFKA_SHARED_CONSUMER_CONCURRENCY=2 KAFKA_PUBLISHER_THREADS=4 "
            "RATE_LIMIT=false FAULT_ENABLED=false "
            "IM_PUSH_RESULT_MODE=FAILURE_ONLY IM_PUSH_EVENT_LOOP_BATCH_ENABLED=false IM_PUSH_FLUSH_COALESCE_ENABLED=false "
            "IM_PUSH_BACKPRESSURE_ENABLED=false IM_FANOUT_RATE_LIMIT_ENABLED=false"
        ),
    },
    "G2_eventloop_batch": {
        "desc": "+P3-06 EventLoop Grouped Chunked Batch Write (chunk=64)",
        "env": (
            "KAFKA_NODE_PARTITIONS=4 KAFKA_NODE_CONSUMER_CONCURRENCY=4 KAFKA_SHARED_CONSUMER_CONCURRENCY=2 KAFKA_PUBLISHER_THREADS=4 "
            "RATE_LIMIT=false FAULT_ENABLED=false "
            "IM_PUSH_RESULT_MODE=FAILURE_ONLY IM_PUSH_EVENT_LOOP_BATCH_ENABLED=true IM_PUSH_EVENT_LOOP_CHUNK_SIZE=64 "
            "IM_PUSH_FLUSH_COALESCE_ENABLED=false IM_PUSH_BACKPRESSURE_ENABLED=false IM_FANOUT_RATE_LIMIT_ENABLED=false"
        ),
    },
    "G3_flush_coalesce": {
        "desc": "+P3-07 Flush Coalescing (16 frames / 1ms timer)",
        "env": (
            "KAFKA_NODE_PARTITIONS=4 KAFKA_NODE_CONSUMER_CONCURRENCY=4 KAFKA_SHARED_CONSUMER_CONCURRENCY=2 KAFKA_PUBLISHER_THREADS=4 "
            "RATE_LIMIT=false FAULT_ENABLED=false "
            "IM_PUSH_RESULT_MODE=FAILURE_ONLY IM_PUSH_EVENT_LOOP_BATCH_ENABLED=true IM_PUSH_EVENT_LOOP_CHUNK_SIZE=64 "
            "IM_PUSH_FLUSH_COALESCE_ENABLED=true IM_PUSH_FLUSH_COALESCE_MAX_FRAMES=16 IM_PUSH_FLUSH_COALESCE_DELAY_MS=1 "
            "IM_PUSH_BACKPRESSURE_ENABLED=false IM_FANOUT_RATE_LIMIT_ENABLED=false"
        ),
    },
    "G4_backpressure": {
        "desc": "+P3-08 Netty WriteWaterMark + SlowChannel Backpressure + Overload SM",
        "env": (
            "KAFKA_NODE_PARTITIONS=4 KAFKA_NODE_CONSUMER_CONCURRENCY=4 KAFKA_SHARED_CONSUMER_CONCURRENCY=2 KAFKA_PUBLISHER_THREADS=4 "
            "RATE_LIMIT=false FAULT_ENABLED=false "
            "IM_PUSH_RESULT_MODE=FAILURE_ONLY IM_PUSH_EVENT_LOOP_BATCH_ENABLED=true IM_PUSH_EVENT_LOOP_CHUNK_SIZE=64 "
            "IM_PUSH_FLUSH_COALESCE_ENABLED=true IM_PUSH_FLUSH_COALESCE_MAX_FRAMES=16 IM_PUSH_FLUSH_COALESCE_DELAY_MS=1 "
            "IM_PUSH_BACKPRESSURE_ENABLED=true IM_FANOUT_RATE_LIMIT_ENABLED=false"
        ),
    },
    "G5_fanout_limiter": {
        "desc": "+P3-09 Shared Fanout-Cost Dynamic Rate Limiter (Global=320k/s, Group=180k/s, Node=220k/s)",
        "env": (
            "KAFKA_NODE_PARTITIONS=4 KAFKA_NODE_CONSUMER_CONCURRENCY=4 KAFKA_SHARED_CONSUMER_CONCURRENCY=2 KAFKA_PUBLISHER_THREADS=4 "
            "RATE_LIMIT=false FAULT_ENABLED=false "
            "IM_PUSH_RESULT_MODE=FAILURE_ONLY IM_PUSH_EVENT_LOOP_BATCH_ENABLED=true IM_PUSH_EVENT_LOOP_CHUNK_SIZE=64 "
            "IM_PUSH_FLUSH_COALESCE_ENABLED=true IM_PUSH_FLUSH_COALESCE_MAX_FRAMES=16 IM_PUSH_FLUSH_COALESCE_DELAY_MS=1 "
            "IM_PUSH_BACKPRESSURE_ENABLED=true IM_FANOUT_RATE_LIMIT_ENABLED=true "
            "IM_FANOUT_GLOBAL_TOKENS_PER_SEC=320000 IM_FANOUT_GLOBAL_BURST_TOKENS=400000 "
            "IM_FANOUT_GROUP_TOKENS_PER_SEC=180000 IM_FANOUT_GROUP_BURST_TOKENS=240000 "
            "IM_FANOUT_NODE_TOKENS_PER_SEC=220000 IM_FANOUT_NODE_BURST_TOKENS=280000"
        ),
    },
}


def restart_cluster(ssh_b, cfg_key: str, extra_env: str = ""):
    cfg = CONFIGS[cfg_key]
    print(f"\n>>> Reconfiguring Server B [{cfg_key}]: {cfg['desc']}")
    ssh_exec(ssh_b, "bash /opt/boxim/manage_server_b.sh reset-kafka-topics", timeout=120)
    ssh_exec(
        ssh_b,
        'set -a; . /opt/boxim/.env; set +a; '
        'sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" im_platform -e '
        '"TRUNCATE im_private_message; TRUNCATE im_group_message; TRUNCATE im_message_deletion; TRUNCATE im_group_read_position;" 2>/dev/null; '
        'sudo docker exec boxim-redis redis-cli -a "$REDIS_PW" --no-auth-warning flushall >/dev/null',
        timeout=60,
    )
    ssh_exec(ssh_b, f"{cfg['env']} {extra_env} bash /opt/boxim/manage_server_b.sh start all", timeout=240)
    time.sleep(3)


def run_boxbench_case(ssh_a, ssh_b, label: str, cfg_key: str, case: dict, out_dir: Path = OUT_AB):
    summary_path = out_dir / f"{label}_summary.json"
    if summary_path.exists():
        print(f"  [SKIP] {label} already exists")
        return json.loads(summary_path.read_text(encoding="utf-8"))

    print(f"\n--- Running [{label}]: gsize={case['gsize']} groups={case['max_groups']} senders={case['senders']} qps={case['qps']} warmup={case['warmup']} dur={case['duration']} drain={case['drain']} ---")
    _, pre_out, _ = ssh_exec(
        ssh_b,
        'set -a; . /opt/boxim/.env; set +a; sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" -N im_platform -e "SELECT COUNT(*) FROM im_group_message;"',
        timeout=30,
    )
    pre_rows = int(pre_out.strip() or "0")
    prom_before = scrape_all_prom(ssh_b)

    mon_dur = max(180, case["warmup"] + case["duration"] + case["drain"] + 120)
    mon_interval = case.get("mon_interval", 1)
    mon_a_remote = f"/opt/boxbench/results/p3_mon_a_{label}.jsonl"
    mon_b_remote = f"/opt/boxim/logs/p3_mon_b_{label}.jsonl"
    out_remote = f"/opt/boxbench/results/p3_{label}.jsonl"

    ssh_exec(ssh_a, f"rm -f {mon_a_remote} {out_remote}; nohup python3 /opt/boxbench/scripts/monitor_server.py --role loadgen --duration {mon_dur} --interval {mon_interval} --out {mon_a_remote} >/dev/null 2>&1 & echo $! > /tmp/mon_a.pid", timeout=20)
    ssh_exec(ssh_b, f"rm -f {mon_b_remote}; set -a; . /opt/boxim/.env; set +a; nohup python3 /opt/boxim/monitor_server.py --role business --duration {mon_dur} --interval {mon_interval} --out {mon_b_remote} >/dev/null 2>&1 & echo $! > /tmp/mon_b.pid", timeout=20)

    ws_urls = ",".join([f"ws://{B_PRIV}:{p}/im" for p in (8878, 8871, 8872, 8873, 8874, 8888, 8881, 8882, 8883, 8884)])
    cmd_a = (
        f"/opt/boxbench/boxbench/boxbench -mode group "
        f"-http http://{B_PRIV}:8080 -ws '{ws_urls}' "
        f"-groups /opt/boxbench/groups.json -gsize {case['gsize']} -max-groups {case['max_groups']} "
        f"-senders {case['senders']} -online-ratio 1.0 -msgsize {case.get('msgsize', 128)} "
        f"-qps {case['qps']} -warmup {case['warmup']}s -duration {case['duration']}s -drain {case['drain']}s "
        f"-rate 2000 -hb 20s -out {out_remote} -label {label}"
    )
    run_timeout = max(300, case["warmup"] + case["duration"] + case["drain"] + 240)
    t0 = time.time()
    rc, out, err = ssh_exec(ssh_a, cmd_a, timeout=run_timeout, check=False)
    wall_s = round(time.time() - t0, 2)

    ssh_exec(ssh_a, "kill $(cat /tmp/mon_a.pid 2>/dev/null) 2>/dev/null || true", timeout=15, check=False)
    ssh_exec(ssh_b, "kill $(cat /tmp/mon_b.pid 2>/dev/null) 2>/dev/null || true", timeout=15, check=False)
    time.sleep(2.5)  # allow batch flush

    prom_after = scrape_all_prom(ssh_b)
    prom_delta = extract_prom_delta(prom_before, prom_after)

    _, post_out, _ = ssh_exec(
        ssh_b,
        'set -a; . /opt/boxim/.env; set +a; sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" -N im_platform -e "SELECT COUNT(*) FROM im_group_message;"',
        timeout=30,
    )
    post_rows = int(post_out.strip() or "0")

    sftp_a = ssh_a.open_sftp()
    local_bb = out_dir / f"{label}_boxbench.jsonl"
    local_mon_a = out_dir / f"{label}_mon_a.jsonl"
    try:
        sftp_a.get(out_remote, str(local_bb))
    except Exception:
        local_bb.write_text("", encoding="utf-8")
    try:
        sftp_a.get(mon_a_remote, str(local_mon_a))
    except Exception:
        pass
    sftp_a.close()

    sftp_b = ssh_b.open_sftp()
    local_mon_b = out_dir / f"{label}_mon_b.jsonl"
    try:
        sftp_b.get(mon_b_remote, str(local_mon_b))
    except Exception:
        pass
    sftp_b.close()

    bb_raw = {}
    if local_bb.exists() and local_bb.read_text(encoding="utf-8", errors="replace").strip():
        bb_raw = json.loads(local_bb.read_text(encoding="utf-8", errors="replace").strip().splitlines()[-1])
        # Sanitize private/public URLs from args if any
        bb_raw.pop("args", None)

    sent_total = bb_raw.get("send_ok", 0) + bb_raw.get("warmup_send_ok", 0)
    db_delta = post_rows - pre_rows
    pers_rate = round(db_delta / max(1, sent_total), 6) if sent_total > 0 else 1.0

    summary = {
        "label": label,
        "config_key": cfg_key,
        "config_desc": CONFIGS[cfg_key]["desc"],
        "case": case,
        "wall_seconds": wall_s,
        "boxbench_rc": rc,
        "boxbench": bb_raw,
        "persistence": {
            "sent_total_incl_warmup": sent_total,
            "db_rows_inserted": db_delta,
            "completeness_rate": pers_rate,
        },
        "prometheus_delta": prom_delta,
        "monitor_a": parse_monitor_jsonl(local_mon_a),
        "monitor_b": parse_monitor_jsonl(local_mon_b),
    }
    summary_path.write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")

    e2e = bb_raw.get("e2e_latency", {})
    print(
        f"  => [{label}] qps={bb_raw.get('send_qps',0):.1f} rej={bb_raw.get('send_reject_rate',0)*100:.1f}% "
        f"steady_recv={bb_raw.get('steady_delivery_rate',0):,.0f}/s push={bb_raw.get('push_rate',0):,.0f}/s "
        f"E2E p50={e2e.get('p50_ms',0):.1f}ms p99={e2e.get('p99_ms',0):.1f}ms ovf={e2e.get('overflow_count',0):.0f} "
        f"deliv={bb_raw.get('delivery_completeness',0)*100:.2f}% hb={bb_raw.get('hb_success_rate',0)*100:.2f}% "
        f"cpuB={summary['monitor_b'].get('cpu_avg',0):.1f}% cpuA={summary['monitor_a'].get('cpu_avg',0):.1f}% "
        f"s1={summary['monitor_b'].get('server1_cpu_avg',0):.0f}% p1={summary['monitor_b'].get('platform1_cpu_avg',0):.0f}%"
    )
    return summary


def run_slow_client_suite(ssh_a, ssh_b):
    print("\n================ Phase C1: Slow-Client 1% & 5% Isolation + SYNC_HINT Recovery ================")
    # Configure smaller write watermarks (8KB / 16KB) and faster slow thresholds (1s degrade, 5s close)
    # so 180x900B paused sockets deterministically hit both degrade->SYNC_HINT AND slow-close->reconnect recovery!
    restart_cluster(
        ssh_b,
        "G4_backpressure",
        extra_env=(
            "IM_PUSH_WRITE_BUFFER_LOW=8192 IM_PUSH_WRITE_BUFFER_HIGH=16384 "
            "IM_PUSH_SLOW_DEGRADE_AFTER_MS=800 IM_PUSH_SLOW_CLOSE_AFTER_MS=5000 "
            "IM_PUSH_MAX_CHANNEL_BUFFER_FRAMES=16 IM_PUSH_MAX_CHANNEL_BUFFER_BYTES=16384"
        ),
    )
    sftp_a = ssh_a.open_sftp()
    raw = (ROOT / "bench/p3/run_p3_slow_client.mjs").read_bytes().replace(b"\r\n", b"\n")
    with sftp_a.open("/opt/boxbench/scripts/run_p3_slow_client.mjs", "wb") as f:
        f.write(raw)
    sftp_a.close()

    results = {}
    for pct in (1, 5):
        prom_before = scrape_all_prom(ssh_b)
        _, out, _ = ssh_exec(
            ssh_a,
            f"B_PRIV={B_PRIV} SLOW_TOTAL_CLIENTS=100 SLOW_PCT={pct} SLOW_MSG_COUNT=200 SLOW_MSG_SIZE=900 "
            f"node /opt/boxbench/scripts/run_p3_slow_client.mjs",
            timeout=120,
        )
        prom_after = scrape_all_prom(ssh_b)
        parsed = json.loads(out.strip())
        parsed["prometheus_delta"] = extract_prom_delta(prom_before, prom_after)
        results[f"slow_{pct}pct"] = parsed
        print(f"  [slow_{pct}pct] healthy_comp={parsed['healthy_realtime_completeness']*100:.2f}% "
              f"healthy_p99={parsed['healthy_e2e_p99_ms']}ms "
              f"short_hints={parsed['slow_short_sync_hints_received']} "
              f"short_100pct={parsed['slow_short_recovered_100pct']}/{parsed['slow_short_clients']} "
              f"long_closed={parsed['slow_long_closed_by_server']}/{parsed['slow_long_clients']} "
              f"long_100pct={parsed['slow_long_recovered_100pct']}/{parsed['slow_long_clients']} "
              f"degraded_metric={parsed['prometheus_delta']['backpressure_degraded']} "
              f"closed_metric={parsed['prometheus_delta']['backpressure_closed']}")
    out_path = OUT_C / "p3_slow_client_summary.json"
    out_path.write_text(json.dumps(results, indent=2, ensure_ascii=False), encoding="utf-8")
    return results


def main():
    phase = sys.argv[1] if len(sys.argv) > 1 else "all"
    ssh_a = ResilientSSH("A")
    ssh_b = ResilientSSH("B")
    all_runs = []
    slow_res = {}
    try:
        unthrottled_case = {"gsize": 1000, "max_groups": 3, "senders": 60, "qps": 0, "warmup": 20, "duration": 90, "drain": 30}
        mg_cases = [
            ("multi10_g100", {"gsize": 100, "max_groups": 10, "senders": 10, "qps": 0, "warmup": 15, "duration": 60, "drain": 20}),
            ("multi2_g500", {"gsize": 500, "max_groups": 2, "senders": 30, "qps": 0, "warmup": 15, "duration": 60, "drain": 25}),
            ("single1_g1000", {"gsize": 1000, "max_groups": 1, "senders": 60, "qps": 0, "warmup": 15, "duration": 60, "drain": 25}),
        ]

        if phase in ("all", "b"):
            # -------- Phase B1: Baseline G0 fixed-rate ramp (find exact inflection point) --------
            print("\n================ Phase B1: G0 Baseline Fixed-Rate Ramp (3x1000) ================")
            restart_cluster(ssh_b, "G0_baseline")
            for qps in (150, 200, 250, 300, 350, 380):
                case = {"gsize": 1000, "max_groups": 3, "senders": 60, "qps": qps, "warmup": 12, "duration": 60, "drain": 25}
                all_runs.append(run_boxbench_case(ssh_a, ssh_b, f"B1_G0_qps{qps}", "G0_baseline", case))

            # Baseline G0 unthrottled 90s (direct P2 comparison)
            restart_cluster(ssh_b, "G0_baseline")
            all_runs.append(run_boxbench_case(ssh_a, ssh_b, "B2_G0_unthrottled", "G0_baseline", unthrottled_case))

            # Baseline G0 multi-group controls (clean restart so unthrottled backlog never pollutes controls)
            restart_cluster(ssh_b, "G0_baseline")
            for cname, cdef in mg_cases:
                all_runs.append(run_boxbench_case(ssh_a, ssh_b, f"B3_G0_{cname}", "G0_baseline", cdef))

            # -------- Phase B2: Single-Variable A/B Ablation on 3x1000 (fixed 380 QPS + unthrottled) --------
            print("\n================ Phase B2: Single-Variable A/B Ablation (3x1000 @ 380 QPS + unthrottled) ================")
            fixed_ab_case = {"gsize": 1000, "max_groups": 3, "senders": 60, "qps": 380, "warmup": 15, "duration": 75, "drain": 30}
            for cfg_key in ("G1_result_mode", "G2_eventloop_batch", "G3_flush_coalesce", "G4_backpressure"):
                restart_cluster(ssh_b, cfg_key)
                all_runs.append(run_boxbench_case(ssh_a, ssh_b, f"B2_{cfg_key}_qps380", cfg_key, fixed_ab_case))
                all_runs.append(run_boxbench_case(ssh_a, ssh_b, f"B2_{cfg_key}_unthrottled", cfg_key, unthrottled_case))

            # -------- Phase B3: Multi-Group Regression on G4 (clean state, all P3 push optimizations ON) --------
            print("\n================ Phase B3: Multi-Group Regression (G4_backpressure) ================")
            restart_cluster(ssh_b, "G4_backpressure")
            for cname, cdef in mg_cases:
                all_runs.append(run_boxbench_case(ssh_a, ssh_b, f"B3_G4_{cname}", "G4_backpressure", cdef))

            # -------- Phase B2-G5: Dynamic Fanout Limiter under Overload (qps=450 & unthrottled) --------
            print("\n================ Phase B2-G5: Dynamic Fanout-Cost Rate Limiter (Overload Protection) ================")
            restart_cluster(ssh_b, "G5_fanout_limiter")
            overload_case = {"gsize": 1000, "max_groups": 3, "senders": 60, "qps": 450, "warmup": 15, "duration": 90, "drain": 30}
            all_runs.append(run_boxbench_case(ssh_a, ssh_b, "B2_G5_fanout_qps450", "G5_fanout_limiter", overload_case))
            all_runs.append(run_boxbench_case(ssh_a, ssh_b, "B2_G5_fanout_unthrottled", "G5_fanout_limiter", unthrottled_case))

            (OUT_AB / "p3_phase_b_summaries.json").write_text(json.dumps({"runs": all_runs}, indent=2, ensure_ascii=False), encoding="utf-8")
            print("\n=== P3 PHASE B COMPLETE! ===")

        if phase in ("all", "c"):
            # -------- Phase C1: Slow-Client 1% & 5% Isolation + SYNC_HINT Recovery --------
            slow_res = run_slow_client_suite(ssh_a, ssh_b)

            # -------- Phase C2: 10-minute Continuous Stability Soak (3x1000 @ steady passing rate) --------
            soak_qps = int(os.environ.get("P3_SOAK_QPS", "280"))
            soak_dur = int(os.environ.get("P3_SOAK_SECONDS", "600"))
            print(f"\n================ Phase C2: {soak_dur}s Sustained Soak Test (3x1000 @ {soak_qps} QPS) ================")
            restart_cluster(ssh_b, "G4_backpressure")
            soak_case = {"gsize": 1000, "max_groups": 3, "senders": 60, "qps": soak_qps, "warmup": 30, "duration": soak_dur, "drain": 35, "mon_interval": 2}
            soak_res = run_boxbench_case(ssh_a, ssh_b, f"C2_G4_soak_{soak_dur}s_qps{soak_qps}", "G4_backpressure", soak_case, out_dir=OUT_C)

            (OUT_C / "p3_phase_c_summary.json").write_text(
                json.dumps({"slow_client_tests": slow_res, "soak_test": soak_res}, indent=2, ensure_ascii=False),
                encoding="utf-8",
            )
            print("\n=== P3 PHASE C COMPLETE! ===")
    finally:
        ssh_a.close()
        ssh_b.close()


if __name__ == "__main__":
    main()
