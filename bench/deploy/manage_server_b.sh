#!/usr/bin/env bash
# Manage dual im-platform and dual im-server instances on Server B
# Usage:
#   manage_server_b.sh start [all|platform1|platform2|server1|server2]
#   manage_server_b.sh stop [all|platform1|platform2|server1|server2]
#   manage_server_b.sh kill9 [server1|server2|platform1|platform2]
#   manage_server_b.sh status
#   manage_server_b.sh reset-state
set -euo pipefail

D=/opt/boxim
set -a
[ -f "$D/.env" ] && . "$D/.env"
set +a

ACTION=${1:-status}
TARGET=${2:-all}

stop_one() {
  local name=$1
  local pidf="$D/$name.pid"
  if [ -f "$pidf" ]; then
    local pid
    pid=$(cat "$pidf")
    if kill -0 "$pid" 2>/dev/null; then
      kill -TERM "$pid" 2>/dev/null || true
      for _ in $(seq 45); do
        kill -0 "$pid" 2>/dev/null || break
        sleep 0.5
      done
      if kill -0 "$pid" 2>/dev/null; then
        kill -9 "$pid" 2>/dev/null || true
      fi
    fi
    rm -f "$pidf"
  fi
}

kill9_one() {
  local name=$1
  local pidf="$D/$name.pid"
  if [ -f "$pidf" ]; then
    local pid
    pid=$(cat "$pidf")
    kill -9 "$pid" 2>/dev/null || true
    rm -f "$pidf"
  fi
}

start_platform() {
  local idx=$1
  local name="platform${idx}"
  local port=$((idx == 1 ? 18888 : 18898))
  local mport=$((idx == 1 ? 18889 : 18899))
  stop_one "$name"
  ulimit -n 1048576 || true
  local heap="${PLATFORM_HEAP:--Xms1536m -Xmx1536m}"
  nohup java $heap \
    -XX:+UseG1GC -XX:MaxGCPauseMillis=100 -XX:+AlwaysPreTouch \
    -Xlog:gc*:file=$D/logs/${name}-gc.log:time,uptime:filecount=2,filesize=30m \
    -Duser.timezone=Asia/Shanghai \
    -DLOG_FILE=$D/logs/${name}.log \
    -jar $D/im-platform.jar \
    --logging.config=file:$D/conf/logback-bench.xml \
    --spring.profiles.active=bench \
    --spring.config.additional-location=file:$D/conf/platform/ \
    --server.port=$port \
    --management.server.port=$mport \
    --im.rate-limit.enabled=${RATE_LIMIT:-false} \
    --im.rate-limit.message-sync.limit=${SYNC_USER_LIMIT:-30} \
    --im.rate-limit.message-sync.window-seconds=${SYNC_USER_WINDOW:-10} \
    --im.rate-limit.group-sync.limit=${SYNC_GROUP_LIMIT:-500} \
    --im.rate-limit.group-sync.window-seconds=${SYNC_GROUP_WINDOW:-10} \
    --im.kafka.node-partitions=${KAFKA_NODE_PARTITIONS:-4} \
    --im.kafka.shared-partitions=${KAFKA_SHARED_PARTITIONS:-4} \
    --im.kafka.node-consumer-concurrency=${KAFKA_NODE_CONSUMER_CONCURRENCY:-4} \
    --im.kafka.shared-consumer-concurrency=${KAFKA_SHARED_CONSUMER_CONCURRENCY:-2} \
    --im.kafka.publisher-threads=${KAFKA_PUBLISHER_THREADS:-4} \
    --im.observability.storm-window-ms=${STORM_WINDOW_MS:-10000} \
    --im.observability.storm-threshold=${STORM_THRESHOLD:-50} \
    --im.observability.storm-cooldown-ms=${STORM_COOLDOWN_MS:-10000} \
    --im.message.idempotency.enabled=${IM_MESSAGE_IDEMPOTENCY_ENABLED:-true} \
    --im.message.idempotency.db-fallback=${IM_MESSAGE_IDEMPOTENCY_DB_FALLBACK:-false} \
    --im.rate-limit.fanout.enabled=${IM_FANOUT_RATE_LIMIT_ENABLED:-false} \
    --im.rate-limit.fanout.global-tokens-per-sec=${IM_FANOUT_GLOBAL_TOKENS_PER_SEC:-400000} \
    --im.rate-limit.fanout.global-burst-tokens=${IM_FANOUT_GLOBAL_BURST_TOKENS:-600000} \
    --im.rate-limit.fanout.group-tokens-per-sec=${IM_FANOUT_GROUP_TOKENS_PER_SEC:-150000} \
    --im.rate-limit.fanout.group-burst-tokens=${IM_FANOUT_GROUP_BURST_TOKENS:-250000} \
    --im.rate-limit.fanout.node-tokens-per-sec=${IM_FANOUT_NODE_TOKENS_PER_SEC:-250000} \
    --im.rate-limit.fanout.node-burst-tokens=${IM_FANOUT_NODE_BURST_TOKENS:-350000} \
    --im.push.enabled=false \
    --im.bench.fault.enabled=${FAULT_ENABLED:-true} \
    --im.bench.group-legacy-lock=${GROUP_LEGACY_LOCK:-false} \
    > $D/logs/${name}.out 2>&1 &
  echo $! > "$D/${name}.pid"
  echo "started $name pid=$(cat $D/${name}.pid) port=$port mgmt=$mport"
}

