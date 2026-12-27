#!/usr/bin/env python3
"""
P2 Topic A: Kafka Multi-Partition & Parallel Consumption Benchmark
Compares P2-A (P=1, C=1, Pub=1 legacy single-partition) vs P2-B (2) vs P2-C (4, default P2) vs P2-D (8p/4c)
on multi-group concurrent fanout & single hot group control, plus DLQ multi-partition alignment test.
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
OUT_DIR = ROOT / "bench/raw-results/p2/kafka"
OUT_DIR.mkdir(parents=True, exist_ok=True)


def ssh_exec(ssh, cmd: str, timeout: int = 300, check: bool = True):
    _, stdout, stderr = ssh.exec_command(cmd, timeout=timeout)
    out = stdout.read().decode("utf-8", errors="replace")
    err = stderr.read().decode("utf-8", errors="replace")
    rc = stdout.channel.recv_exit_status()
    if check and rc != 0:
        raise RuntimeError(f"cmd failed rc={rc}: {cmd[:140]}\nOUT:{out[-600:]}\nERR:{err[-600:]}")
    return rc, out, err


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
    return res


def restart_with_kafka_config(ssh_b, partitions: int, concurrency: int, pub_threads: int):
    print(f"\n>>> Reconfiguring Server B Kafka: node_partitions={partitions}, concurrency={concurrency}, pub_threads={pub_threads}")
    env_str = (
        f"KAFKA_NODE_PARTITIONS={partitions} "
        f"KAFKA_NODE_CONSUMER_CONCURRENCY={concurrency} "
        f"KAFKA_SHARED_CONSUMER_CONCURRENCY=2 "
        f"KAFKA_PUBLISHER_THREADS={pub_threads} "
        f"RATE_LIMIT=false FAULT_ENABLED=true"
    )
    ssh_exec(ssh_b, "bash /opt/boxim/manage_server_b.sh reset-kafka-topics", timeout=120)
    ssh_exec(
        ssh_b,
        'set -a; . /opt/boxim/.env; set +a; '
        'sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" im_platform -e '
        '"TRUNCATE im_private_message; TRUNCATE im_group_message; TRUNCATE im_message_deletion; TRUNCATE im_group_read_position;" 2>/dev/null; '
        'sudo docker exec boxim-redis redis-cli -a "$REDIS_PW" --no-auth-warning flushall >/dev/null',
        timeout=60,
    )
    ssh_exec(ssh_b, f"{env_str} bash /opt/boxim/manage_server_b.sh start all", timeout=240)
    time.sleep(3)
    _, desc, _ = ssh_exec(
        ssh_b,
        "sudo docker exec boxim-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server 127.0.0.1:9092 --describe --topic 'im\\.message\\.group\\.(1|2)(\\.dlq)?'",
        timeout=60,
    )
    print(desc.strip())
    return desc.strip()


def run_one_group_case(ssh_a, ssh_b, cfg_name: str, case: dict, topic_desc: str):
    label = f"{cfg_name}_{case['name']}"
    summary_path = OUT_DIR / f"{label}_summary.json"
    if summary_path.exists():
        print(f"  [SKIP] {label} already exists")
        return json.loads(summary_path.read_text(encoding="utf-8"))

    print(f"\n--- Running [{label}]: gsize={case['gsize']} max_groups={case['max_groups']} senders={case['senders']} warmup={case['warmup']} dur={case['duration']} ---")
    # Pre-check DB row count
    _, pre_out, _ = ssh_exec(
        ssh_b,
        'set -a; . /opt/boxim/.env; set +a; sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" -N im_platform -e "SELECT COUNT(*) FROM im_group_message;"',
        timeout=30,
    )
    pre_rows = int(pre_out.strip() or "0")

    mon_a_remote = f"/opt/boxbench/results/p2_mon_a_{label}.jsonl"
    mon_b_remote = f"/opt/boxim/logs/p2_mon_b_{label}.jsonl"
    out_remote = f"/opt/boxbench/results/p2_{label}.jsonl"
    ssh_exec(ssh_a, f"rm -f {mon_a_remote} {out_remote}; nohup python3 /opt/boxbench/scripts/monitor_server.py --role loadgen --duration 600 --interval 1 --out {mon_a_remote} >/dev/null 2>&1 & echo $! > /tmp/mon_a.pid", timeout=20)
    ssh_exec(ssh_b, f"rm -f {mon_b_remote}; nohup python3 /opt/boxim/monitor_server.py --role business --duration 600 --interval 1 --out {mon_b_remote} >/dev/null 2>&1 & echo $! > /tmp/mon_b.pid", timeout=20)

    ws_urls = ",".join([
        f"ws://{B_PRIV}:8878/im", f"ws://{B_PRIV}:8888/im",
        f"ws://{B_PRIV}:8871/im", f"ws://{B_PRIV}:8881/im",
        f"ws://{B_PRIV}:8872/im", f"ws://{B_PRIV}:8882/im",
    ])
    cmd = (
        f"ulimit -n 1048576 || true; /opt/boxbench/boxbench/boxbench "
        f"-mode group -http http://{B_PRIV}:8080 -ws {ws_urls} "
        f"-groups /opt/boxbench/groups.json -label {label} -out {out_remote} "
        f"-gsize {case['gsize']} -max-groups {case['max_groups']} -senders {case['senders']} "
        f"-msgsize {case.get('msgsize', 128)} -warmup {case['warmup']} -duration {case['duration']} -drain {case.get('drain', '30s')}"
    )
    try:
        rc, out, err = ssh_exec(ssh_a, cmd, timeout=420, check=False)
        if rc != 0:
            print(f"  WARN boxbench rc={rc}: {err[-400:]}")
    finally:
        ssh_exec(ssh_a, "kill $(cat /tmp/mon_a.pid) 2>/dev/null || true", check=False)
        ssh_exec(ssh_b, "kill $(cat /tmp/mon_b.pid) 2>/dev/null || true", check=False)

    # Wait brief drain for MySQL batch flush
    time.sleep(2.0)
    _, post_out, _ = ssh_exec(
        ssh_b,
        'set -a; . /opt/boxim/.env; set +a; sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" -N im_platform -e "SELECT COUNT(*) FROM im_group_message;"',
        timeout=30,
    )
    post_rows = int(post_out.strip() or "0")

    _, lag_out, _ = ssh_exec(
        ssh_b,
        "for g in box-im.im.message.group.1 box-im.im.message.group.2; do "
        "sudo docker exec boxim-kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server 127.0.0.1:9092 --describe --group \"$g\" 2>/dev/null || true; done",
        timeout=30,
    )
    _, prom_s1, _ = ssh_exec(ssh_b, "curl -sf http://127.0.0.1:18880/metrics | grep -E 'im_kafka_(consumer_concurrency|consume_records_total|dlq_published_total)' || true", timeout=15)

    # Download raw files
    sftp_a = ssh_a.open_sftp()
    sftp_b = ssh_b.open_sftp()
    local_jsonl = OUT_DIR / f"{label}.jsonl"
    local_mon_a = OUT_DIR / f"mon_a_{label}.jsonl"
    local_mon_b = OUT_DIR / f"mon_b_{label}.jsonl"
    try:
        sftp_a.get(out_remote, str(local_jsonl))
        sftp_a.get(mon_a_remote, str(local_mon_a))
        sftp_b.get(mon_b_remote, str(local_mon_b))
    finally:
        sftp_a.close()
        sftp_b.close()

    bb_lines = [l for l in local_jsonl.read_text(encoding="utf-8").splitlines() if l.strip()]
    bb = json.loads(bb_lines[-1]) if bb_lines else {}
    sent_incl = int(bb.get("send_ok", 0)) + int(bb.get("warmup_send_ok", 0))
    persisted_delta = post_rows - pre_rows

    summary = {
        "label": label,
        "config": cfg_name,
        "case": case,
        "boxbench": bb,
        "persistence": {
            "pre_rows": pre_rows,
            "post_rows": post_rows,
            "persisted_delta": persisted_delta,
            "sent_incl_warmup": sent_incl,
            "completeness_rate": round(persisted_delta / sent_incl, 6) if sent_incl else 1.0,
        },
        "kafka_topic_describe": topic_desc,
        "kafka_group_describe": lag_out.strip(),
        "im_server1_kafka_metrics": prom_s1.strip(),
        "monitor_a": parse_monitor_jsonl(local_mon_a),
        "monitor_b": parse_monitor_jsonl(local_mon_b),
    }
    summary_path.write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
    e2e = bb.get("e2e_latency", {})
    http = bb.get("http_latency", {})
    print(
        f"  [RESULT] {label}: send_tps={bb.get('send_qps',0):.1f} push={bb.get('push_rate',0):,.0f}/s "
        f"http_p99={http.get('p99_ms',0):.1f}ms e2e_p50={e2e.get('p50_ms',0):.1f}ms e2e_p99={e2e.get('p99_ms',0):.1f}ms "
        f"deliv={bb.get('delivery_completeness',0)*100:.2f}% persist={summary['persistence']['completeness_rate']*100:.2f}% "
        f"cpuB={summary['monitor_b'].get('cpu_avg',0)}% cpuA={summary['monitor_a'].get('cpu_avg',0)}%"
    )
    return summary


def run_dlq_multipartition_test(ssh_b):
    """Inject 1 malformed poison payload into each of the 4 partitions (0..3) of im.message.group.1 and verify matching DLQ partitions."""
    print("\n--- Running DLQ Multi-Partition Alignment Test (4 partitions -> 4 matching DLQ partitions) ---")
    # Produce 4 poison messages with explicit keys that hit all 4 partitions via kafka-console-producer or python
    py_script = """
