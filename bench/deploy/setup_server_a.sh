#!/usr/bin/env bash
set -euo pipefail

echo "[ServerA] Tuning sysctl and limits..."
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

echo "[ServerA] Installing packages..."
echo "iperf3 iperf3/start_daemon boolean false" | sudo debconf-set-selections || true
sudo DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a dpkg --configure -a
sudo DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a apt-get update -qq
sudo DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a apt-get install -y -qq golang-go iperf3 sysstat jq curl python3 python3-matplotlib python3-numpy net-tools xz-utils ca-certificates

# Install Node.js 22 LTS from npmmirror (fast inside China VPC) if node < 22
if ! command -v node >/dev/null 2>&1 || [ "$(node -v | sed 's/v//' | cut -d. -f1)" -lt 22 ]; then
  echo "[ServerA] Installing Node.js v22.14.0..."
  NODE_VER="v22.14.0"
  curl -fsSL "https://npmmirror.com/mirrors/node/${NODE_VER}/node-${NODE_VER}-linux-x64.tar.xz" -o /tmp/node.tar.xz
  sudo tar -xJf /tmp/node.tar.xz -C /usr/local --strip-components=1
  rm -f /tmp/node.tar.xz
fi

# Configure Go proxy for fast module download inside China VPC
go env -w GOPROXY=https://goproxy.cn,direct

sudo mkdir -p /opt/boxbench /opt/boxbench/logs /opt/boxbench/results /opt/boxbench/scripts /opt/boxbench/boxbench /opt/boxbench/ordering
sudo chown -R ubuntu:ubuntu /opt/boxbench

echo "[ServerA] READY: go=$(go version), node=$(node -v), iperf3=$(iperf3 --version | head -n 1)"
