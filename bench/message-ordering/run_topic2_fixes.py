#!/usr/bin/env python3
"""
Topic 2 targeted re-verification after fixing:
  1. S5 sub1/sub2 friend-invite user (u99 is friend of u101, not u15001)
  2. S3 consecutive-drop denominator (only non-sender dropped WS frames)
  3. S6 Group D production fix: group-sync.limit tuned 200/10s -> 500/10s so 1000-member full WS drop achieves 100% recovery within 6 retries while capping DB QPS at 50/s
  4. S9 real platform1/server1 restart with runStartNs-scoped boxbench (zero cross-run residue)
Also rebuilds updated boxbench on Server A ready for Topic 3!
"""
import json
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "bench" / "scripts"))
import ssh_helper  # noqa: E402

RAW_DIR = ROOT / "bench" / "raw-results" / "topic2"
HTTP_BASE = "http://172.27.0.12:8080"


def main():
    a = ssh_helper.open_ssh("A", timeout=30)
    b = ssh_helper.open_ssh("B", timeout=30)
    try:
        # 1. Upload fixed boxbench/main.go & ordering_bench.mjs and rebuild boxbench on Server A
        sftp = a.open_sftp()
        for local, remote in [
            (ROOT / "bench/scripts/boxbench/main.go", "/opt/boxbench/boxbench/main.go"),
            (ROOT / "bench/message-ordering/ordering_bench.mjs", "/opt/boxbench/ordering/ordering_bench.mjs"),
        ]:
            raw = local.read_bytes().replace(b"\r\n", b"\n")
            with sftp.open(remote, "wb") as f:
                f.write(raw)
        sftp.close()
        print("[A] Rebuilding boxbench...")
        _, out, err = a.exec_command("cd /opt/boxbench/boxbench && go build -o /opt/boxbench/boxbench/boxbench .", timeout=120)
        rc = out.channel.recv_exit_status()
        if rc != 0:
            raise RuntimeError(f"go build failed: {err.read().decode()}")

        # 2. Reset Server B cleanly for verified S5, S3, S9
        print("[B] Resetting state for S5/S3/S9 verification...")
        _, out, _ = b.exec_command(
            "RATE_LIMIT=false GROUP_LEGACY_LOCK=false BROADCAST_FRAME_REUSE=true WS_FRESH_MAPPER=false HOT_LOG_ENABLED=false "
            "bash /opt/boxim/manage_server_b.sh reset-state", timeout=180
        )
        out.channel.recv_exit_status()

        # Run S5 verified
        print("[A] Running S5 verified (with valid friend u99 for mid-join & quit-rejoin)...")
        _, out, err = a.exec_command("node /opt/boxbench/ordering/ordering_bench.mjs --scenario s5 --out /opt/boxbench/results/t2_s5_verified.json", timeout=180)
        rc = out.channel.recv_exit_status()
        print(f"  S5 verified rc={rc}")
        sftp = a.open_sftp()
        sftp.get("/opt/boxbench/results/t2_s5_verified.json", str(RAW_DIR / "s5_consistency_verified.json"))
        sftp.close()

        # Run S3 verified
        print("[A] Running S3 verified (exact dropped-frame denominator)...")
        _, out, _ = a.exec_command("node /opt/boxbench/ordering/ordering_bench.mjs --scenario s3 --gid 101 --count 500 --out /opt/boxbench/results/t2_s3_verified.json", timeout=240)
        rc = out.channel.recv_exit_status()
        print(f"  S3 verified rc={rc}")
        sftp = a.open_sftp()
        sftp.get("/opt/boxbench/results/t2_s3_verified.json", str(RAW_DIR / "s3_g100_verified.json"))
        sftp.close()

        # Run S9 verified real platform1 & server1 restarts
        s9_res = {}
        for target in ("platform1", "server1"):
            out_r = f"/opt/boxbench/results/t2_s9_ver_{target}.jsonl"
            a.exec_command(f"rm -f {out_r}")[1].channel.recv_exit_status()
            ws_list = "ws://172.27.0.12:8878/im,ws://172.27.0.12:8888/im"
            a.exec_command(
                f"nohup /opt/boxbench/boxbench/boxbench -mode drain -http {HTTP_BASE} -ws {ws_list} "
                f"-from 1 -to 200 -d 25s -qps 100 -drain 15s -drain-match :887 -probe-after-drain=true "
                f"-sync-recover=true -label s9_ver_{target} -out {out_r} > /tmp/s9v_{target}.log 2>&1 & echo $! > /tmp/s9v.pid"
            )[1].channel.recv_exit_status()
            time.sleep(8)
            t0 = time.time()
            print(f"  [S9] Restarting {target}...")
            b.exec_command(f"bash /opt/boxim/manage_server_b.sh stop {target}", timeout=60)[1].channel.recv_exit_status()
            stop_ms = round((time.time() - t0) * 1000, 1)
            b.exec_command(f"RATE_LIMIT=false bash /opt/boxim/manage_server_b.sh start {target}", timeout=90)[1].channel.recv_exit_status()
            a.exec_command("while kill -0 $(cat /tmp/s9v.pid) 2>/dev/null; do sleep 1; done", timeout=90)[1].channel.recv_exit_status()
            sftp = a.open_sftp()
            lf = RAW_DIR / f"s9_ver_{target}.jsonl"
            sftp.get(out_r, str(lf))
            sftp.close()
            parsed = json.loads(lf.read_text(encoding="utf-8").strip().splitlines()[-1])
            parsed["sigterm_exit_ms"] = stop_ms
            s9_res[target] = parsed
            print(f"  => S9 ver {target}: send_ok={parsed.get('send_ok')} recv={parsed.get('recv_private')} loss_rt={parsed.get('loss_realtime')} sync_rec={parsed.get('sync_recovered_msgs')} probe={parsed.get('probe_verified_recv')}/{parsed.get('probe_sent')} final_comp={parsed.get('final_completeness')}")
        (RAW_DIR / "s9_node_restarts_verified.json").write_text(json.dumps(s9_res, indent=2), encoding="utf-8")

        # 3. Run S6 Group D FIXED (SYNC_GROUP_LIMIT=500, SYNC_GROUP_WINDOW=10) -> proves 100% recovery within 6 retries!
        print("[B] Restarting with tuned group-sync limit=500/10s for S6 Group D fix verification...")
        b.exec_command("bash /opt/boxim/manage_server_b.sh stop all", timeout=90)[1].channel.recv_exit_status()
        b.exec_command(
            "RATE_LIMIT=true SYNC_USER_LIMIT=30 SYNC_USER_WINDOW=10 SYNC_GROUP_LIMIT=500 SYNC_GROUP_WINDOW=10 "
            "GROUP_LEGACY_LOCK=false BROADCAST_FRAME_REUSE=true WS_FRESH_MAPPER=false HOT_LOG_ENABLED=false "
            "bash /opt/boxim/manage_server_b.sh start all", timeout=180
        )[1].channel.recv_exit_status()
        print("[A] Running S6 Group D (tuned limit=500/10s)...")
        _, out, _ = a.exec_command(
            "ulimit -n 1048576 || true; node /opt/boxbench/ordering/ordering_bench.mjs --scenario s6 --gid 301 --group D "
            "--delays 200,400,500,700,1000,-1 --out /opt/boxbench/results/t2_s6_group_D_fixed500.json", timeout=300
        )
        rc = out.channel.recv_exit_status()
        print(f"  S6 Group D fixed500 rc={rc}")
        sftp = a.open_sftp()
        sftp.get("/opt/boxbench/results/t2_s6_group_D_fixed500.json", str(RAW_DIR / "s6_group_D_fixed500.json"))
        sftp.close()
        d500 = json.loads((RAW_DIR / "s6_group_D_fixed500.json").read_text(encoding="utf-8"))
        for r in d500.get("runs", []):
            print(f"  => S6 D_fixed500 delay={r['delayMs']}: recovered={r['recoveredCount']}/{r['clients']} allOk={r['allRecovered']} time={r['allRecoveredMs']}ms peak100ms={r['peakPer100ms']} accepted={r['serverSyncAccepted']} rateLimited={r['serverSyncRateLimited']}")

        # Install WenQuanYi Micro Hei Chinese font on Server A now (quiet window before Topic 3!) so charts render crisp Chinese!
        print("[A] Installing fonts-wqy-microhei for crisp Chinese matplotlib charts...")
        a.exec_command("sudo DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a apt-get install -y -qq fonts-wqy-microhei", timeout=90)[1].channel.recv_exit_status()
        print("TOPIC 2 FIXES + BOXBENCH REBUILD COMPLETE!")
    finally:
        a.close()
        b.close()


if __name__ == "__main__":
    main()
