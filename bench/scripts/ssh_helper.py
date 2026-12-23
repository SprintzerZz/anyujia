#!/usr/bin/env python3
"""
Direct SSH/SFTP helper for Box-IM dual-server benchmarking.
Auto-binds to the physical LAN/WLAN interface (bypassing Mihomo/Clash TUN 198.18.0.1 if present)
so SSH reaches Tencent Cloud public IPs reliably.
"""
import argparse
import os
import socket
import sys
import concurrent.futures

_USER_SITE = os.path.expanduser(r"~\AppData\Roaming\Python\Python313\site-packages")
if os.path.isdir(_USER_SITE) and _USER_SITE not in sys.path:
    sys.path.append(_USER_SITE)

import paramiko

def _load_hosts_env():
    env = {}
    cfg = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "config", "hosts.env")
    if os.path.isfile(cfg):
        with open(cfg, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if "=" in line and not line.startswith("#"):
                    k, v = line.split("=", 1)
                    v = v.strip().strip('"').strip("'")
                    if v and not (v.startswith("<") and v.endswith(">")):
                        env[k.strip()] = v
    return env


def _resolve_servers():
    cfg = _load_hosts_env()
    return {
        "A": (
            os.environ.get("BENCH_SERVER_A_PUBLIC_IP") or cfg.get("SERVER_A_PUBLIC_IP", ""),
            os.environ.get("BENCH_SERVER_A_PRIVATE_IP") or cfg.get("SERVER_A_PRIVATE_IP", "172.27.0.3"),
        ),
        "B": (
            os.environ.get("BENCH_SERVER_B_PUBLIC_IP") or cfg.get("SERVER_B_PUBLIC_IP", ""),
            os.environ.get("BENCH_SERVER_B_PRIVATE_IP") or cfg.get("SERVER_B_PRIVATE_IP", "172.27.0.12"),
        ),
    }


DEFAULT_SERVERS = _resolve_servers()

def detect_direct_bind_ip():
    env_ip = os.environ.get("BENCH_SSH_BIND_IP")
    if env_ip:
        return env_ip
    # Pick a non-loopback, non-198.18.* local IPv4 if available
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and not ip.startswith("198.18.") and not ip.startswith("169.254."):
                return ip
    except Exception:
        pass
    return None

def open_ssh(host_or_alias, user=None, password=None, key_path=None, timeout=15):
    servers = _resolve_servers()
    ip = servers[host_or_alias][0] if host_or_alias in servers else host_or_alias
    if not ip:
        raise RuntimeError(
            f"Missing public IP for host '{host_or_alias}'. Set BENCH_SERVER_{host_or_alias}_PUBLIC_IP or update bench/config/hosts.env."
        )
    user = user or os.environ.get("BENCH_SSH_USER", "ubuntu")
    password = password or os.environ.get("BENCH_SSH_PASS")
    key_path = key_path or os.environ.get("BENCH_SSH_KEY") or os.path.expanduser("~/.ssh/boxim_bench")
    has_key = bool(key_path and os.path.exists(key_path))
    if not password and not has_key:
        raise RuntimeError("Missing SSH credentials: set BENCH_SSH_PASS or provide an SSH key via BENCH_SSH_KEY.")
    bind_ip = detect_direct_bind_ip()

    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.settimeout(timeout)
    if bind_ip:
        try:
            sock.bind((bind_ip, 0))
        except Exception:
            pass
    sock.connect((ip, 22))
    client = paramiko.SSHClient()
    client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    try:
        client.connect(
            ip,
            username=user,
            password=password,
            key_filename=key_path if key_path and os.path.exists(key_path) else None,
            sock=sock,
            timeout=timeout,
            allow_agent=False,
            look_for_keys=False,
        )
        return client
    except Exception:
        sock.close()
        raise

def run_cmd(host, cmd, timeout=300):
    c = open_ssh(host)
    try:
        _, out, err = c.exec_command(cmd, timeout=timeout)
        rc = out.channel.recv_exit_status()
        return rc, out.read().decode("utf-8", "replace"), err.read().decode("utf-8", "replace")
    finally:
        c.close()

def upload_file(host, local_path, remote_path):
    c = open_ssh(host)
    try:
        sftp = c.open_sftp()
        # Ensure parent dir
        parent = os.path.dirname(remote_path).replace("\\", "/")
        if parent:
            c.exec_command(f"mkdir -p '{parent}'")[1].channel.recv_exit_status()
        sftp.put(local_path, remote_path)
        sftp.close()
    finally:
        c.close()

def download_file(host, remote_path, local_path):
    c = open_ssh(host)
    try:
        os.makedirs(os.path.dirname(os.path.abspath(local_path)), exist_ok=True)
        sftp = c.open_sftp()
        sftp.get(remote_path, local_path)
        sftp.close()
    finally:
        c.close()

def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="action", required=True)

    p_exec = sub.add_parser("exec")
    p_exec.add_argument("host", help="A, B, BOTH, or IP")
    p_exec.add_argument("cmd")
    p_exec.add_argument("--timeout", type=int, default=300)

    p_put = sub.add_parser("put")
    p_put.add_argument("host")
    p_put.add_argument("local")
    p_put.add_argument("remote")

    p_get = sub.add_parser("get")
    p_get.add_argument("host")
    p_get.add_argument("remote")
    p_get.add_argument("local")

    args = p.parse_args()
    if args.action == "exec":
        hosts = ["A", "B"] if args.host.upper() == "BOTH" else [args.host]
        with concurrent.futures.ThreadPoolExecutor(max_workers=len(hosts)) as ex:
            futs = {h: ex.submit(run_cmd, h, args.cmd, args.timeout) for h in hosts}
            exit_code = 0
            for h, fut in futs.items():
                rc, out, err = fut.result()
                print(f"=== [{h}] exit={rc} ===")
                if out:
                    print(out, end="" if out.endswith("\n") else "\n")
                if err:
                    print("STDERR:", err, file=sys.stderr, end="" if err.endswith("\n") else "\n")
                if rc != 0:
                    exit_code = rc
            sys.exit(exit_code)
    elif args.action == "put":
        upload_file(args.host, args.local, args.remote)
        print(f"UPLOADED {args.local} -> {args.host}:{args.remote}")
    elif args.action == "get":
        download_file(args.host, args.remote, args.local)
        print(f"DOWNLOADED {args.host}:{args.remote} -> {args.local}")

if __name__ == "__main__":
    main()
