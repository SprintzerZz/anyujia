#!/usr/bin/env python3
"""
Topic 2 Runner: Message Ordering & Reliability Benchmarks (Scenarios S1 - S10)
All client ordering tests reuse the REAL MessageReorderCoordinator (im-uniapp/common/messageReorder.js).
Runs P0 scenarios first (S1, S3, S5, S6), then P1 scenarios (S2, S4, S7, S8, S9 including real node restarts, S10).
"""
import json
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "bench" / "scripts"))
import ssh_helper  # noqa: E402

RAW_DIR = ROOT / "bench" / "raw-results" / "topic2"
RAW_DIR.mkdir(parents=True, exist_ok=True)

HTTP_BASE = "http://172.27.0.12:8080"


class DualSSH:
    def __init__(self):
        self.a = ssh_helper.open_ssh("A", timeout=30)
        self.b = ssh_helper.open_ssh("B", timeout=30)

    def close(self):
        self.a.close()
        self.b.close()

    def exec(self, which: str, cmd: str, timeout: int = 360, check: bool = True):
        c = self.a if which == "A" else self.b
        _, out, err = c.exec_command(cmd, timeout=timeout)
        rc = out.channel.recv_exit_status()
        so = out.read().decode("utf-8", "replace")
        se = err.read().decode("utf-8", "replace")
        if check and rc != 0:
            raise RuntimeError(f"[{which}] rc={rc} cmd={cmd[:120]}\nOUT:{so[-500:]}\nERR:{se[-500:]}")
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


def run_node_scenario(d: DualSSH, name: str, cli_args: str, timeout: int = 360):
    print(f"\n==================== TOPIC2: {name} ====================")
    out_remote = f"/opt/boxbench/results/t2_{name}.json"
    mon_b_remote = f"/opt/boxim/logs/mon_b_t2_{name}.jsonl"

    d.exec("B", f"rm -f {mon_b_remote}; nohup python3 /opt/boxim/monitor_server.py --role business --out {mon_b_remote} --interval 1 >/dev/null 2>&1 & echo $! > /tmp/mon_b.pid", timeout=15)
    cmd = f"ulimit -n 1048576 || true; node /opt/boxbench/ordering/ordering_bench.mjs {cli_args} --out {out_remote}"
    print(f"[A] CMD: {cmd}")
    t0 = time.time()
    rc, so, se = d.exec("A", cmd, timeout=timeout, check=False)
    elapsed = time.time() - t0
    d.exec("B", "kill $(cat /tmp/mon_b.pid) 2>/dev/null || true", timeout=10, check=False)
    print(f"[A] {name} done in {elapsed:.1f}s (rc={rc})")
    if rc != 0:
        print(f"STDERR({name}): {se[-800:]}")
        print(f"STDOUT({name}): {so[-800:]}")

    local_out = RAW_DIR / f"{name}.json"
    local_mon_b = RAW_DIR / f"mon_b_{name}.jsonl"
    try:
        d.get("A", out_remote, local_out)
        d.get("B", mon_b_remote, local_mon_b)
    except Exception as e:
        print(f"WARN downloading {name}: {e}")
    if local_out.exists():
        return json.loads(local_out.read_text(encoding="utf-8"))
    return {"error": se[-500:], "rc": rc}