start_server() {
  local idx=$1
  local name="server${idx}"
  local wsport=$((idx == 1 ? 8878 : 8888))
  local hport=$((idx == 1 ? 18880 : 18881))
  local extra_ports
  if [ "$idx" -eq 1 ]; then
    extra_ports="${SERVER1_EXTRA_PORTS:-8871,8872,8873,8874}"
  else
    extra_ports="${SERVER2_EXTRA_PORTS:-8881,8882,8883,8884}"
  fi
  stop_one "$name"
  ulimit -n 1048576 || true
  local heap="${SERVER_HEAP:--Xms2g -Xmx2g}"
  nohup java $heap \
    -XX:+UseG1GC -XX:MaxGCPauseMillis=100 -XX:+AlwaysPreTouch \
    -Xlog:gc*:file=$D/logs/${name}-gc.log:time,uptime:filecount=2,filesize=30m \
    -Duser.timezone=Asia/Shanghai \
    -DLOG_FILE=$D/logs/${name}.log \
    -jar $D/im-server.jar \
    --logging.config=file:$D/conf/logback-bench.xml \
    --spring.profiles.active=bench \
    --spring.config.additional-location=file:$D/conf/server/ \
    --websocket.port=$wsport \
    --websocket.extra-ports=$extra_ports \
    --websocket.use-epoll=${WS_USE_EPOLL:-true} \
    --websocket.share-codec=${WS_SHARE_CODEC:-true} \
    --websocket.fresh-mapper-per-frame=${WS_FRESH_MAPPER:-false} \
    --websocket.pre-encoded-heartbeat=${WS_PRE_ENCODED_HB:-true} \
    --im.bench.broadcast-frame-reuse=${BROADCAST_FRAME_REUSE:-true} \
    --im.bench.hot-log-enabled=${HOT_LOG_ENABLED:-false} \
    --im.kafka.node-partitions=${KAFKA_NODE_PARTITIONS:-4} \
    --im.kafka.shared-partitions=${KAFKA_SHARED_PARTITIONS:-4} \
    --im.kafka.node-consumer-concurrency=${KAFKA_NODE_CONSUMER_CONCURRENCY:-4} \
    --im.kafka.shared-consumer-concurrency=${KAFKA_SHARED_CONSUMER_CONCURRENCY:-2} \
    --im.kafka.publisher-threads=${KAFKA_PUBLISHER_THREADS:-4} \
    --im.push.result-mode=${IM_PUSH_RESULT_MODE:-ALL} \
    --im.push.event-loop-batch-enabled=${IM_PUSH_EVENT_LOOP_BATCH_ENABLED:-true} \
    --im.push.event-loop-chunk-size=${IM_PUSH_EVENT_LOOP_CHUNK_SIZE:-64} \
    --im.push.max-pending-targets-per-loop=${IM_PUSH_MAX_PENDING_TARGETS_PER_LOOP:-65536} \
    --im.push.flush-coalesce-enabled=${IM_PUSH_FLUSH_COALESCE_ENABLED:-true} \
    --im.push.flush-coalesce-max-frames=${IM_PUSH_FLUSH_COALESCE_MAX_FRAMES:-16} \
    --im.push.flush-coalesce-delay-ms=${IM_PUSH_FLUSH_COALESCE_DELAY_MS:-1} \
    --im.push.write-buffer-low-water-mark=${IM_PUSH_WRITE_BUFFER_LOW:-32768} \
    --im.push.write-buffer-high-water-mark=${IM_PUSH_WRITE_BUFFER_HIGH:-131072} \
    --im.push.backpressure-enabled=${IM_PUSH_BACKPRESSURE_ENABLED:-true} \
    --im.push.slow-degrade-after-ms=${IM_PUSH_SLOW_DEGRADE_AFTER_MS:-1000} \
    --im.push.slow-close-after-ms=${IM_PUSH_SLOW_CLOSE_AFTER_MS:-10000} \
    --im.push.allow-degrade-to-sync=${IM_PUSH_ALLOW_DEGRADE_TO_SYNC:-true} \
    --im.health.port=$hport \
    --im.shutdown.unready-wait-ms=${SHUTDOWN_UNREADY_MS:-1000} \
    --im.shutdown.reconnect-window-ms=${SHUTDOWN_RECONNECT_WINDOW_MS:-5000} \
    --im.shutdown.await-ms=${SHUTDOWN_AWAIT_MS:-15000} \
    > $D/logs/${name}.out 2>&1 &
  echo $! > "$D/${name}.pid"
  echo "started $name pid=$(cat $D/${name}.pid) ws=$wsport extra=$extra_ports health=$hport"
}

