#!/usr/bin/env python3
"""
Orchestrates P2 Topic B (Prometheus Observability & Alerts) and Topic C (Multi-Rejoin Intervals Correctness + 500k SQL Perf)
against the live dual-instance cluster on Server B from Server A.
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
OUT_B = ROOT / "bench/raw-results/p2/observability"
OUT_C = ROOT / "bench/raw-results/p2/intervals"
OUT_B.mkdir(parents=True, exist_ok=True)
OUT_C.mkdir(parents=True, exist_ok=True)


def ssh_exec(ssh, cmd: str, timeout: int = 300, check: bool = True):
    _, stdout, stderr = ssh.exec_command(cmd, timeout=timeout)
    out = stdout.read().decode("utf-8", errors="replace")
    err = stderr.read().decode("utf-8", errors="replace")
    rc = stdout.channel.recv_exit_status()
    if check and rc != 0:
        raise RuntimeError(f"cmd failed rc={rc}: {cmd[:140]}\nOUT:{out[-600:]}\nERR:{err[-600:]}")
    return rc, out, err


def upload_p2_scripts(ssh_a):
    sftp = ssh_a.open_sftp()
    try:
        ssh_exec(ssh_a, "mkdir -p /opt/boxbench/p2 /opt/boxbench/monitoring")
        for local, remote in [
            (ROOT / "bench/p2/run_p2_observability.mjs", "/opt/boxbench/p2/run_p2_observability.mjs"),
            (ROOT / "bench/p2/run_p2_intervals.mjs", "/opt/boxbench/p2/run_p2_intervals.mjs"),
            (ROOT / "im-uniapp/common/messageReorder.js", "/opt/boxbench/ordering/messageReorder.js"),
            (ROOT / "deploy/monitoring/alert_rules.yml", "/opt/boxbench/monitoring/alert_rules.yml"),
            (ROOT / "deploy/monitoring/prometheus.yml", "/opt/boxbench/monitoring/prometheus.yml"),
        ]:
            raw = local.read_bytes().replace(b"\r\n", b"\n")
            with sftp.open(remote, "wb") as f:
                f.write(raw)
        print("Uploaded P2 scripts and monitoring rules to Server A.")
    finally:
        sftp.close()


def run_topic_b(ssh_a, ssh_b):
    print("\n================ P2 TOPIC B: PROMETHEUS OBSERVABILITY & ALERTS ================")
    # 0. Clean Kafka topics + message tables (preserving users/friends/groups/intervals) for deterministic fresh 4p/4c state!
    ssh_exec(ssh_b, "bash /opt/boxim/manage_server_b.sh reset-kafka-topics", timeout=120)
    ssh_exec(
        ssh_b,
        'set -a; . /opt/boxim/.env; set +a; '
        'sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" im_platform -e '
        '"TRUNCATE im_private_message; TRUNCATE im_group_message; TRUNCATE im_message_deletion; TRUNCATE im_group_read_position;" 2>/dev/null; '
        'sudo docker exec boxim-redis redis-cli -a "$REDIS_PW" --no-auth-warning flushall >/dev/null',
        timeout=60,
    )
    # 1. Start cluster with storm-threshold=30 (per instance) and rate-limit OFF first for B1/B2/B3/B4/B5
    ssh_exec(
        ssh_b,
        "KAFKA_NODE_PARTITIONS=4 KAFKA_NODE_CONSUMER_CONCURRENCY=4 KAFKA_PUBLISHER_THREADS=4 "
        "RATE_LIMIT=false FAULT_ENABLED=true STORM_THRESHOLD=30 STORM_WINDOW_MS=10000 STORM_COOLDOWN_MS=5000 "
        "bash /opt/boxim/manage_server_b.sh start all",
        timeout=240,
    )
    time.sleep(4)

    # 1b. Clean isolated 4-partition DLQ alignment verification (32 poison frames -> 4 matching DLQ partitions!)
    print("[DLQ-4P] Running clean isolated 4-partition DLQ alignment test (32 poison payloads)...")
    dlq_cmd = """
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
PROM=$(curl -sf http://127.0.0.1:18880/metrics | grep -E 'im_kafka_(dlq_published_total|consume_errors_total)' || true)
echo "===BEFORE==="
echo "$BEFORE"
echo "===AFTER==="
echo "$AFTER"
echo "===PROM==="
echo "$PROM"
"""
    _, dlq_out, _ = ssh_exec(ssh_b, dlq_cmd, timeout=60)
    print(dlq_out.strip())
    dlq_parts = {}
    sec = None
    for line in dlq_out.splitlines():
        if line.startswith("==="):
            sec = line.strip("=")
            dlq_parts[sec] = []
        elif sec and line.strip():
            dlq_parts[sec].append(line.strip())
    def parse_off(lines):
        m = {}
        for l in lines:
            t = l.split(":")
            if len(t) == 3:
                m[int(t[1])] = int(t[2])
        return m
    db, da = parse_off(dlq_parts.get("BEFORE", [])), parse_off(dlq_parts.get("AFTER", []))
    dd = {p: da.get(p, 0) - db.get(p, 0) for p in sorted(da.keys())}
    dlq_res = {
        "injected_poison_count": 32,
        "dlq_before": db,
        "dlq_after": da,
        "dlq_delta_by_partition": dd,
        "total_dlq_routed": sum(dd.values()),
        "all_4_partitions_aligned": len(dd) == 4 and all(v > 0 for v in dd.values()) and sum(dd.values()) == 32,
        "prometheus_dlq_metrics": dlq_parts.get("PROM", []),
    }
    dlq_path = ROOT / "bench/raw-results/p2/kafka/dlq_multipartition_alignment.json"
    dlq_path.write_text(json.dumps(dlq_res, indent=2, ensure_ascii=False), encoding="utf-8")
    print("[DLQ-4P RESULT]", json.dumps(dlq_res, ensure_ascii=False))

    # Run B1-B5 script
    _, out, err = ssh_exec(
        ssh_a,
        f"BENCH_SERVER_B_PRIVATE_IP={B_PRIV} OUT_FILE=/opt/boxbench/results/p2_observability.json "
        f"node /opt/boxbench/p2/run_p2_observability.mjs",
        timeout=240,
    )
    print(out)

    # Now enable rate limit with group-sync=20/10s and run a quick 60-req burst to verify real im_rate_limit_rejected_total + storm(trigger="rate_limit")!
    print("[B2-RateLimit] Restarting im-platform with RATE_LIMIT=true SYNC_GROUP_LIMIT=20 to verify live rate-limit Prometheus counters...")
    ssh_exec(
        ssh_b,
        "KAFKA_NODE_PARTITIONS=4 KAFKA_NODE_CONSUMER_CONCURRENCY=4 KAFKA_PUBLISHER_THREADS=4 "
        "RATE_LIMIT=true SYNC_GROUP_LIMIT=20 SYNC_GROUP_WINDOW=10 FAULT_ENABLED=true "
        "bash /opt/boxim/manage_server_b.sh start platform1 && "
        "KAFKA_NODE_PARTITIONS=4 KAFKA_NODE_CONSUMER_CONCURRENCY=4 KAFKA_PUBLISHER_THREADS=4 "
        "RATE_LIMIT=true SYNC_GROUP_LIMIT=20 SYNC_GROUP_WINDOW=10 FAULT_ENABLED=true "
        "bash /opt/boxim/manage_server_b.sh start platform2",
        timeout=180,
    )
    rl_cmd = f"""node -e '
const crypto = require("crypto");
const fs = require("fs");
const groups = JSON.parse(fs.readFileSync("/opt/boxbench/groups.json","utf8"));
const g = groups.find(x => x.members.length === 100);
function b64(b){{return Buffer.from(b).toString("base64").replace(/=/g,"").replace(/\\+/g,"-").replace(/\\//g,"_");}}
function tok(u){{const h=b64(JSON.stringify({{alg:"HS256",typ:"JWT"}}));const p=b64(JSON.stringify({{aud:String(u),exp:Math.floor(Date.now()/1000)+3600,info:JSON.stringify({{userId:u,userName:"u"+u,nickName:"u"+u,terminal:0}})}}));return h+"."+p+"."+b64(crypto.createHmac("sha256","MIIBIjANBgkq").update(h+"."+p).digest());}}
(async()=>{{
  let ok=0, rej=0;
  await Promise.all(Array.from({{length:60}},(_,i)=>fetch("http://{B_PRIV}:8080/message/group/sync",{{method:"POST",headers:{{"Content-Type":"application/json",accessToken:tok(g.members[i])}},body:JSON.stringify({{groupId:g.id,fromSeqNo:1,toSeqNo:20,limit:20}})}}).then(r=>r.json()).then(j=>{{if(j.code===200)ok++;else rej++;}})));
  const p1=await (await fetch("http://{B_PRIV}:8080/metrics-p1")).text();
  const p2=await (await fetch("http://{B_PRIV}:8080/metrics-p2")).text();
  const lines=(p1+"\\n"+p2).split("\\n").filter(l=>!l.startsWith("#")&&(l.includes("im_rate_limit_rejected_total")||l.includes("im_sync_storm_detected_total")));
  console.log(JSON.stringify({{fired:60,accepted:ok,rejected:rej,prometheus_lines:lines}},null,2));
}})();
'"""
    _, rl_out, _ = ssh_exec(ssh_a, rl_cmd, timeout=60)
    print(rl_out)
    rl_json = json.loads(rl_out.strip())

    # Validate alert_rules.yml syntax + capture raw Prometheus scrapes from p1/p2/s1/s2
    _, scrape_p1, _ = ssh_exec(ssh_b, "curl -sf http://127.0.0.1:18889/actuator/prometheus | grep -E '^im_' | head -n 120 || true", timeout=20)
    _, scrape_s1, _ = ssh_exec(ssh_b, "curl -sf http://127.0.0.1:18880/metrics | grep -E '^im_' || true", timeout=20)
    (OUT_B / "prometheus_im_platform_sample.txt").write_text(scrape_p1, encoding="utf-8")
    (OUT_B / "prometheus_im_server_sample.txt").write_text(scrape_s1, encoding="utf-8")

    # Also validate alert_rules.yml with real Docker promtool on Server B!
    _, promtool_out, _ = ssh_exec(
        ssh_b,
        "sudo docker run --rm -v /opt/boxim/conf/alert_rules.yml:/etc/prom/alert_rules.yml --entrypoint promtool prom/prometheus:v2.53.0 check rules /etc/prom/alert_rules.yml 2>&1 || echo PROMTOOL_SKIPPED",
        timeout=90,
        check=False,
    )
    # Download p2_observability.json & merge rate-limit verification
    sftp_a = ssh_a.open_sftp()
    local_obs = OUT_B / "p2_observability.json"
    sftp_a.get("/opt/boxbench/results/p2_observability.json", str(local_obs))
    sftp_a.close()

    obs_data = json.loads(local_obs.read_text(encoding="utf-8"))
    obs_data["scenarios"]["B2_rate_limit_rejection_live"] = rl_json
    obs_data["promtool_check"] = promtool_out.strip()
    local_obs.write_text(json.dumps(obs_data, indent=2, ensure_ascii=False), encoding="utf-8")
    print("Topic B saved ->", local_obs)
    return obs_data


def run_topic_c(ssh_a, ssh_b):
    print("\n================ P2 TOPIC C: MULTI-REJOIN INTERVALS CORRECTNESS + 500K SQL PERF ================")
    # Restart with RATE_LIMIT=false for clean functional & SQL throughput benchmarking
    ssh_exec(
        ssh_b,
        "KAFKA_NODE_PARTITIONS=4 KAFKA_NODE_CONSUMER_CONCURRENCY=4 KAFKA_PUBLISHER_THREADS=4 "
        "RATE_LIMIT=false FAULT_ENABLED=true bash /opt/boxim/manage_server_b.sh start all",
        timeout=240,
    )
    time.sleep(3)

    # 1. C1/C4/C5 Live API test
    _, live_out, _ = ssh_exec(
        ssh_a,
        f"BENCH_SERVER_B_PRIVATE_IP={B_PRIV} OUT_FILE=/opt/boxbench/results/p2_c_live.json "
        f"node /opt/boxbench/p2/run_p2_intervals.mjs live",
        timeout=120,
    )
    print("[C1/C4/C5 LIVE]", live_out)
    live_data = json.loads(live_out.strip())
    gid1 = live_data["C1_quit_rejoin_live"]["groupId"]
    gid5 = live_data["C5_dissolve_group"]["groupId"]

    # Verify DB rows for C1 (2 intervals: 1 closed + 1 open), C4 (still ONLY 1 open row), C5 (all closed!)
    _, db_check, _ = ssh_exec(
        ssh_b,
        f'set -a; . /opt/boxim/.env; set +a; sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" -N im_platform -e '
        f'"SELECT \'C1_u3_total\', COUNT(*) FROM im_group_member_interval WHERE group_id={gid1} AND user_id=3 '
        f'UNION ALL SELECT \'C4_u3_open\', COUNT(*) FROM im_group_member_interval WHERE group_id={gid1} AND user_id=3 AND quit_time IS NULL '
        f'UNION ALL SELECT \'C5_dissolved_open\', COUNT(*) FROM im_group_member_interval WHERE group_id={gid5} AND quit_time IS NULL;"',
        timeout=30,
    )
    print("[DB INTERVAL AUDIT]\n" + db_check.strip())
    db_counts = {}
    for line in db_check.strip().splitlines():
        k, v = line.split("\t")
        db_counts[k] = int(v)
    live_data["db_audit"] = db_counts

    # 2. C2 (5 stints + currently quit), C3 (cross 60d retention), C6 (legacy empty-table fallback) on group 101
    print("[C2/C3/C6] Seeding controlled 20-message timeline on test group 990001...")
    seed_sql = """
DELETE FROM im_group_message WHERE group_id=990001;
DELETE FROM im_group_member WHERE group_id=990001;
DELETE FROM im_group_member_interval WHERE group_id=990001;
DELETE FROM im_group WHERE id=990001;
INSERT INTO im_group(id,name,owner_id,dissolve,is_banned,created_time) VALUES (990001,'p2-interval-verify',1,0,0,DATE_SUB(NOW(), INTERVAL 90 DAY));

-- 15 messages spanning -80d to -1d:
-- seq 1 (-75d), seq 2 (-62d), seq 3 (-55d), seq 4 (-45d), seq 5 (-38d), seq 6 (-32d),
-- seq 7 (-28d), seq 8 (-22d), seq 9 (-18d), seq 10 (-14d), seq 11 (-10d), seq 12 (-8d),
-- seq 13 (-5d), seq 14 (-3d), seq 15 (-1d)
INSERT INTO im_group_message(id,local_id,group_id,seq_no,send_id,send_nick_name,content,type,status,receipt,receipt_ok,send_time) VALUES
(99000101,'p2m1',990001,1,1,'u1','m1',0,0,0,0,DATE_SUB(NOW(), INTERVAL 75 DAY)),
(99000102,'p2m2',990001,2,1,'u1','m2',0,0,0,0,DATE_SUB(NOW(), INTERVAL 62 DAY)),
(99000103,'p2m3',990001,3,1,'u1','m3',0,0,0,0,DATE_SUB(NOW(), INTERVAL 55 DAY)),
(99000104,'p2m4',990001,4,1,'u1','m4',0,0,0,0,DATE_SUB(NOW(), INTERVAL 45 DAY)),
(99000105,'p2m5',990001,5,1,'u1','m5',0,0,0,0,DATE_SUB(NOW(), INTERVAL 38 DAY)),
(99000106,'p2m6',990001,6,1,'u1','m6',0,0,0,0,DATE_SUB(NOW(), INTERVAL 32 DAY)),
(99000107,'p2m7',990001,7,1,'u1','m7',0,0,0,0,DATE_SUB(NOW(), INTERVAL 28 DAY)),
(99000108,'p2m8',990001,8,1,'u1','m8',0,0,0,0,DATE_SUB(NOW(), INTERVAL 22 DAY)),
(99000109,'p2m9',990001,9,1,'u1','m9',0,0,0,0,DATE_SUB(NOW(), INTERVAL 18 DAY)),
(99000110,'p2m10',990001,10,1,'u1','m10',0,0,0,0,DATE_SUB(NOW(), INTERVAL 14 DAY)),
(99000111,'p2m11',990001,11,1,'u1','m11',0,0,0,0,DATE_SUB(NOW(), INTERVAL 10 DAY)),
(99000112,'p2m12',990001,12,1,'u1','m12',0,0,0,0,DATE_SUB(NOW(), INTERVAL 8 DAY)),
(99000113,'p2m13',990001,13,1,'u1','m13',0,0,0,0,DATE_SUB(NOW(), INTERVAL 5 DAY)),
(99000114,'p2m14',990001,14,1,'u1','m14',0,0,0,0,DATE_SUB(NOW(), INTERVAL 3 DAY)),
(99000115,'p2m15',990001,15,1,'u1','m15',0,0,0,0,DATE_SUB(NOW(), INTERVAL 1 DAY));

-- u50001: 5 discontinuous stints + currently quit at -4d (so seq 14 & 15 after quit are capped!)
-- Visible: seq 3 (-55d), seq 5 (-38d), seq 7 (-28d), seq 9 (-18d), seq 13 (-5d)
-- Away gaps inside [3..13]: [4], [6], [8], [10..12]
INSERT INTO im_group_member(group_id,user_id,user_nick_name,quit,created_time,quit_time,version)
VALUES (990001,50001,'u50001',1,DATE_SUB(NOW(), INTERVAL 6 DAY),DATE_SUB(NOW(), INTERVAL 4 DAY),1);
INSERT INTO im_group_member_interval(group_id,user_id,join_time,quit_time) VALUES
(990001,50001,DATE_SUB(NOW(), INTERVAL 58 DAY),DATE_SUB(NOW(), INTERVAL 50 DAY)),
(990001,50001,DATE_SUB(NOW(), INTERVAL 40 DAY),DATE_SUB(NOW(), INTERVAL 35 DAY)),
(990001,50001,DATE_SUB(NOW(), INTERVAL 30 DAY),DATE_SUB(NOW(), INTERVAL 25 DAY)),
(990001,50001,DATE_SUB(NOW(), INTERVAL 20 DAY),DATE_SUB(NOW(), INTERVAL 16 DAY)),
(990001,50001,DATE_SUB(NOW(), INTERVAL 6 DAY),DATE_SUB(NOW(), INTERVAL 4 DAY));

-- u50002: cross 60-day retention clipping
-- stint 1 [-80d,-70d] completely expired (seq 1 excluded)
-- stint 2 [-65d,-40d] clipped to [-60d,-40d] (seq 2 at -62d excluded, seq 3 & 4 visible)
-- stint 3 [-12d,NULL] active (seq 11..15 visible; away gap seq 5..10 skipped!)
INSERT INTO im_group_member(group_id,user_id,user_nick_name,quit,created_time,quit_time,version)
VALUES (990001,50002,'u50002',0,DATE_SUB(NOW(), INTERVAL 12 DAY),NULL,1);
INSERT INTO im_group_member_interval(group_id,user_id,join_time,quit_time) VALUES
(990001,50002,DATE_SUB(NOW(), INTERVAL 80 DAY),DATE_SUB(NOW(), INTERVAL 70 DAY)),
(990001,50002,DATE_SUB(NOW(), INTERVAL 65 DAY),DATE_SUB(NOW(), INTERVAL 40 DAY)),
(990001,50002,DATE_SUB(NOW(), INTERVAL 12 DAY),NULL);

-- u50003: legacy fallback (NO rows in im_group_member_interval, createdTime=-12d -> seq 11..15 visible)
INSERT INTO im_group_member(group_id,user_id,user_nick_name,quit,created_time,quit_time,version)
VALUES (990001,50003,'u50003',0,DATE_SUB(NOW(), INTERVAL 12 DAY),NULL,1);
"""
    ssh_exec(
        ssh_b,
        f"set -a; . /opt/boxim/.env; set +a; "
        f"sudo docker exec -i boxim-mysql mysql -uroot -p\"$DB_PW\" im_platform <<'SQL'\n{seed_sql}\nSQL\n"
        f"sudo docker exec boxim-redis redis-cli -a \"$REDIS_PW\" --no-auth-warning DEL im:message:group:max_seq:990001 >/dev/null",
        timeout=60,
    )
    _, verify_out, _ = ssh_exec(
        ssh_a,
        f"BENCH_SERVER_B_PRIVATE_IP={B_PRIV} VERIFY_GROUP_ID=990001 UID_5_STINT=50001 UID_EXPIRED=50002 UID_FALLBACK=50003 "
        f"node /opt/boxbench/p2/run_p2_intervals.mjs verify_seeded",
        timeout=60,
    )
    print("[C2/C3/C6 VERIFY]", verify_out)
    verify_data = json.loads(verify_out.strip())

    # 3. 500,000-row SQL Scale & EXPLAIN Benchmark (1 stint vs 5 stints vs 20 stints!)
    print("[C-PERF] Seeding 500,000 rows in im_group_member_interval + 100 messages in group 990002 and verifying EXPLAIN...")
    seed_500k_py = """
import subprocess, os
env = {}
for line in open('/opt/boxim/.env'):
    if '=' in line:
        k, v = line.strip().split('=', 1)
        env[k] = v
db_pw = env['DB_PW']
sql_path = '/tmp/seed_500k_intervals.sql'
with open(sql_path, 'w') as f:
    f.write("SET autocommit=0; SET unique_checks=0;\\n")
    f.write("DELETE FROM im_group_message WHERE group_id=990002; DELETE FROM im_group_member WHERE group_id=990002; DELETE FROM im_group WHERE id=990002;\\n")
    f.write("INSERT INTO im_group(id,name,owner_id,dissolve,is_banned,created_time) VALUES (990002,'p2-perf-500k',1,0,0,DATE_SUB(NOW(), INTERVAL 90 DAY));\\n")
    # 100 messages evenly over last 50 days (every 12 hours)
    mvals = []
    for s in range(1, 101):
        hrs = (101 - s) * 12
        mvals.append(f"(990002000+{s},'pm{s}',990002,{s},1,'u1','perf-msg-{s}',0,0,0,0,DATE_SUB(NOW(), INTERVAL {hrs} HOUR))")
    f.write("INSERT INTO im_group_message(id,local_id,group_id,seq_no,send_id,send_nick_name,content,type,status,receipt,receipt_ok,send_time) VALUES " + ",".join(mvals) + ";\\n")
    # 30 test users in group 990002: u60001..60010 (1 stint), u60011..60020 (5 stints), u60021..60030 (20 stints)
    uvals = []
    for u in range(60001, 60031):
        uvals.append(f"(990002,{u},'u{u}',0,DATE_SUB(NOW(), INTERVAL 55 DAY),NULL,1)")
    f.write("INSERT INTO im_group_member(group_id,user_id,user_nick_name,quit,created_time,quit_time,version) VALUES " + ",".join(uvals) + ";\\n")
    f.write("DELETE FROM im_group_member_interval WHERE group_id=990002;\\n")
    ivals = []
    for u in range(60001, 60011):
        ivals.append(f"(990002,{u},DATE_SUB(NOW(), INTERVAL 55 DAY),NULL)")
    for u in range(60011, 60021):
        for k in range(5):
            st = 55 - k*11
            en = "NULL" if k == 4 else f"DATE_SUB(NOW(), INTERVAL {st-6} DAY)"
            ivals.append(f"(990002,{u},DATE_SUB(NOW(), INTERVAL {st} DAY),{en})")
    for u in range(60021, 60031):
        for k in range(20):
            st = 58 - k*2.8
            st_h = int(st * 24)
            en = "NULL" if k == 19 else f"DATE_SUB(NOW(), INTERVAL {max(1, st_h - 36)} HOUR)"
            ivals.append(f"(990002,{u},DATE_SUB(NOW(), INTERVAL {st_h} HOUR),{en})")
    f.write("INSERT INTO im_group_member_interval(group_id,user_id,join_time,quit_time) VALUES " + ",".join(ivals) + ";\\n")
    # Background 500,000 rows across 5,000 groups x 20 users x 5 stints to test real B+Tree scale
    batch = []
    for g in range(700001, 705001):
        for u in range(1, 21):
            for k in range(5):
                batch.append(f"({g},{u},'2026-11-01 00:00:00','2026-11-10 00:00:00')")
                if len(batch) >= 5000:
                    f.write("INSERT INTO im_group_member_interval(group_id,user_id,join_time,quit_time) VALUES " + ",".join(batch) + ";\\n")
                    batch = []
    if batch:
        f.write("INSERT INTO im_group_member_interval(group_id,user_id,join_time,quit_time) VALUES " + ",".join(batch) + ";\\n")
    f.write("COMMIT; SET autocommit=1; SET unique_checks=1; ANALYZE TABLE im_group_member_interval;\\n")
subprocess.run(["sudo", "docker", "exec", "-i", "boxim-mysql", "mysql", "-uroot", f"-p{db_pw}", "im_platform"], stdin=open(sql_path), check=True)
"""
    ssh_exec(ssh_b, f"python3 - <<'PY'\n{seed_500k_py}\nPY", timeout=240)
    _, explain_out, _ = ssh_exec(
        ssh_b,
        'set -a; . /opt/boxim/.env; set +a; sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" im_platform -e '
        '"SELECT COUNT(*) AS total_interval_rows FROM im_group_member_interval; '
        'EXPLAIN SELECT id,group_id,user_id,join_time,quit_time FROM im_group_member_interval WHERE group_id=990002 AND user_id=60021 ORDER BY join_time ASC; '
        'EXPLAIN SELECT id,group_id,user_id,join_time,quit_time FROM im_group_member_interval WHERE user_id=60021 AND group_id IN (990002,700001) ORDER BY join_time ASC;"',
        timeout=60,
    )
    print("[EXPLAIN 500K ROWS]\n" + explain_out.strip())

    # Run 40-concurrency /sync and /history perf comparison (1 vs 5 vs 20 stints)
    u1 = json.dumps(list(range(60001, 60011)))
    u5 = json.dumps(list(range(60011, 60021)))
    u20 = json.dumps(list(range(60021, 60031)))
    _, perf_out, _ = ssh_exec(
        ssh_a,
        f"BENCH_SERVER_B_PRIVATE_IP={B_PRIV} PERF_GROUP_ID=990002 "
        f"UIDS_1_STINT='{u1}' UIDS_5_STINTS='{u5}' UIDS_20_STINTS='{u20}' "
        f"OUT_FILE=/opt/boxbench/results/p2_c_perf.json "
        f"node /opt/boxbench/p2/run_p2_intervals.mjs perf",
        timeout=240,
    )
    print(perf_out)

    sftp_a = ssh_a.open_sftp()
    local_perf = OUT_C / "p2_c_perf.json"
    sftp_a.get("/opt/boxbench/results/p2_c_perf.json", str(local_perf))
    sftp_a.close()
    perf_data = json.loads(local_perf.read_text(encoding="utf-8"))

    final_c = {
        "live_correctness": live_data,
        "seeded_correctness": verify_data,
        "explain_500k_rows": explain_out.strip(),
        "sql_perf_500k_rows": perf_data,
    }
    (OUT_C / "p2_intervals_summary.json").write_text(json.dumps(final_c, indent=2, ensure_ascii=False), encoding="utf-8")
    print("Topic C saved ->", OUT_C / "p2_intervals_summary.json")
    return final_c


def main():
    ssh_a = ssh_helper.open_ssh("A", timeout=30)
    ssh_b = ssh_helper.open_ssh("B", timeout=30)
    try:
        upload_p2_scripts(ssh_a)
        # Also upload alert_rules.yml to Server B for promtool check
        sftp_b = ssh_b.open_sftp()
        raw_rules = (ROOT / "deploy/monitoring/alert_rules.yml").read_bytes().replace(b"\r\n", b"\n")
        with sftp_b.open("/opt/boxim/conf/alert_rules.yml", "wb") as f:
            f.write(raw_rules)
        sftp_b.close()

        # Ensure v_rent_1.0.sql columns (is_landlord, is_admin) exist on im_user for GroupServiceImpl
        ssh_exec(
            ssh_b,
            'set -a; . /opt/boxim/.env; set +a; '
            'HAS_COL=$(sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" -N im_platform -e "SHOW COLUMNS FROM im_user LIKE \'is_landlord\';" | wc -l); '
            'if [ "$HAS_COL" -eq 0 ]; then '
            'sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" im_platform -e '
            '"ALTER TABLE im_user ADD COLUMN is_landlord tinyint(1) NOT NULL DEFAULT 0 COMMENT \'是否认证房东\', '
            'ADD COLUMN is_admin tinyint(1) NOT NULL DEFAULT 0 COMMENT \'是否管理员\';"; echo "Added is_landlord & is_admin"; '
            'else echo "is_landlord already present"; fi',
            timeout=30,
        )

        run_topic_b(ssh_a, ssh_b)
        run_topic_c(ssh_a, ssh_b)
        print("\n=== P2 TOPIC B & TOPIC C COMPLETE ===")
    finally:
        ssh_a.close()
        ssh_b.close()


if __name__ == "__main__":
    main()