import subprocess, time
def produce_to_partition(part, msg):
    cmd = [
        "sudo", "docker", "exec", "-i", "boxim-kafka",
        "/opt/kafka/bin/kafka-console-producer.sh",
        "--bootstrap-server", "127.0.0.1:9092",
        "--topic", "im.message.group.1",
        "--property", "parse.key=true",
        "--property", "key.separator=|"
    ]
    # Use java/kcat? Actually kafka-console-producer doesn't take --partition; instead send 40 distinct keys to guarantee all 4 partitions get poison records!
"""
    # Cleanest & 100% deterministic: send 32 malformed records with distinct keys k0..k31 -> guarantees all 4 partitions receive poison records!
    cmd = """
set -e
BEFORE=$(sudo docker exec boxim-kafka /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server 127.0.0.1:9092 --topic im.message.group.1.dlq)
printf '%s\\n' $(for i in $(seq 0 31); do echo "poison-key-$i|{INVALID_JSON_$i"; done) | \
  sudo docker exec -i boxim-kafka /opt/kafka/bin/kafka-console-producer.sh \
    --bootstrap-server 127.0.0.1:9092 \
    --topic im.message.group.1 \
    --property parse.key=true \
    --property key.separator='|' >/dev/null
sleep 4
AFTER=$(sudo docker exec boxim-kafka /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server 127.0.0.1:9092 --topic im.message.group.1.dlq)
SRC=$(sudo docker exec boxim-kafka /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server 127.0.0.1:9092 --topic im.message.group.1)
PROM=$(curl -sf http://127.0.0.1:18880/metrics | grep -E 'im_kafka_(dlq_published_total|consume_errors_total)' || true)
echo "===BEFORE==="
echo "$BEFORE"
echo "===AFTER==="
echo "$AFTER"
echo "===SRC==="
echo "$SRC"
echo "===PROM==="
echo "$PROM"
"""
    _, out, _ = ssh_exec(ssh_b, cmd, timeout=60)
    print(out.strip())
    parts = {}
    section = None
    for line in out.splitlines():
        if line.startswith("==="):
            section = line.strip("=")
            parts[section] = []
        elif section and line.strip():
            parts[section].append(line.strip())

    def parse_offsets(lines):
        m = {}
        for l in lines:
            toks = l.split(":")
            if len(toks) == 3:
                m[int(toks[1])] = int(toks[2])
        return m

    before = parse_offsets(parts.get("BEFORE", []))
    after = parse_offsets(parts.get("AFTER", []))
    delta = {p: after.get(p, 0) - before.get(p, 0) for p in sorted(after.keys())}
    total_dlq = sum(delta.values())
    all_4_partitions_hit = len(delta) == 4 and all(v > 0 for v in delta.values()) and total_dlq == 32
    res = {
        "injected_poison_count": 32,
        "dlq_before": before,
        "dlq_after": after,
        "dlq_delta_by_partition": delta,
        "total_dlq_routed": total_dlq,
        "all_4_partitions_aligned": all_4_partitions_hit,
        "prometheus_dlq_metrics": parts.get("PROM", []),
    }
    (OUT_DIR / "dlq_multipartition_alignment.json").write_text(json.dumps(res, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"  [DLQ RESULT] total={total_dlq}/32 per_partition={delta} all_4_aligned={all_4_partitions_hit}")
    return res


def main():
    ssh_a = ssh_helper.open_ssh("A", timeout=30)
    ssh_b = ssh_helper.open_ssh("B", timeout=30)
    try:
        cases = [
            {"name": "multi10_g100_s100", "gsize": 100, "max_groups": 10, "senders": 100, "warmup": "15s", "duration": "45s", "drain": "25s"},
            {"name": "multi2_g500_s100", "gsize": 500, "max_groups": 2, "senders": 100, "warmup": "15s", "duration": "45s", "drain": "30s"},
            {"name": "multi3_g1000_s60", "gsize": 1000, "max_groups": 3, "senders": 60, "warmup": "15s", "duration": "60s", "drain": "35s"},
            {"name": "hot1_g1000_s50", "gsize": 1000, "max_groups": 1, "senders": 50, "warmup": "15s", "duration": "45s", "drain": "25s"},
        ]
        configs = [
            ("P2_A_1p_1c_1pub", 1, 1, 1),
            ("P2_B_2p_2c_2pub", 2, 2, 2),
            ("P2_C_4p_4c_4pub", 4, 4, 4),
            ("P2_D_8p_4c_4pub", 8, 4, 4),
        ]
        all_results = []
        for cfg_name, parts, conc, pub in configs:
            desc = restart_with_kafka_config(ssh_b, parts, conc, pub)
            for c in cases:
                all_results.append(run_one_group_case(ssh_a, ssh_b, cfg_name, c, desc))

        # Restore default P2-C (4p/4c/4pub) for DLQ test + sustained 120s multi3_g1000 verification + Topics B/C!
        desc_c = restart_with_kafka_config(ssh_b, 4, 4, 4)
        sustained_case = {"name": "multi3_g1000_s60_120s", "gsize": 1000, "max_groups": 3, "senders": 60, "warmup": "30s", "duration": "120s", "drain": "35s"}
        all_results.append(run_one_group_case(ssh_a, ssh_b, "P2_C_4p_4c_4pub", sustained_case, desc_c))
        dlq_res = run_dlq_multipartition_test(ssh_b)

        (OUT_DIR / "p2_kafka_all_summaries.json").write_text(
            json.dumps({"runs": all_results, "dlq_alignment": dlq_res}, indent=2, ensure_ascii=False),
            encoding="utf-8",
        )
        print("\n=== P2 TOPIC A (KAFKA MULTI-PARTITION) COMPLETE ===")
    finally:
        ssh_a.close()
        ssh_b.close()


if __name__ == "__main__":
    main()
