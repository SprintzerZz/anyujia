#!/usr/bin/env python3
"""
Fault injection & metric inspection CLI for dual im-platform instances (Server B via VPC Nginx).
All fault injection endpoints exist ONLY when im.bench.fault.enabled=true (default false).
"""
import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "bench" / "scripts"))
import ssh_helper  # noqa: E402

HTTP_BASE = "http://172.27.0.12:8080"


def main():
    ap = argparse.ArgumentParser(description="Control Box-IM benchmark fault injection hooks on dual im-platform")
    sub = ap.add_subparsers(dest="cmd", required=True)

    p_cfg = sub.add_parser("config", help="Apply fault injection config to both platform1 & platform2")
    p_cfg.add_argument("--json", required=True, help="JSON payload for /bench/fault/config")

    sub.add_parser("reset", help="Reset all faults and metrics on both instances")
    sub.add_parser("flush", help="Trigger flushPending() on both instances")
    p_m = sub.add_parser("metrics", help="Fetch aggregated metrics from both instances")
    p_m.add_argument("--buckets", action="store_true")

    args = ap.parse_args()
    ssh = ssh_helper.open_ssh("A", timeout=20)
    try:
        if args.cmd == "config":
            payload = json.dumps(json.loads(args.json))
            cmd = (
                f"curl -sf -X POST -H 'Content-Type: application/json' -d '{payload}' {HTTP_BASE}/bench-p1/bench/fault/config; echo; "
                f"curl -sf -X POST -H 'Content-Type: application/json' -d '{payload}' {HTTP_BASE}/bench-p2/bench/fault/config; echo"
            )
        elif args.cmd == "reset":
            cmd = (
                f"curl -sf -X POST {HTTP_BASE}/bench-p1/bench/fault/reset; echo; "
                f"curl -sf -X POST {HTTP_BASE}/bench-p2/bench/fault/reset; echo"
            )
        elif args.cmd == "flush":
            cmd = (
                f"curl -sf -X POST {HTTP_BASE}/bench-p1/bench/fault/flushNow; echo; "
                f"curl -sf -X POST {HTTP_BASE}/bench-p2/bench/fault/flushNow; echo"
            )
        else:
            qs = "?buckets=true" if args.buckets else ""
            cmd = (
                f"curl -sf {HTTP_BASE}/bench-p1/bench/fault/metrics{qs}; echo; "
                f"curl -sf {HTTP_BASE}/bench-p2/bench/fault/metrics{qs}; echo"
            )
        _, out, err = ssh.exec_command(cmd, timeout=20)
        print(out.read().decode("utf-8", "replace"))
        se = err.read().decode("utf-8", "replace")
        if se.strip():
            print(se, file=sys.stderr)
    finally:
        ssh.close()


if __name__ == "__main__":
    main()