def run_s5_expired_history_subcase(d: DualSSH):
    """Subcase 3 of S5: Expired history message (>180 days retention) verified via /message/group/sync."""
    print("\n==================== TOPIC2: S5 Subcase 3 (Expired History) ====================")
    # Insert a historical message with seq_no=1, send_time=250 days ago into group 106 and a recent message seq_no=2
    # Wait: send 2 real messages first via API to group 106, flush to DB, then backdate seq_no=1 in MySQL to 250 days ago!
    script = r"""
import json, urllib.request, hmac, hashlib, base64, time
def b64(b): return base64.urlsafe_b64encode(b).rstrip(b'=').decode()
def tok(u):
    info = json.dumps({"userId":u,"terminal":0,"userName":f"u{u}","nickName":f"u{u}"})
    h = b64(b'{"alg":"HS256","typ":"JWT"}')
    p = b64(json.dumps({"aud":str(u),"info":info,"exp":int(time.time())+3600}).encode())
    s = b64(hmac.new(b"MIIBIjANBgkq", f"{h}.{p}".encode(), hashlib.sha256).digest())
    return f"{h}.{p}.{s}"
def req(m, path, u, body=None):
    r = urllib.request.Request(f"http://172.27.0.12:8080{path}", data=json.dumps(body).encode() if body is not None else None,
        headers={"Content-Type":"application/json","accessToken":tok(u)} if u else {"Content-Type":"application/json"}, method=m)
    with urllib.request.urlopen(r, timeout=15) as resp:
        return json.loads(resp.read().decode())
m1 = req("POST", "/message/group/send", 501, {"groupId":106,"type":0,"content":"s5-expired-msg","localId":"s5exp1"})
m2 = req("POST", "/message/group/send", 501, {"groupId":106,"type":0,"content":"s5-fresh-msg","localId":"s5exp2"})
req("POST", "/bench-p1/bench/fault/flushNow", None, {})
req("POST", "/bench-p2/bench/fault/flushNow", None, {})
print(json.dumps({"m1": m1["data"], "m2": m2["data"]}))
"""
    _, out1, _ = d.exec("A", f"python3 - <<'PY'\n{script}\nPY", timeout=30)
    sent = json.loads(out1.strip().splitlines()[-1])
    seq1 = sent["m1"]["seqNo"]
    seq2 = sent["m2"]["seqNo"]
    # Backdate m1 in MySQL to 250 days ago (past 180-day history retention)
    d.exec(
        "B",
        f'set -a; . /opt/boxim/.env; set +a; sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" im_platform -e '
        f'"UPDATE im_group_message SET send_time = DATE_SUB(NOW(), INTERVAL 250 DAY) WHERE group_id = 106 AND seq_no = {seq1};"',
        timeout=20,
    )
    # Query /message/group/sync as member 502 with includeBaseline=true
    check_script = f"""
import json, urllib.request, hmac, hashlib, base64, time
def b64(b): return base64.urlsafe_b64encode(b).rstrip(b'=').decode()
def tok(u):
    info = json.dumps({{"userId":u,"terminal":0,"userName":f"u{{u}}","nickName":f"u{{u}}"}})
    h = b64(b'{{"alg":"HS256","typ":"JWT"}}')
    p = b64(json.dumps({{"aud":str(u),"info":info,"exp":int(time.time())+3600}}).encode())
    s = b64(hmac.new(b"MIIBIjANBgkq", f"{{h}}.{{p}}".encode(), hashlib.sha256).digest())
    return f"{{h}}.{{p}}.{{s}}"
r = urllib.request.Request("http://172.27.0.12:8080/message/group/sync",
    data=json.dumps({{"groupId":106,"fromSeqNo":{seq1},"toSeqNo":{seq2},"limit":10,"includeBaseline":True}}).encode(),
    headers={{"Content-Type":"application/json","accessToken":tok(502)}}, method="POST")
with urllib.request.urlopen(r, timeout=15) as resp:
    print(resp.read().decode())
"""
    _, out2, _ = d.exec("A", f"python3 - <<'PY'\n{check_script}\nPY", timeout=30)
    sync_resp = json.loads(out2.strip().splitlines()[-1])
    res = {
        "expiredSeqNo": seq1,
        "freshSeqNo": seq2,
        "syncResponse": sync_resp.get("data"),
    }
    (RAW_DIR / "s5_sub3_expired.json").write_text(json.dumps(res, indent=2), encoding="utf-8")
    print("  S5 sub3 expired history:", json.dumps(res))
    return res


