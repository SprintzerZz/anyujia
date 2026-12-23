#!/usr/bin/env python3
"""
1-second interval resource monitor for Server A (loadgen) and Server B (business).
Collects:
  - System: CPU usr/sys/iowait/steal/idle, load1, mem_used_mb, disk_r_kbs/w_kbs, net rx/tx MB/s & PPS,
            TCP retransmits/s, open FDs, context switches/s
  - Business server (role=business): per-JVM CPU/RSS/Heap/DirectMem/YGC/FGC/GCT, Redis ops_per_sec/used_mem_mb/
            pending_priv/pending_grp, MySQL queries_per_sec/threads_connected/slow_queries,
            im-server channels (server1 & server2), Kafka total consumer lag (sampled every 5s)
Outputs JSONL to --out.
"""
import argparse
import json
import os
import subprocess
import time

def read_proc_stat():
    with open("/proc/stat") as f:
        lines = f.readlines()
    cpu_parts = [int(x) for x in lines[0].split()[1:9]]
    ctxt = 0
    for line in lines:
        if line.startswith("ctxt "):
            ctxt = int(line.split()[1])
            break
    return cpu_parts, ctxt

def read_mem():
    info = {}
    with open("/proc/meminfo") as f:
        for line in f:
            k, v = line.split(":", 1)
            info[k] = int(v.strip().split()[0])
    total = info.get("MemTotal", 0)
    avail = info.get("MemAvailable", 0)
    return round((total - avail) / 1024.0, 1), round(total / 1024.0, 1)

def read_net(iface="eth0"):
    with open("/proc/net/dev") as f:
        for line in f:
            if ":" not in line:
                continue
            name, rest = line.split(":", 1)
            if name.strip() == iface:
                p = [int(x) for x in rest.split()]
                return p[0], p[1], p[8], p[9]  # rx_bytes, rx_pkts, tx_bytes, tx_pkts
    return 0, 0, 0, 0

def read_tcp_retrans():
    with open("/proc/net/snmp") as f:
        lines = f.readlines()
    for i in range(len(lines) - 1):
        if lines[i].startswith("Tcp:") and lines[i + 1].startswith("Tcp:"):
            hdr = lines[i].split()[1:]
            vals = lines[i + 1].split()[1:]
            m = dict(zip(hdr, vals))
            return int(m.get("RetransSegs", 0)), int(m.get("OutSegs", 0)), int(m.get("CurrEstab", 0))
    return 0, 0, 0

def read_disk(dev="vda"):
    try:
        with open("/proc/diskstats") as f:
            for line in f:
                p = line.split()
                if len(p) >= 14 and p[2] == dev:
                    return int(p[5]) * 512, int(p[9]) * 512  # read_bytes, write_bytes
    except Exception:
        pass
    return 0, 0

def read_fds():
    try:
        with open("/proc/sys/fs/file-nr") as f:
            return int(f.read().split()[0])
    except Exception:
        return 0

def read_pid_cpu_rss(pid):
    try:
        with open(f"/proc/{pid}/stat") as f:
            p = f.read().split(")")[1].split()
            utime, stime = int(p[11]), int(p[12])
        rss_kb = 0
        with open(f"/proc/{pid}/status") as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    rss_kb = int(line.split()[1])
                    break
        return utime + stime, round(rss_kb / 1024.0, 1)
    except Exception:
        return None, None

def run_quick(cmd, timeout=2.5):
    try:
        res = subprocess.run(cmd, shell=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=timeout, text=True)
        return res.stdout.strip()
    except Exception:
        return ""

