#!/usr/bin/env python3
"""
Clean up benchmark transient messages, Redis cache, and temporary loadgen processes
WITHOUT destroying/stopping cloud servers or removing saved raw results.
"""
import argparse
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "bench" / "scripts"))
import ssh_helper  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--stop-services", action="store_true", help="Also stop im-platform and im-server processes on Server B")
    ap.add_argument("--reset-db", action="store_true", help="Truncate benchmark message tables and flush Redis on Server B")
    args = ap.parse_args()

    a = ssh_helper.open_ssh("A", timeout=20)
    b = ssh_helper.open_ssh("B", timeout=20)
    try:
        print("[A] Stopping any lingering benchmark loadgens/monitors...")
        a.exec_command("pkill -f boxbench || true; pkill -f ordering_bench || true; pkill -f monitor_server || true")[1].channel.recv_exit_status()
        print("[B] Stopping any lingering monitor...")
        b.exec_command("pkill -f monitor_server || true")[1].channel.recv_exit_status()

        if args.reset_db:
            print("[B] Resetting benchmark message tables & Redis...")
            _, out, _ = b.exec_command("bash /opt/boxim/manage_server_b.sh reset-state", timeout=180)
            print(out.read().decode("utf-8", "replace"))
        elif args.stop_services:
            print("[B] Stopping dual im-platform & dual im-server...")
            _, out, _ = b.exec_command("bash /opt/boxim/manage_server_b.sh stop all", timeout=90)
            print(out.read().decode("utf-8", "replace"))
        print("Cleanup completed (cloud servers left running as required).")
    finally:
        a.close()
        b.close()


if __name__ == "__main__":
    main()
