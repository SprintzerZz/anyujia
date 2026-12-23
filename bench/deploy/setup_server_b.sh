#!/usr/bin/env bash
set -euo pipefail

echo "[ServerB] Tuning sysctl and limits..."
sudo tee /etc/sysctl.d/99-boxim-bench.conf >/dev/null <<'EOF'
fs.file-max = 2097152
fs.nr_open = 2097152
net.core.somaxconn = 65535
net.core.netdev_max_backlog = 65535
net.ipv4.tcp_max_syn_backlog = 65535
net.ipv4.ip_local_port_range = 10000 65000
net.ipv4.tcp_tw_reuse = 1
net.ipv4.tcp_fin_timeout = 15
net.ipv4.tcp_keepalive_time = 600
net.core.rmem_max = 16777216
net.core.wmem_max = 16777216
net.ipv4.tcp_rmem = 4096 87380 16777216
net.ipv4.tcp_wmem = 4096 65536 16777216
EOF
sudo sysctl --system >/dev/null 2>&1 || true
if [ -f /proc/sys/net/netfilter/nf_conntrack_max ]; then
  sudo sysctl -w net.netfilter.nf_conntrack_max=1048576 || true
fi

sudo tee /etc/security/limits.d/99-boxim.conf >/dev/null <<'EOF'
* soft nofile 1048576
* hard nofile 1048576
root soft nofile 1048576
root hard nofile 1048576
ubuntu soft nofile 1048576
ubuntu hard nofile 1048576
EOF

echo "[ServerB] Installing packages..."
echo "iperf3 iperf3/start_daemon boolean false" | sudo debconf-set-selections || true
sudo DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a dpkg --configure -a
sudo DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a apt-get update -qq
sudo DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a apt-get install -y -qq docker.io docker-compose-v2 openjdk-17-jdk-headless nginx iperf3 sysstat jq curl net-tools python3

echo "[ServerB] Configuring Docker mirror..."
sudo mkdir -p /etc/docker
sudo tee /etc/docker/daemon.json >/dev/null <<'EOF'
{
  "registry-mirrors": [
    "https://mirror.ccs.tencentyun.com",
    "https://docker.m.daocloud.io"
  ]
}
EOF
sudo systemctl enable --now docker
sudo systemctl restart docker
sudo usermod -aG docker ubuntu || true

sudo mkdir -p /opt/boxim/conf/platform /opt/boxim/conf/server /opt/boxim/logs /opt/boxim/sql /data/mysql /data/kafka
sudo chown -R ubuntu:ubuntu /opt/boxim

echo "[ServerB] Pulling Docker images (mysql:8.0, redis:7.2, apache/kafka:3.8.0, minio/minio)..."
sudo docker pull mysql:8.0 &
P1=$!
sudo docker pull redis:7.2 &
P2=$!
sudo docker pull apache/kafka:3.8.0 &
P3=$!
sudo docker pull minio/minio:latest &
P4=$!
wait $P1 $P2 $P3 $P4

echo "[ServerB] READY: java=$(java -version 2>&1 | head -n 1), docker=$(docker --version), nginx=$(nginx -v 2>&1)"
