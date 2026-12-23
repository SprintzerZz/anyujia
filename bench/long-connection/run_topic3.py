#!/usr/bin/env python3
"""
Topic 3 Runner: Massive Long Connections, Heartbeat CPU Optimization & Graceful Shutdown
Executes:
  - P0.1 Stepped Real WebSocket Connections: 100 -> 1k -> 5k -> 10k -> 50k -> 100k -> 200k (with 3-min steady hold per tier & 15-min soak at max sustainable!)
  - P0.2 Heartbeat CPU Ablation A / B / C / D (NIO+normal -> Epoll -> Epoll+shared codec -> Epoll+shared codec+pre-encoded HB) at 10k, 50k, 100k + JFR CPU profiling
  - P0.3 Dual im-server SmartLifecycle SIGTERM Graceful Migration at 1k, 10k, 50k (with post-migration delivery probe) + SIGKILL comparison at 10k
  - P1.4 Active Mixed Load (10k x 1/5/10%, 50k x 1/5/10%, 100k x 1/5%)
"""
import json
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "bench" / "scripts"))
import ssh_helper  # noqa: E402

RAW_DIR = ROOT / "bench" / "raw-results" / "topic3"
RAW_DIR.mkdir(parents=True, exist_ok=True)

HTTP_BASE = "http://172.27.0.12:8080"
# 10 WS ports across server1 (8878,8871..8874) and server2 (8888,8881..8884) -> supports up to 500k source-port-bound connections!
WS_10_PORTS = (
    "ws://172.27.0.12:8878/im,ws://172.27.0.12:8888/im,"
    "ws://172.27.0.12:8871/im,ws://172.27.0.12:8881/im,"
    "ws://172.27.0.12:8872/im,ws://172.27.0.12:8882/im,"
    "ws://172.27.0.12:8873/im,ws://172.27.0.12:8883/im,"
    "ws://172.27.0.12:8874/im,ws://172.27.0.12:8884/im"
)


class DualSSH:
    def __init__(self):
        self.a = ssh_helper.open_ssh("A", timeout=30)
        self.b = ssh_helper.open_ssh("B", timeout=30)

    def close(self):
        self.a.close()
        self.b.close()

    def exec(self, which: str, cmd: str, timeout: int = 1200, check: bool = True):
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


def load_if_done(label: str):
    p = RAW_DIR / f"{label}_summary.json"
    if p.exists():
        d = json.loads(p.read_text(encoding="utf-8"))
        if d.get("boxbench", {}).get("conn_ok", 0) > 0:
            print(f"  [RESUME] Skipping already-completed {label}")
            return d
    return None


def configure_server_b(d: DualSSH, env_vars: dict, reset_state: bool = False, servers_only: bool = False):
    env_str = " ".join(f"{k}={v}" for k, v in env_vars.items())
    if servers_only:
        print(f"\n[ServerB] Restarting server1 & server2 only: {env_str}")
        d.exec("B", "bash /opt/boxim/manage_server_b.sh stop server1; bash /opt/boxim/manage_server_b.sh stop server2; sleep 1", timeout=90)
        d.exec("B", f"{env_str} bash /opt/boxim/manage_server_b.sh start server1 && {env_str} bash /opt/boxim/manage_server_b.sh start server2", timeout=150)
    else:
        action = "reset-state" if reset_state else "start all"
        print(f"\n[ServerB] Reconfiguring ({action}): {env_str}")
        if not reset_state:
            d.exec("B", "bash /opt/boxim/manage_server_b.sh stop all; pkill -9 -u ubuntu -x java 2>/dev/null || true; sleep 2", timeout=90)
        d.exec("B", f"{env_str} bash /opt/boxim/manage_server_b.sh {action}", timeout=180)
    _, st, _ = d.exec("B", "bash /opt/boxim/manage_server_b.sh status", timeout=30)
    print(st.strip())