def run_s9_real_node_restarts(d: DualSSH):
    """Test real im-server restart and real im-platform restart during active ordering traffic."""
    print("\n==================== TOPIC2: S9 Real im-server & im-platform Restart ====================")
    # Start a 30s boxbench drain/private workload with 200 clients while restarting platform1 (SIGTERM) then server1 (SIGTERM)
    results = {}
    for target in ("platform1", "server1"):
        out_r = f"/opt/boxbench/results/t2_s9_restart_{target}.jsonl"
        d.exec("A", f"rm -f {out_r}", timeout=10)
        # Launch boxbench drain in background on Server A
        ws_list = "ws://172.27.0.12:8878/im,ws://172.27.0.12:8888/im"
        d.exec(
            "A",
            f"nohup /opt/boxbench/boxbench/boxbench -mode drain -http {HTTP_BASE} -ws {ws_list} "
            f"-from 1 -to 200 -d 25s -qps 100 -drain 15s -drain-match :887 -probe-after-drain=true "
            f"-sync-recover=true -label s9_restart_{target} -out {out_r} > /tmp/s9_{target}.log 2>&1 & echo $! > /tmp/s9.pid",
            timeout=15,
        )
        time.sleep(8)
        t_stop = time.time()
        print(f"  [S9] Restarting {target} (SIGTERM -> start) mid-traffic...")
        d.exec("B", f"bash /opt/boxim/manage_server_b.sh stop {target}", timeout=60)
        stop_ms = round((time.time() - t_stop) * 1000, 1)
        d.exec("B", f"RATE_LIMIT=false bash /opt/boxim/manage_server_b.sh start {target}", timeout=90)
        # Wait for boxbench to finish
        d.exec("A", "while kill -0 $(cat /tmp/s9.pid) 2>/dev/null; do sleep 1; done", timeout=90, check=False)
        local_f = RAW_DIR / f"s9_restart_{target}.jsonl"
        d.get("A", out_r, local_f)
        parsed = json.loads(local_f.read_text(encoding="utf-8").strip().splitlines()[-1])
        parsed["sigterm_exit_ms"] = stop_ms
        results[target] = parsed
        print(f"  => S9 restart {target}: send_ok={parsed.get('send_ok')} recv={parsed.get('recv_private')} loss_rt={parsed.get('loss_realtime')} sync_rec={parsed.get('sync_recovered_msgs')} final_comp={parsed.get('final_completeness')}")
    (RAW_DIR / "s9_node_restarts.json").write_text(json.dumps(results, indent=2), encoding="utf-8")
    return results