wait_ready() {
  local name=$1
  local url=$2
  for _ in $(seq 60); do
    if curl -sf "$url" >/dev/null 2>&1; then
      echo "$name READY ($url)"
      return 0
    fi
    sleep 1
  done
  echo "$name NOT READY ($url)" >&2
  return 1
}

case "$ACTION" in
  start)
    if [ "$TARGET" = "all" ]; then
      start_server 1
      wait_ready server1 http://127.0.0.1:18880/health/ready
      start_server 2
      wait_ready server2 http://127.0.0.1:18881/health/ready
      start_platform 1
      start_platform 2
      wait_ready platform1 http://127.0.0.1:18889/actuator/health
      wait_ready platform2 http://127.0.0.1:18899/actuator/health
    elif [ "$TARGET" = "platform1" ]; then
      start_platform 1; wait_ready platform1 http://127.0.0.1:18889/actuator/health
    elif [ "$TARGET" = "platform2" ]; then
      start_platform 2; wait_ready platform2 http://127.0.0.1:18899/actuator/health
    elif [ "$TARGET" = "server1" ]; then
      start_server 1; wait_ready server1 http://127.0.0.1:18880/health/ready
    elif [ "$TARGET" = "server2" ]; then
      start_server 2; wait_ready server2 http://127.0.0.1:18881/health/ready
    fi
    ;;
  stop)
    if [ "$TARGET" = "all" ]; then
      stop_one platform1; stop_one platform2; stop_one server1; stop_one server2
    else
      stop_one "$TARGET"
    fi
    ;;
  kill9)
    kill9_one "$TARGET"
    ;;
  status)
    for n in server1 server2 platform1 platform2; do
      pid="NONE"
      if [ -f "$D/$n.pid" ] && kill -0 "$(cat "$D/$n.pid")" 2>/dev/null; then
        pid=$(cat "$D/$n.pid")
      fi
      echo "$n: pid=$pid"
    done
    echo -n "server1 stats: "; curl -s http://127.0.0.1:18880/health/stats || echo DOWN; echo
    echo -n "server2 stats: "; curl -s http://127.0.0.1:18881/health/stats || echo DOWN; echo
    echo -n "platform1 health: "; curl -s http://127.0.0.1:18889/actuator/health || echo DOWN; echo
    echo -n "platform2 health: "; curl -s http://127.0.0.1:18899/actuator/health || echo DOWN; echo
    ;;
  reset-kafka-topics)
    stop_one platform1; stop_one platform2; stop_one server1; stop_one server2
    pkill -9 -u ubuntu -x java 2>/dev/null || true
    sleep 1
    TOPICS=$(sudo docker exec boxim-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server 127.0.0.1:9092 --list 2>/dev/null | grep '^im\.' || true)
    for t in $TOPICS; do
      sudo docker exec boxim-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server 127.0.0.1:9092 --delete --topic "$t" >/dev/null 2>&1 || true
    done
    sleep 2
    echo "Deleted Kafka im.* topics"
    ;;
  reset-state)
    stop_one platform1; stop_one platform2; stop_one server1; stop_one server2
    sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" im_platform -e \
      "TRUNCATE im_private_message; TRUNCATE im_group_message; TRUNCATE im_private_message_archive; TRUNCATE im_group_message_archive; TRUNCATE im_message_deletion; TRUNCATE im_group_read_position;" 2>/dev/null
    sudo docker exec boxim-redis redis-cli -a "$REDIS_PW" --no-auth-warning flushall >/dev/null
    start_server 1
    wait_ready server1 http://127.0.0.1:18880/health/ready
    start_server 2
    wait_ready server2 http://127.0.0.1:18881/health/ready
    start_platform 1
    start_platform 2
    wait_ready platform1 http://127.0.0.1:18889/actuator/health
    wait_ready platform2 http://127.0.0.1:18899/actuator/health
    ;;
esac