def summarize_mon(path: Path, skip_head_sec: int = 15):
    if not path.exists():
        return {}
    rows = [json.loads(ln) for ln in path.read_text(encoding="utf-8").splitlines() if ln.strip()]
    if not rows:
        return {}
    steady = rows[skip_head_sec:] if len(rows) > skip_head_sec + 10 else rows
    cpus = [r.get("cpu_pct", 0) for r in steady]
    cpus_s = sorted(cpus)
    ctxs = [r.get("ctxt_s", 0) for r in steady]
    out = {
        "total_samples": len(rows),
        "steady_samples": len(steady),
        "cpu_avg": round(sum(cpus) / len(cpus), 2),
        "cpu_p95": round(cpus_s[int(0.95 * (len(cpus_s) - 1))], 2),
        "cpu_max": round(max(cpus), 2),
        "ctxt_s_avg": round(sum(ctxs) / len(ctxs), 1) if ctxs else 0,
        "mem_used_mb_max": max(r.get("mem_used_mb", 0) for r in steady),
        "tcp_retrans_pct_max": round(max(r.get("tcp_retrans_pct", 0) for r in rows), 4),
        "open_fds_max": max(r.get("open_fds", 0) for r in rows),
    }
    if any("jvms" in r for r in steady):
        s1_rss = [r.get("jvms", {}).get("server1", {}).get("rss_mb", 0) for r in steady if "server1" in r.get("jvms", {})]
        s2_rss = [r.get("jvms", {}).get("server2", {}).get("rss_mb", 0) for r in steady if "server2" in r.get("jvms", {})]
        s1_cpu = [r.get("jvms", {}).get("server1", {}).get("cpu_pct", 0) for r in steady if "server1" in r.get("jvms", {})]
        s2_cpu = [r.get("jvms", {}).get("server2", {}).get("cpu_pct", 0) for r in steady if "server2" in r.get("jvms", {})]
        s1_ch = [r.get("server1_stats", {}).get("channels", 0) for r in steady if "server1_stats" in r]
        s2_ch = [r.get("server2_stats", {}).get("channels", 0) for r in steady if "server2_stats" in r]
        s1_gc_rows = [r["jvms"]["server1"] for r in steady if "ygc" in r.get("jvms", {}).get("server1", {})]
        s2_gc_rows = [r["jvms"]["server2"] for r in steady if "ygc" in r.get("jvms", {}).get("server2", {})]
        out["server1_rss_mb_max"] = round(max(s1_rss), 1) if s1_rss else 0
        out["server2_rss_mb_max"] = round(max(s2_rss), 1) if s2_rss else 0
        out["server1_cpu_avg"] = round(sum(s1_cpu) / len(s1_cpu), 2) if s1_cpu else 0
        out["server2_cpu_avg"] = round(sum(s2_cpu) / len(s2_cpu), 2) if s2_cpu else 0
        out["server1_channels_max"] = max(s1_ch) if s1_ch else 0
        out["server2_channels_max"] = max(s2_ch) if s2_ch else 0
        if len(s1_gc_rows) >= 2:
            out["server1_ygc_delta"] = int(s1_gc_rows[-1]["ygc"]) - int(s1_gc_rows[0]["ygc"])
            out["server1_ygct_delta_s"] = round(float(s1_gc_rows[-1]["ygct_s"]) - float(s1_gc_rows[0]["ygct_s"]), 3)
            out["server1_old_mb_max"] = max(r.get("old_mb", 0) for r in s1_gc_rows)
        if len(s2_gc_rows) >= 2:
            out["server2_ygc_delta"] = int(s2_gc_rows[-1]["ygc"]) - int(s2_gc_rows[0]["ygc"])
            out["server2_ygct_delta_s"] = round(float(s2_gc_rows[-1]["ygct_s"]) - float(s2_gc_rows[0]["ygct_s"]), 3)
            out["server2_old_mb_max"] = max(r.get("old_mb", 0) for r in s2_gc_rows)
    return out


def collect_direct_mem_and_proc_cpu(d: DualSSH):
    """Capture NMT/BufferPool/Direct memory & per-process CPU snapshot of server1 & server2."""
    _, out, _ = d.exec(
        "B",
        'for n in server1 server2; do '
        'pid=$(cat /opt/boxim/$n.pid 2>/dev/null || true); '
        'if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then '
        '  echo "=== $n pid=$pid ==="; '
        '  ps -p $pid -o pid,%cpu,%mem,rss,vsz,nlwp --no-headers; '
        '  ls /proc/$pid/fd 2>/dev/null | wc -l; '
        '  jcmd $pid GC.heap_info 2>/dev/null | head -n 12 || true; '
        'fi; done',
        timeout=20,
        check=False,
    )
    return out.strip()