def main():
    d = DualSSH()
    summary = {}
    try:
        # Clean state, full optimized config, rate limit OFF for S1..S6C
        configure_server_b(d, {
            "RATE_LIMIT": "false",
            "GROUP_LEGACY_LOCK": "false",
            "BROADCAST_FRAME_REUSE": "true",
            "WS_FRESH_MAPPER": "false",
            "HOT_LOG_ENABLED": "false",
        }, reset_state=True)

        # ---- P0: S1 Multi-Instance Concurrent Out-of-Order ----
        # Full 10,000-msg primary run on 100-member group + parameter matrix + 1000-member group!
        summary["s1_g100_10k_d200_r30_s50"] = run_node_scenario(
            d, "s1_g100_10k_d200_r30_s50",
            "--scenario s1 --gid 101 --senders 50 --count 10000 --delay-max 200 --delay-ratio 0.3", timeout=360
        )
        summary["s1_g100_d50_r10_s10"] = run_node_scenario(
            d, "s1_g100_d50_r10_s10",
            "--scenario s1 --gid 101 --senders 10 --count 2000 --delay-max 50 --delay-ratio 0.1", timeout=240
        )
        summary["s1_g100_d500_r50_s100"] = run_node_scenario(
            d, "s1_g100_d500_r50_s100",
            "--scenario s1 --gid 101 --senders 100 --count 2000 --delay-max 500 --delay-ratio 0.5", timeout=300
        )
        summary["s1_g1000_d200_r30_s50"] = run_node_scenario(
            d, "s1_g1000_d200_r30_s50",
            "--scenario s1 --gid 301 --senders 50 --count 1000 --delay-max 200 --delay-ratio 0.3", timeout=360
        )

        # ---- P0: S3 Mid-Stream Drop Recovery (100-member random 1/5/10% + consecutive 1/5/20/100/200 + ACK resend + 1000-member) ----
        summary["s3_g100_full"] = run_node_scenario(
            d, "s3_g100_full",
            "--scenario s3 --gid 101 --count 1000", timeout=360
        )
        summary["s3_g1000_drop"] = run_node_scenario(
            d, "s3_g1000_drop",
            "--scenario s3 --gid 302 --count 200", timeout=360
        )

        # ---- P0: S5 Valid Gap & Async Persistence Consistency (All 10 subcases!) ----
        summary["s5_consistency"] = run_node_scenario(d, "s5_consistency", "--scenario s5", timeout=240)
        summary["s5_sub3_expired"] = run_s5_expired_history_subcase(d)

        # ---- P0: S6 1000-Member Group Gap-Pull Storm Ablation (A / B / C / D) ----
        for grp in ("A", "B", "C"):
            summary[f"s6_group_{grp}"] = run_node_scenario(
                d, f"s6_group_{grp}",
                f"--scenario s6 --gid 301 --group {grp} --delays 200,400,500,700,1000,-1", timeout=420
            )
        # Enable server-side rate limiting for Group D (group-sync 200 req / 10s, user-sync 30 req / 10s)
        configure_server_b(d, {
            "RATE_LIMIT": "true",
            "SYNC_USER_LIMIT": "30",
            "SYNC_USER_WINDOW": "10",
            "SYNC_GROUP_LIMIT": "200",
            "SYNC_GROUP_WINDOW": "10",
            "GROUP_LEGACY_LOCK": "false",
            "BROADCAST_FRAME_REUSE": "true",
            "WS_FRESH_MAPPER": "false",
            "HOT_LOG_ENABLED": "false",
        }, reset_state=False)
        summary["s6_group_D"] = run_node_scenario(
            d, "s6_group_D",
            "--scenario s6 --gid 301 --group D --delays 200,400,500,700,1000,-1", timeout=480
        )

        # Restore RATE_LIMIT=false for S2, S4, S7, S8, S9, S10
        configure_server_b(d, {
            "RATE_LIMIT": "false",
            "GROUP_LEGACY_LOCK": "false",
            "BROADCAST_FRAME_REUSE": "true",
            "WS_FRESH_MAPPER": "false",
            "HOT_LOG_ENABLED": "false",
        }, reset_state=False)

        # ---- P1: S2 Duplicate Messages & Idempotency (4 ratios x 2500 = 10,000 msgs) ----
        summary["s2_duplicates_10k"] = run_node_scenario(
            d, "s2_duplicates_10k", "--scenario s2 --count 2500", timeout=300
        )

        # ---- P1: S4 Tail Message Drop Recovery (1/5/10 x 4 triggers) ----
        summary["s4_tail_drop"] = run_node_scenario(
            d, "s4_tail_drop", "--scenario s4", timeout=240
        )

        # ---- P1: S7 Continuous Sync Failures & Backoff ----
        summary["s7_sync_failures"] = run_node_scenario(
            d, "s7_sync_failures", "--scenario s7", timeout=240
        )

        # ---- P1: S8 Buffer Capacity Overflow (50/100/200/500/1000) ----
        summary["s8_buffer_overflow"] = run_node_scenario(
            d, "s8_buffer_overflow", "--scenario s8", timeout=300
        )

        # ---- P1: S9 Disconnect 1s/5s/30s + Client Restart Mid-Gap + Real Server/Platform Restarts ----
        summary["s9_disconnect_restart"] = run_node_scenario(
            d, "s9_disconnect_restart", "--scenario s9", timeout=300
        )
        summary["s9_real_node_restarts"] = run_s9_real_node_restarts(d)

        # ---- P1: S10 Ordering Mechanism Performance Regression ----
        summary["s10_regression"] = run_node_scenario(
            d, "s10_regression", "--scenario s10 --gid 105 --senders 20 --count 3000", timeout=300
        )

        (RAW_DIR / "topic2_all_summaries.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
        print(f"\nTOPIC 2 COMPLETE! Saved to {RAW_DIR}")
    finally:
        d.close()


if __name__ == "__main__":
    main()
