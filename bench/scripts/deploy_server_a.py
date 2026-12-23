#!/usr/bin/env python3
"""
Deploy load generators & scripts onto Server A (<SERVER_A_PUBLIC_IP> / 172.27.0.3):
- Uploads upgraded Go boxbench, builds /opt/boxbench/boxbench/boxbench
- Uploads monitor_server.py, real im-uniapp/common/messageReorder.js, ordering_bench.mjs, smoke_test.mjs
- Installs ws npm package if needed (Node 22 has native WebSocket + fetch!)
"""
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "bench" / "scripts"))
import ssh_helper  # noqa: E402


def put_file(sftp, local: Path, remote: str, strip_cr: bool = True):
    t0 = time.time()
    if strip_cr:
        raw = local.read_bytes().replace(b"\r\n", b"\n")
        with sftp.open(remote, "wb") as f:
            f.write(raw)
    else:
        sftp.put(str(local), remote)
    print(f"  uploaded {local.relative_to(ROOT)} -> A:{remote} ({time.time()-t0:.1f}s)")


def run_a(ssh, cmd: str, timeout: int = 300, check: bool = True):
    print(f"$ [A] {cmd[:140]}{'...' if len(cmd) > 140 else ''}")
    _, stdout, stderr = ssh.exec_command(cmd, timeout=timeout)
    out = stdout.read().decode("utf-8", errors="replace")
    err = stderr.read().decode("utf-8", errors="replace")
    code = stdout.channel.recv_exit_status()
    if out.strip():
        print(out.rstrip())
    if err.strip():
        print(f"STDERR: {err.rstrip()}")
    if check and code != 0:
        raise RuntimeError(f"Server A command failed with exit={code}")
    return code, out, err


def main():
    ssh = ssh_helper.open_ssh("A", timeout=30)
    try:
        run_a(ssh, "mkdir -p /opt/boxbench/boxbench /opt/boxbench/ordering /opt/boxbench/scripts /opt/boxbench/results /opt/boxbench/logs")
        sftp = ssh.open_sftp()
        try:
            put_file(sftp, ROOT / "bench/scripts/boxbench/go.mod", "/opt/boxbench/boxbench/go.mod")
            put_file(sftp, ROOT / "bench/scripts/boxbench/main.go", "/opt/boxbench/boxbench/main.go")
            put_file(sftp, ROOT / "bench/scripts/monitor_server.py", "/opt/boxbench/scripts/monitor_server.py")
            put_file(sftp, ROOT / "im-uniapp/common/messageReorder.js", "/opt/boxbench/ordering/messageReorder.js")
            ordering_script = ROOT / "bench/message-ordering/ordering_bench.mjs"
            if ordering_script.exists():
                put_file(sftp, ordering_script, "/opt/boxbench/ordering/ordering_bench.mjs")
            smoke_script = ROOT / "bench/scripts/smoke_test.mjs"
            if smoke_script.exists():
                put_file(sftp, smoke_script, "/opt/boxbench/scripts/smoke_test.mjs")
        finally:
            sftp.close()

        print("[A] Building Go boxbench binary...")
        run_a(
            ssh,
            "cd /opt/boxbench/boxbench && GOPROXY=https://goproxy.cn,direct go mod tidy && go build -o /opt/boxbench/boxbench/boxbench . && chmod +x /opt/boxbench/scripts/monitor_server.py && ls -lh /opt/boxbench/boxbench/boxbench",
            timeout=180,
        )
        print("DEPLOY SERVER A COMPLETE!")
    finally:
        ssh.close()


if __name__ == "__main__":
    main()