def run_conn_step(d: DualSSH, label: str, n_conns: int, hold_sec: int, hb_sec: int = 20, conn_rate: int = 3000, capture_jfr: bool = False):
    cached = load_if_done(label)
    if cached:
        return cached
    print(f"\n==================== TOPIC3 CONN: {label} (n={n_conns}, hold={hold_sec}s, hb={hb_sec}s) ====================")
    out_r = f"/opt/boxbench/results/t3_{label}.jsonl"
    mon_a_r = f"/opt/boxbench/results/mon_a_t3_{label}.jsonl"
    mon_b_r = f"/opt/boxim/logs/mon_b_t3_{label}.jsonl"

    d.exec("A", f"rm -f {out_r} {mon_a_r}; nohup python3 /opt/boxbench/scripts/monitor_server.py --role loadgen --out {mon_a_r} --interval 1 >/dev/null 2>&1 & echo $! > /tmp/mon_a.pid", timeout=15)
    d.exec("B", f"rm -f {mon_b_r}; nohup python3 /opt/boxim/monitor_server.py --role business --out {mon_b_r} --interval 1 >/dev/null 2>&1 & echo $! > /tmp/mon_b.pid", timeout=15)

    bind_flag = "-bindports" if n_conns >= 20000 else ""
    cmd = (
        f"ulimit -n 1048576 || true; "
        f"/opt/boxbench/boxbench/boxbench -mode conn -http {HTTP_BASE} -ws {WS_10_PORTS} "
        f"-from 1 -to {n_conns} -rate {conn_rate} -hold {hold_sec}s -hb {hb_sec}s {bind_flag} "
        f"-label {label} -out {out_r}"
    )
    print(f"[A] CMD: {cmd}")
    # Launch boxbench asynchronously on A if we want to capture mid-hold JFR & proc stats
    d.exec("A", f"nohup bash -c '{cmd}' > /tmp/t3_{label}.log 2>&1 & echo $! > /tmp/t3.pid", timeout=15)

    est_connect_sec = max(5, int(n_conns / max(1, conn_rate)) + 8)
    time.sleep(min(est_connect_sec + 10, est_connect_sec + hold_sec // 3))

    # Capture mid-steady JVM heap/FD/CPU stats (and JFR if requested)
    mid_stats = collect_direct_mem_and_proc_cpu(d)
    jfr_summary = ""
    if capture_jfr:
        print(f"  [JFR] Capturing 25s JFR profile on server1 during {label}...")
        _, jfr_out, _ = d.exec(
            "B",
            'pid=$(cat /opt/boxim/server1.pid); '
            f'jcmd $pid JFR.start name=bench duration=25s filename=/opt/boxim/logs/jfr_{label}.jfr settings=profile >/dev/null 2>&1; '
            'sleep 28; '
            f'jfr print --events jdk.ExecutionSample --stack-depth 6 /opt/boxim/logs/jfr_{label}.jfr 2>/dev/null | grep -E "^\\s+[a-zA-Z0-9_$.]+\\(" | sort | uniq -c | sort -rn | head -n 25 || true',
            timeout=60,
            check=False,
        )
        jfr_summary = jfr_out.strip()

    # Wait for boxbench to finish
    d.exec("A", "while kill -0 $(cat /tmp/t3.pid) 2>/dev/null; do sleep 2; done", timeout=max(300, hold_sec + est_connect_sec + 180), check=False)
    # Wait 3s after close to verify FD & channel release!
    time.sleep(3)
    _, post_close, _ = d.exec("B", "bash /opt/boxim/manage_server_b.sh status", timeout=20, check=False)

    d.exec("A", "kill $(cat /tmp/mon_a.pid) 2>/dev/null || true", timeout=10, check=False)
    d.exec("B", "kill $(cat /tmp/mon_b.pid) 2>/dev/null || true", timeout=10, check=False)

    local_res = RAW_DIR / f"{label}.jsonl"
    local_mon_a = RAW_DIR / f"mon_a_{label}.jsonl"
    local_mon_b = RAW_DIR / f"mon_b_{label}.jsonl"
    try:
        d.get("A", out_r, local_res)
        d.get("A", mon_a_r, local_mon_a)
        d.get("B", mon_b_r, local_mon_b)
    except Exception as e:
        print(f"WARN downloading {label}: {e}")

    parsed = {}
    if local_res.exists() and local_res.read_text(encoding="utf-8").strip():
        parsed = json.loads(local_res.read_text(encoding="utf-8").strip().splitlines()[-1])

    skip_sec = min(est_connect_sec + 5, max(5, hold_sec // 4))
    enriched = {
        "label": label,
        "cmd": cmd,
        "target_conns": n_conns,
        "hold_sec": hold_sec,
        "hb_sec": hb_sec,
        "boxbench": parsed,
        "monitor_a": summarize_mon(local_mon_a, skip_head_sec=skip_sec),
        "monitor_b": summarize_mon(local_mon_b, skip_head_sec=skip_sec),
        "mid_steady_jvm_snapshot": mid_stats,
        "post_close_status": post_close.strip(),
        "jfr_top_hotspots": jfr_summary,
    }
    (RAW_DIR / f"{label}_summary.json").write_text(json.dumps(enriched, indent=2, ensure_ascii=False), encoding="utf-8")
    mb = enriched["monitor_b"]
    print(
        f"  => {label}: conn_ok={parsed.get('conn_ok')}/{n_conns} alive={parsed.get('alive_at_end')} "
        f"closed={parsed.get('conn_closed')} rate={parsed.get('connect_rate', 0):.0f}/s "
        f"hb_ok={parsed.get('hb_success_rate', 0)*100:.2f}% | "
        f"B_cpu_avg={mb.get('cpu_avg')}% p95={mb.get('cpu_p95')}% | "
        f"s1_ch={mb.get('server1_channels_max')} s2_ch={mb.get('server2_channels_max')} "
        f"s1_rss={mb.get('server1_rss_mb_max')}MB s2_rss={mb.get('server2_rss_mb_max')}MB"
    )
    return enriched


def run_drain_experiment(d: DualSSH, label: str, n_conns: int, signal_kind: str = "SIGTERM", dur_sec: int = 45, qps: int = 200):
    cached = load_if_done(label)
    if cached:
        return cached
    print(f"\n==================== TOPIC3 {signal_kind}: {label} (n={n_conns}) ====================")
    out_r = f"/opt/boxbench/results/t3_{label}.jsonl"
    mon_b_r = f"/opt/boxim/logs/mon_b_t3_{label}.jsonl"

    # Ensure both server1 & server2 are UP and healthy
    d.exec("B", "bash /opt/boxim/manage_server_b.sh status", timeout=20, check=False)
    d.exec("B", f"rm -f {mon_b_r}; nohup python3 /opt/boxim/monitor_server.py --role business --out {mon_b_r} --interval 1 >/dev/null 2>&1 & echo $! > /tmp/mon_b.pid", timeout=15)

    bind_flag = "-bindports" if n_conns >= 20000 else ""
    sync_flag = "-sync-recover=true" if signal_kind == "SIGKILL" else "-sync-recover=false"
    cmd = (
        f"ulimit -n 1048576 || true; "
        f"/opt/boxbench/boxbench/boxbench -mode drain -http {HTTP_BASE} -ws {WS_10_PORTS} "
        f"-from 1 -to {n_conns} -rate 3500 -d {dur_sec}s -qps {qps} -drain 20s "
        f"-drain-match :887 -probe-after-drain=true {sync_flag} {bind_flag} "
        f"-label {label} -out {out_r}"
    )
    print(f"[A] CMD: {cmd}")
    d.exec("A", f"rm -f {out_r}; nohup bash -c '{cmd}' > /tmp/t3_{label}.log 2>&1 & echo $! > /tmp/t3.pid", timeout=15)

    # Wait until boxbench prints DRAIN_READY (all connections established & active sending started)
    for _ in range(90):
        _, lg, _ = d.exec("A", f"grep -c DRAIN_READY /tmp/t3_{label}.log || true", timeout=10, check=False)
        if lg.strip().isdigit() and int(lg.strip()) > 0:
            break
        time.sleep(1)
    # Let steady traffic flow for 8s before sending SIGTERM / SIGKILL to server1
    time.sleep(8)

    t_sig = time.time()
    if signal_kind == "SIGTERM":
        print(f"  [B] Sending real SIGTERM to server1...")
        d.exec("B", "bash /opt/boxim/manage_server_b.sh stop server1", timeout=60)
    else:
        print(f"  [B] Sending real SIGKILL (-9) to server1...")
        d.exec("B", "bash /opt/boxim/manage_server_b.sh kill9 server1", timeout=20)
    exit_ms = round((time.time() - t_sig) * 1000, 1)
    print(f"  [B] server1 {signal_kind} exit took {exit_ms} ms")

    # Wait for boxbench drain + probe + sync-recover to complete
    d.exec("A", "while kill -0 $(cat /tmp/t3.pid) 2>/dev/null; do sleep 1; done", timeout=180, check=False)
    d.exec("B", "kill $(cat /tmp/mon_b.pid) 2>/dev/null || true", timeout=10, check=False)

    # Bring server1 back UP for the next test
    d.exec("B", 'SERVER_HEAP="-Xms2560m -Xmx2560m" bash /opt/boxim/manage_server_b.sh start server1', timeout=90)

    local_res = RAW_DIR / f"{label}.jsonl"
    local_mon_b = RAW_DIR / f"mon_b_{label}.jsonl"
    try:
        d.get("A", out_r, local_res)
        d.get("B", mon_b_r, local_mon_b)
    except Exception as e:
        print(f"WARN downloading {label}: {e}")

    parsed = json.loads(local_res.read_text(encoding="utf-8").strip().splitlines()[-1]) if local_res.exists() else {}
    # Compute unavailable window from per-second timeline (consecutive seconds with recv==0 after signal)
    tl = parsed.get("timeline", [])
    zero_recv_secs = sum(1 for row in tl if row.get("sec", 0) >= 8 and row.get("recv", 0) == 0)

    enriched = {
        "label": label,
        "signal": signal_kind,
        "n_conns": n_conns,
        "cmd": cmd,
        "sig_to_exit_ms": exit_ms,
        "unavailable_zero_recv_secs": zero_recv_secs,
        "boxbench": parsed,
        "monitor_b": summarize_mon(local_mon_b, skip_head_sec=5),
    }
    (RAW_DIR / f"{label}_summary.json").write_text(json.dumps(enriched, indent=2, ensure_ascii=False), encoding="utf-8")
    print(
        f"  => {label}: target={parsed.get('target_on_drain_node')} reconn_ok={parsed.get('reconnect_ok')} "
        f"fail={parsed.get('reconnect_fail')} probe={parsed.get('probe_verified_recv')}/{parsed.get('probe_sent')} "
        f"reconn_p99={parsed.get('reconnect_latency', {}).get('p99_ms', 0):.1f}ms "
        f"loss_rt={parsed.get('loss_realtime')} dup={parsed.get('dup_recv')} ooo={parsed.get('out_of_order_recv')} "
        f"final_comp={parsed.get('final_completeness', 0)*100:.2f}% exit={exit_ms}ms"
    )
    return enriched


def run_mixed_load(d: DualSSH, label: str, n_conns: int, active_ratio: float, hold_sec: int = 60, qps: int = 0):
    cached = load_if_done(label)
    if cached:
        return cached
    print(f"\n==================== TOPIC3 MIXED: {label} (n={n_conns}, active={active_ratio*100:.0f}%) ====================")
    out_r = f"/opt/boxbench/results/t3_{label}.jsonl"
    mon_b_r = f"/opt/boxim/logs/mon_b_t3_{label}.jsonl"
    d.exec("B", f"rm -f {mon_b_r}; nohup python3 /opt/boxim/monitor_server.py --role business --out {mon_b_r} --interval 1 >/dev/null 2>&1 & echo $! > /tmp/mon_b.pid", timeout=15)
    bind_flag = "-bindports" if n_conns >= 20000 else ""
    qps_flag = f"-qps {qps}" if qps > 0 else ""
    cmd = (
        f"ulimit -n 1048576 || true; "
        f"/opt/boxbench/boxbench/boxbench -mode mixed -http {HTTP_BASE} -ws {WS_10_PORTS} "
        f"-from 1 -to {n_conns} -rate 3500 -hold {hold_sec}s -hb 20s "
        f"-active-ratio {active_ratio} -churn-rate 5 {qps_flag} {bind_flag} "
        f"-label {label} -out {out_r}"
    )
    print(f"[A] CMD: {cmd}")
    d.exec("A", f"rm -f {out_r}; {cmd}", timeout=max(300, hold_sec + n_conns // 1500 + 120), check=False)
    d.exec("B", "kill $(cat /tmp/mon_b.pid) 2>/dev/null || true", timeout=10, check=False)
    local_res = RAW_DIR / f"{label}.jsonl"
    local_mon_b = RAW_DIR / f"mon_b_{label}.jsonl"
    try:
        d.get("A", out_r, local_res)
        d.get("B", mon_b_r, local_mon_b)
    except Exception as e:
        print(f"WARN downloading {label}: {e}")
    parsed = json.loads(local_res.read_text(encoding="utf-8").strip().splitlines()[-1]) if local_res.exists() else {}
    enriched = {
        "label": label, "cmd": cmd, "n_conns": n_conns, "active_ratio": active_ratio,
        "boxbench": parsed, "monitor_b": summarize_mon(local_mon_b, skip_head_sec=10),
    }
    (RAW_DIR / f"{label}_summary.json").write_text(json.dumps(enriched, indent=2, ensure_ascii=False), encoding="utf-8")
    print(
        f"  => {label}: conn={parsed.get('conn_ok')} send_qps={parsed.get('send_qps', 0):.1f}/s "
        f"e2e_p99={parsed.get('e2e_latency', {}).get('p99_ms', 0):.1f}ms loss={parsed.get('loss')} "
        f"B_cpu_avg={enriched['monitor_b'].get('cpu_avg')}%"
    )
    return enriched


def main():
    d = DualSSH()
    all_res = {"stepped_conn": [], "heartbeat_ablation": [], "graceful_drain": [], "mixed_load": []}
    try:
        # ---------- P0.2: Heartbeat CPU Optimization Ablation A / B / C / D (run first while clean!) ----------
        # Use hb=5s so 10k -> 2k hb/s, 50k -> 10k hb/s, 100k -> 20k hb/s for crystal-clear CPU & JFR comparison!
        hb_configs = [
            ("A_nio_normal_hb", {
                "RATE_LIMIT": "false", "WS_USE_EPOLL": "false", "WS_SHARE_CODEC": "false",
                "WS_FRESH_MAPPER": "true", "WS_PRE_ENCODED_HB": "false",
                "SERVER_HEAP": '"-Xms2560m -Xmx2560m"', "PLATFORM_HEAP": '"-Xms1g -Xmx1g"',
            }),
            ("B_epoll_only", {
                "RATE_LIMIT": "false", "WS_USE_EPOLL": "true", "WS_SHARE_CODEC": "false",
                "WS_FRESH_MAPPER": "true", "WS_PRE_ENCODED_HB": "false",
                "SERVER_HEAP": '"-Xms2560m -Xmx2560m"', "PLATFORM_HEAP": '"-Xms1g -Xmx1g"',
            }),
            ("C_epoll_shared_codec", {
                "RATE_LIMIT": "false", "WS_USE_EPOLL": "true", "WS_SHARE_CODEC": "true",
                "WS_FRESH_MAPPER": "false", "WS_PRE_ENCODED_HB": "false",
                "SERVER_HEAP": '"-Xms2560m -Xmx2560m"', "PLATFORM_HEAP": '"-Xms1g -Xmx1g"',
            }),
            ("D_epoll_shared_preencoded_hb", {
                "RATE_LIMIT": "false", "WS_USE_EPOLL": "true", "WS_SHARE_CODEC": "true",
                "WS_FRESH_MAPPER": "false", "WS_PRE_ENCODED_HB": "true",
                "SERVER_HEAP": '"-Xms2560m -Xmx2560m"', "PLATFORM_HEAP": '"-Xms1g -Xmx1g"',
            }),
        ]
        for tag, env in hb_configs:
            need_any = any(load_if_done(f"hb_{tag}_{n_c}") is None for n_c in (10000, 50000, 100000))
            if need_any:
                configure_server_b(d, env, reset_state=False)
            for n_c in (10000, 50000, 100000):
                want_jfr = (n_c == 50000 and tag in ("A_nio_normal_hb", "D_epoll_shared_preencoded_hb"))
                r = run_conn_step(d, f"hb_{tag}_{n_c}", n_c, hold_sec=45, hb_sec=5, conn_rate=4000, capture_jfr=want_jfr)
                all_res["heartbeat_ablation"].append(r)
                if r["boxbench"].get("conn_ok", 0) < n_c * 0.90:
                    print(f"  [HB] Stopping higher tier for {tag} (conn_ok={r['boxbench'].get('conn_ok')}/{n_c})")
                    break

        # ---------- P0.3: Dual im-server SmartLifecycle SIGTERM Graceful Migration + SIGKILL ----------
        # Server B is already in full optimized D config!
        for n_c, qps_val in ((1000, 200), (10000, 200), (50000, 200)):
            all_res["graceful_drain"].append(
                run_drain_experiment(d, f"drain_SIGTERM_{n_c}", n_c, signal_kind="SIGTERM", dur_sec=45, qps=qps_val)
            )
        all_res["graceful_drain"].append(
            run_drain_experiment(d, "crash_SIGKILL_10000", 10000, signal_kind="SIGKILL", dur_sec=45, qps=200)
        )

        # ---------- P1.4: Active Mixed Load (10k x 1/5/10%, 50k x 1/5/10%, 100k x 1/5%) ----------
        for n_c, ratios in ((10000, [0.01, 0.05, 0.10]), (50000, [0.01, 0.05, 0.10]), (100000, [0.01, 0.05])):
            for ratio in ratios:
                all_res["mixed_load"].append(
                    run_mixed_load(d, f"mixed_{n_c}_act{int(ratio*100)}pct", n_c, ratio, hold_sec=45, qps=500 if ratio <= 0.05 else 1000)
                )

        # ---------- P0.1: Stepped Real WebSocket Connections (100 -> 1k -> 5k -> 10k -> 50k -> 100k -> 200k -> 300k + 15-min soak!) ----------
        configure_server_b(d, {
            "RATE_LIMIT": "false", "WS_USE_EPOLL": "true", "WS_SHARE_CODEC": "true",
            "WS_FRESH_MAPPER": "false", "WS_PRE_ENCODED_HB": "true",
            "SERVER_HEAP": '"-Xms2800m -Xmx2800m"', "PLATFORM_HEAP": '"-Xms1g -Xmx1g"',
        }, reset_state=False)

        max_sustainable = 100000
        for n_c in (100, 1000, 5000, 10000, 50000, 100000, 200000, 300000):
            # 3-minute steady hold per step as specified!
            r = run_conn_step(d, f"step_{n_c}_3min", n_c, hold_sec=180, hb_sec=20, conn_rate=4000)
            all_res["stepped_conn"].append(r)
            ok = r["boxbench"].get("conn_ok", 0)
            alive = r["boxbench"].get("alive_at_end", 0)
            mem_used = r["monitor_b"].get("mem_used_mb_max", 0)
            if ok >= n_c * 0.99 and alive >= n_c * 0.99:
                max_sustainable = n_c
                # Safety guard before jumping to 300k if Server B RAM > 13.8 GB (of 15.1 GB)
                if n_c >= 200000 and mem_used > 13800:
                    print(f"  [STEP] RAM headroom tight at {n_c} ({mem_used}MB / 15100MB); capping max_sustainable={max_sustainable}")
                    break
            else:
                print(f"  [STEP] Reached capacity limit at {n_c} (ok={ok}, alive={alive}); max_sustainable={max_sustainable}")
                break

        # 15-minute (900s) stability soak at maximum sustainable scale!
        print(f"\n[SOAK] Running 15-minute (900s) stability soak at max_sustainable={max_sustainable} connections!")
        soak_r = run_conn_step(d, f"soak_15min_{max_sustainable}", max_sustainable, hold_sec=900, hb_sec=20, conn_rate=4000)
        all_res["soak_15min"] = soak_r

        (RAW_DIR / "topic3_all_summaries.json").write_text(json.dumps(all_res, indent=2, ensure_ascii=False), encoding="utf-8")
        print(f"\nTOPIC 3 COMPLETE! Saved to {RAW_DIR}")
    finally:
        d.close()


if __name__ == "__main__":
    main()
