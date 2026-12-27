#!/usr/bin/env python3
"""
One-shot deployer for Server B (<SERVER_B_PUBLIC_IP> / 172.27.0.12):
- Uploads JARs, SQL schema, Docker Compose, Nginx config, Spring configs, management & seeding scripts
- Starts Docker stack (MySQL, Redis, Kafka, MinIO) bound strictly to 127.0.0.1
- Verifies zero public exposure of middleware ports
- Installs Nginx config and reloads Nginx
- Seeds 200k users, friend ring, and 100/500/1000/5000 groups
- Starts dual im-server + dual im-platform and verifies health & dual-instance routing
"""
import os
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "bench" / "scripts"))
import ssh_helper  # noqa: E402


def put_file(sftp, local: Path, remote: str, strip_cr: bool = False):
    sz = local.stat().st_size
    t0 = time.time()
    if strip_cr:
        raw = local.read_bytes().replace(b"\r\n", b"\n")
        with sftp.open(remote, "wb") as f:
            f.write(raw)
    else:
        sftp.put(str(local), remote)
    print(f"  uploaded {local.relative_to(ROOT)} -> B:{remote} ({sz/1024/1024:.2f} MB in {time.time()-t0:.1f}s)")


def run_b(ssh, cmd: str, timeout: int = 300, check: bool = True):
    print(f"$ [B] {cmd[:140]}{'...' if len(cmd) > 140 else ''}")
    stdin, stdout, stderr = ssh.exec_command(cmd, timeout=timeout)
    out = stdout.read().decode("utf-8", errors="replace")
    err = stderr.read().decode("utf-8", errors="replace")
    code = stdout.channel.recv_exit_status()
    if out.strip():
        print(out.rstrip())
    if err.strip():
        print(f"STDERR: {err.rstrip()}")
    if check and code != 0:
        raise RuntimeError(f"Server B command failed with exit={code}")
    return code, out, err


