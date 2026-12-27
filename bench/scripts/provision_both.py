#!/usr/bin/env python3
"""
Provision both Server A and Server B in parallel (sysctl, limits, Docker/JDK17/Nginx/Go/Node,
iperf3 private VPC benchmark, and disk dd throughput).
"""
import concurrent.futures
import json
import os
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "bench" / "scripts"))
import ssh_helper  # noqa: E402


def run_setup(alias: str, local_script: Path, remote_script: str):
    t0 = time.time()
    ssh = ssh_helper.open_ssh(alias, timeout=30)
    try:
        sftp = ssh.open_sftp()
        raw = local_script.read_bytes().replace(b"\r\n", b"\n")
        with sftp.open(remote_script, "wb") as f:
            f.write(raw)
        sftp.close()
        _, stdout, stderr = ssh.exec_command(f"bash {remote_script}", timeout=600)
        out = stdout.read().decode("utf-8", errors="replace")
        err = stderr.read().decode("utf-8", errors="replace")
        rc = stdout.channel.recv_exit_status()
        print(f"=== [{alias}] setup finished rc={rc} in {time.time()-t0:.1f}s ===")
        for line in out.strip().splitlines()[-12:]:
            print(f"  [{alias}] {line}")
        if rc != 0:
            print(f"  [{alias}] STDERR: {err[-1000:]}")
            raise RuntimeError(f"Setup {alias} failed rc={rc}")
    finally:
        ssh.close()


def main():
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as ex:
        fa = ex.submit(run_setup, "A", ROOT / "bench/deploy/setup_server_a.sh", "/tmp/setup_server_a.sh")
        fb = ex.submit(run_setup, "B", ROOT / "bench/deploy/setup_server_b.sh", "/tmp/setup_server_b.sh")
        fa.result()
        fb.result()

    b_priv = os.environ.get("BENCH_SERVER_B_PRIVATE_IP") or ssh_helper._resolve_servers()["B"][1]
    print(f"Testing private VPC ping & iperf3 A -> B ({b_priv})...")
    ssh_b = ssh_helper.open_ssh("B", timeout=30)
    ssh_a = ssh_helper.open_ssh("A", timeout=30)
    try:
        ssh_b.exec_command("pkill iperf3 2>/dev/null || true; nohup iperf3 -s -B " + b_priv + " >/tmp/iperf3.log 2>&1 &")
        time.sleep(1.5)
        _, out_ping, _ = ssh_a.exec_command(f"ping -c 10 -i 0.2 {b_priv}", timeout=30)
        ping_txt = out_ping.read().decode("utf-8", "replace")
        print(ping_txt.strip().splitlines()[-2:])
        _, out_fwd, _ = ssh_a.exec_command(f"iperf3 -c {b_priv} -P 4 -t 5 -J", timeout=30)
        fwd_json = out_fwd.read().decode("utf-8", "replace")
        _, out_rev, _ = ssh_a.exec_command(f"iperf3 -c {b_priv} -P 4 -t 5 -R -J", timeout=30)
        rev_json = out_rev.read().decode("utf-8", "replace")
        ssh_b.exec_command("pkill iperf3 2>/dev/null || true")

        out_dir = ROOT / "bench/raw-results/p2"
        out_dir.mkdir(parents=True, exist_ok=True)
        (out_dir / "iperf_fwd.json").write_text(fwd_json, encoding="utf-8")
        (out_dir / "iperf_rev.json").write_text(rev_json, encoding="utf-8")
        fwd = json.loads(fwd_json)["end"]["sum_received"]["bits_per_second"] / 1e9
        rev = json.loads(rev_json)["end"]["sum_received"]["bits_per_second"] / 1e9
        print(f"Private VPC iperf3: A->B {fwd:.2f} Gbps | B->A {rev:.2f} Gbps")
        (out_dir / "network_env.json").write_text(json.dumps({
            "ping_summary": ping_txt.strip().splitlines()[-2:],
            "iperf_fwd_gbps": round(fwd, 3),
            "iperf_rev_gbps": round(rev, 3),
        }, indent=2, ensure_ascii=False), encoding="utf-8")
    finally:
        ssh_a.close()
        ssh_b.close()


if __name__ == "__main__":
    main()
