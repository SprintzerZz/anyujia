#!/usr/bin/env python3
"""
Upload bench/scripts/generate_charts.py and local raw-results summaries (compressed tar) to Server A,
render all 14 high-DPI Chinese-font PNG charts using matplotlib + WenQuanYi Micro Hei on Server A,
and download all 14 PNGs back into docs/optimization/charts/.
"""
import io
import sys
import tarfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "bench" / "scripts"))
import ssh_helper  # noqa: E402

RAW_DIR = ROOT / "bench" / "raw-results"
CHARTS_DIR = ROOT / "docs" / "optimization" / "charts"
CHARTS_DIR.mkdir(parents=True, exist_ok=True)


def main():
    # Pack only the raw JSON / JSONL needed by generate_charts.py (very compact!)
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        for p in RAW_DIR.rglob("*"):
            if p.is_file() and p.suffix in (".json", ".jsonl"):
                tar.add(p, arcname=str(p.relative_to(RAW_DIR)).replace("\\", "/"))
    tar_bytes = buf.getvalue()
    print(f"Packed raw results tar.gz: {len(tar_bytes)/1024/1024:.2f} MB")

    ssh = ssh_helper.open_ssh("A", timeout=30)
    try:
        sftp = ssh.open_sftp()
        with sftp.open("/tmp/bench_raw.tar.gz", "wb") as f:
            f.write(tar_bytes)
        script_bytes = (ROOT / "bench/scripts/generate_charts.py").read_bytes().replace(b"\r\n", b"\n")
        with sftp.open("/opt/boxbench/scripts/generate_charts.py", "wb") as f:
            f.write(script_bytes)
        sftp.close()

        cmd = (
            "rm -rf /tmp/bench_raw /tmp/bench_charts && mkdir -p /tmp/bench_raw /tmp/bench_charts && "
            "tar -xzf /tmp/bench_raw.tar.gz -C /tmp/bench_raw && "
            "fc-cache -f >/dev/null 2>&1 || true; "
            "python3 /opt/boxbench/scripts/generate_charts.py /tmp/bench_raw /tmp/bench_charts && "
            "ls -lh /tmp/bench_charts"
        )
        _, out, err = ssh.exec_command(cmd, timeout=180)
        rc = out.channel.recv_exit_status()
        print(out.read().decode("utf-8", "replace"))
        se = err.read().decode("utf-8", "replace")
        if se.strip():
            print("STDERR:", se)
        if rc != 0:
            raise RuntimeError(f"generate_charts.py failed rc={rc}")

        sftp = ssh.open_sftp()
        files = sorted(sftp.listdir("/tmp/bench_charts"))
        for fname in files:
            if fname.endswith(".png"):
                sftp.get(f"/tmp/bench_charts/{fname}", str(CHARTS_DIR / fname))
                print(f"  downloaded -> docs/optimization/charts/{fname}")
        sftp.close()
        print(f"ALL {len(files)} CHARTS GENERATED AND DOWNLOADED TO {CHARTS_DIR}!")
    finally:
        ssh.close()


if __name__ == "__main__":
    main()