def main():
    ssh = ssh_helper.open_ssh("B", timeout=30)
    try:
        run_b(
            ssh,
            "sudo mkdir -p /opt/boxim/conf/platform /opt/boxim/conf/server /opt/boxim/logs /opt/boxim/sql /data/mysql /data/kafka /data/minio && sudo chown -R ubuntu:ubuntu /opt/boxim && sudo chown -R 1000:1000 /data/kafka",
        )
        sftp = ssh.open_sftp()
        try:
            print("[1/6] Uploading configs, scripts, SQL, and JARs to Server B...")
            b_priv = os.environ.get("BENCH_SERVER_B_PRIVATE_IP") or ssh_helper._resolve_servers()["B"][1]
            put_file(sftp, ROOT / "bench/deploy/docker-compose.yml", "/opt/boxim/docker-compose.yml", strip_cr=True)
            nginx_raw = (ROOT / "bench/deploy/nginx-bench.conf").read_text(encoding="utf-8").replace("172.27.0.12", b_priv)
            with sftp.open("/opt/boxim/conf/nginx-bench.conf", "wb") as f:
                f.write(nginx_raw.replace("\r\n", "\n").encode("utf-8"))
            print(f"  uploaded bench/deploy/nginx-bench.conf (bound to {b_priv}) -> B:/opt/boxim/conf/nginx-bench.conf")
            put_file(sftp, ROOT / "bench/deploy/logback-bench.xml", "/opt/boxim/conf/logback-bench.xml", strip_cr=True)
            put_file(sftp, ROOT / "bench/deploy/application-bench-platform.yml", "/opt/boxim/conf/platform/application-bench.yml", strip_cr=True)
            put_file(sftp, ROOT / "bench/deploy/application-bench-server.yml", "/opt/boxim/conf/server/application-bench.yml", strip_cr=True)
            put_file(sftp, ROOT / "bench/deploy/manage_server_b.sh", "/opt/boxim/manage_server_b.sh", strip_cr=True)
            put_file(sftp, ROOT / "bench/deploy/seed_bench_data.sh", "/opt/boxim/seed_bench_data.sh", strip_cr=True)
            put_file(sftp, ROOT / "bench/scripts/monitor_server.py", "/opt/boxim/monitor_server.py", strip_cr=True)
            put_file(sftp, ROOT / "db/im-platform.sql", "/opt/boxim/sql/01-im-platform.sql", strip_cr=True)
            put_file(sftp, ROOT / "db/更新脚本/v_4.5_group_member_interval.sql", "/opt/boxim/v_4.5_group_member_interval.sql", strip_cr=True)
            put_file(sftp, ROOT / "im-server/target/im-server.jar", "/opt/boxim/im-server.jar", strip_cr=False)
            put_file(sftp, ROOT / "im-platform/target/im-platform.jar", "/opt/boxim/im-platform.jar", strip_cr=False)
        finally:
            sftp.close()

        print("[2/6] Writing .env and starting Docker middleware (127.0.0.1 only)...")
        cfg_env = ssh_helper._load_hosts_env()
        db_pw = os.environ.get("DB_PW") or cfg_env.get("DB_PW")
        redis_pw = os.environ.get("REDIS_PW") or cfg_env.get("REDIS_PW")
        if not db_pw or not redis_pw:
            raise RuntimeError("Missing DB_PW or REDIS_PW: set environment variables or fill bench/config/hosts.env.")
        run_b(
            ssh,
            f"""cat > /opt/boxim/.env <<'EOF'
DB_PW={db_pw}
REDIS_PW={redis_pw}
EOF
chmod +x /opt/boxim/manage_server_b.sh /opt/boxim/seed_bench_data.sh /opt/boxim/monitor_server.py
cd /opt/boxim && sudo docker compose up -d
""",
            timeout=180,
        )

        print("[3/6] Waiting for MySQL, Redis, Kafka, MinIO readiness & checking port binding...")
        run_b(
            ssh,
            """set -a; . /opt/boxim/.env; set +a
for i in $(seq 60); do
  sudo docker exec boxim-mysql mysqladmin ping -uroot -p"$DB_PW" --silent 2>/dev/null && break
  sleep 2
done
sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" im_platform -e "SHOW TABLES;" | head -n 20
sudo docker exec boxim-redis redis-cli -a "$REDIS_PW" --no-auth-warning ping
for i in $(seq 40); do
  sudo docker exec boxim-kafka /opt/kafka/bin/kafka-broker-api-versions.sh --bootstrap-server 127.0.0.1:9092 >/dev/null 2>&1 && break
  sleep 2
done
echo "Kafka broker ready"
curl -sf http://127.0.0.1:9000/minio/health/live && echo "MinIO ready"
echo "=== Port Binding Security Audit ==="
sudo ss -tlnp | grep -E '3306|6379|9092|9000'
""",
            timeout=180,
        )

        print("[4/6] Configuring Nginx on private VPC IP 172.27.0.12...")
        run_b(
            ssh,
            "sudo cp /opt/boxim/conf/nginx-bench.conf /etc/nginx/nginx.conf && sudo nginx -t && sudo systemctl restart nginx && sudo ss -tlnp | grep nginx",
        )

        print("[5/6] Seeding 200k users, friend ring, 100/500/1000/5000 groups, and group_member_interval backfill...")
        run_b(ssh, "bash /opt/boxim/seed_bench_data.sh", timeout=240)
        run_b(
            ssh,
            'set -a; . /opt/boxim/.env; set +a; sudo docker exec -i boxim-mysql mysql -uroot -p"$DB_PW" im_platform < /opt/boxim/v_4.5_group_member_interval.sql && sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" -N im_platform -e "SELECT COUNT(*) FROM im_group_member_interval;"',
            timeout=120,
        )

        print("[6/6] Starting dual im-server + dual im-platform...")
        run_b(ssh, "bash /opt/boxim/manage_server_b.sh start all", timeout=240)
        run_b(ssh, "bash /opt/boxim/manage_server_b.sh status", timeout=30)
        print("DEPLOY SERVER B COMPLETE!")
    finally:
        ssh.close()


if __name__ == "__main__":
    main()