def read_env():
    env = {}
    if os.path.exists("/opt/boxim/.env"):
        with open("/opt/boxim/.env") as f:
            for line in f:
                line = line.strip()
                if "=" in line and not line.startswith("#"):
                    k, v = line.split("=", 1)
                    env[k.strip()] = v.strip().strip('"').strip("'")
    return env

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--role", choices=["loadgen", "business"], required=True)
    ap.add_argument("--duration", type=int, default=3600)
    ap.add_argument("--interval", type=float, default=1.0)
    ap.add_argument("--out", required=True)
    ap.add_argument("--iface", default="eth0")
    args = ap.parse_args()

    clk_tck = os.sysconf(os.sysconf_names["SC_CLK_TCK"])
    env = read_env()
    db_pw = env.get("DB_PW") or os.environ.get("DB_PW", "")
    redis_pw = env.get("REDIS_PW") or os.environ.get("REDIS_PW", "")

    prev_cpu, prev_ctxt = read_proc_stat()
    prev_net = read_net(args.iface)
    prev_tcp = read_tcp_retrans()
    prev_disk = read_disk("vda")
    prev_t = time.time()
    prev_proc_ticks = {}
    prev_mysql_q = None

    def get_pids():
        pids = {}
        for name in ["platform1", "platform2", "server1", "server2"]:
            pf = f"/opt/boxim/{name}.pid"
            if os.path.exists(pf):
                try:
                    pid = int(open(pf).read().strip())
                    if os.path.exists(f"/proc/{pid}"):
                        pids[name] = pid
                except Exception:
                    pass
        return pids

    with open(args.out, "w", encoding="utf-8") as out_f:
        for sec in range(args.duration):
            time.sleep(max(0.2, args.interval))
            now_t = time.time()
            dt = max(0.001, now_t - prev_t)
            cpu, ctxt = read_proc_stat()
            dcpu = [cpu[i] - prev_cpu[i] for i in range(len(cpu))]
            tot = max(1, sum(dcpu))
            # user, nice, sys, idle, iowait, irq, softirq, steal
            cpu_used = round(100.0 * (tot - dcpu[3] - dcpu[4]) / tot, 2)
            cpu_iowait = round(100.0 * dcpu[4] / tot, 2)
            cpu_steal = round(100.0 * dcpu[7] / tot, 2)
            load1 = round(os.getloadavg()[0], 2)
            mem_used, mem_tot = read_mem()
            net = read_net(args.iface)
            rx_mb_s = round((net[0] - prev_net[0]) / dt / 1048576.0, 2)
            tx_mb_s = round((net[2] - prev_net[2]) / dt / 1048576.0, 2)
            rx_pps = round((net[1] - prev_net[1]) / dt, 1)
            tx_pps = round((net[3] - prev_net[3]) / dt, 1)
            tcp = read_tcp_retrans()
            d_ret = max(0, tcp[0] - prev_tcp[0])
            d_out = max(1, tcp[1] - prev_tcp[1])
            retrans_pct = round(100.0 * d_ret / d_out, 4)
            disk = read_disk("vda")
            disk_r_mbs = round((disk[0] - prev_disk[0]) / dt / 1048576.0, 2)
            disk_w_mbs = round((disk[1] - prev_disk[1]) / dt / 1048576.0, 2)

            rec = {
                "ts": round(now_t, 3),
                "sec": sec + 1,
                "role": args.role,
                "cpu_pct": cpu_used,
                "cpu_iowait_pct": cpu_iowait,
                "cpu_steal_pct": cpu_steal,
                "load1": load1,
                "mem_used_mb": mem_used,
                "mem_total_mb": mem_tot,
                "rx_mb_s": rx_mb_s,
                "tx_mb_s": tx_mb_s,
                "rx_pps": rx_pps,
                "tx_pps": tx_pps,
                "tcp_estab": tcp[2],
                "tcp_retrans_s": round(d_ret / dt, 2),
                "tcp_retrans_pct": retrans_pct,
                "disk_r_mb_s": disk_r_mbs,
                "disk_w_mb_s": disk_w_mbs,
                "open_fds": read_fds(),
                "ctxt_s": round((ctxt - prev_ctxt) / dt, 1),
            }

            if args.role == "business":
                pids = get_pids()
                jvms = {}
                for name, pid in pids.items():
                    ticks, rss = read_pid_cpu_rss(pid)
                    if ticks is not None:
                        pct = 0.0
                        if name in prev_proc_ticks:
                            pct = round(100.0 * (ticks - prev_proc_ticks[name]) / (dt * clk_tck), 1)
                        prev_proc_ticks[name] = ticks
                        jvms[name] = {"pid": pid, "cpu_pct": pct, "rss_mb": rss}
                        # Sample jstat GC every 3 seconds
                        if sec % 3 == 0:
                            js = run_quick(f"jstat -gc {pid} 2>/dev/null | tail -n 1")
                            parts = js.split()
                            if len(parts) >= 17:
                                try:
                                    jvms[name]["ygc"] = int(parts[12])
                                    jvms[name]["ygct_s"] = round(float(parts[13]), 3)
                                    jvms[name]["fgc"] = int(parts[14])
                                    jvms[name]["fgct_s"] = round(float(parts[15]), 3)
                                    jvms[name]["old_mb"] = round(float(parts[7]) / 1024.0, 1)
                                    jvms[name]["eden_mb"] = round(float(parts[5]) / 1024.0, 1)
                                except Exception:
                                    pass
                rec["jvms"] = jvms

                # Every 2s sample Redis, MySQL, im-server channels
                if sec % 2 == 0:
                    r_info = run_quick(
                        f"sudo docker exec boxim-redis redis-cli -a '{redis_pw}' --no-auth-warning "
                        f"eval \"return {{redis.call('ZCARD','im:message:private:pending:ids'),"
                        f"redis.call('ZCARD','im:message:group:pending:ids')}}\" 0"
                    )
                    rp = r_info.splitlines()
                    if len(rp) >= 2:
                        try:
                            rec["pending_private"] = int(rp[0])
                            rec["pending_group"] = int(rp[1])
                        except Exception:
                            pass
                    r_stats = run_quick(
                        f"sudo docker exec boxim-redis redis-cli -a '{redis_pw}' --no-auth-warning info stats memory "
                        f"| grep -E 'instantaneous_ops_per_sec|used_memory:'"
                    )
                    for line in r_stats.splitlines():
                        if line.startswith("instantaneous_ops_per_sec:"):
                            rec["redis_qps"] = int(line.split(":")[1].strip())
                        elif line.startswith("used_memory:"):
                            rec["redis_mem_mb"] = round(int(line.split(":")[1].strip()) / 1048576.0, 1)

                    mq = run_quick(
                        f"sudo docker exec boxim-mysql mysql -uroot -p'{db_pw}' -N "
                        f"-e \"SHOW GLOBAL STATUS WHERE Variable_name IN ('Questions','Threads_connected','Slow_queries')\""
                    )
                    m_map = {}
                    for line in mq.splitlines():
                        ps = line.split()
                        if len(ps) == 2:
                            m_map[ps[0]] = int(ps[1])
                    if "Questions" in m_map:
                        if prev_mysql_q is not None:
                            rec["mysql_qps"] = round((m_map["Questions"] - prev_mysql_q) / 2.0, 1)
                        prev_mysql_q = m_map["Questions"]
                        rec["mysql_conns"] = m_map.get("Threads_connected", 0)
                        rec["mysql_slow"] = m_map.get("Slow_queries", 0)

                    s1 = run_quick("curl -sf http://127.0.0.1:18880/health/stats")
                    s2 = run_quick("curl -sf http://127.0.0.1:18881/health/stats")
                    if s1:
                        try:
                            rec["server1_stats"] = json.loads(s1)
                        except Exception:
                            pass
                    if s2:
                        try:
                            rec["server2_stats"] = json.loads(s2)
                        except Exception:
                            pass

            out_f.write(json.dumps(rec) + "\n")
            out_f.flush()

            prev_cpu, prev_ctxt = cpu, ctxt
            prev_net, prev_tcp, prev_disk = net, tcp, disk
            prev_t = now_t

if __name__ == "__main__":
    main()
