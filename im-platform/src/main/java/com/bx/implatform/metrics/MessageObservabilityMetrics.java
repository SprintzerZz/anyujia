package com.bx.implatform.metrics;

import com.bx.imcommon.mq.MQMetricsRecorder;
import com.bx.implatform.dto.ClientReorderMetricsDTO;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToDoubleFunction;

/**
 * 线上可观测性统一指标注册器：
 * <ul>
 *     <li>客户端上报：乱序率（out_of_order / received）、重排等待直方图（用于 Prometheus P99）、补拉与风暴事件</li>
 *     <li>服务端实时：/sync 与 /tail 请求耗时/结果、刷盘触发、合法跳过区间、限流拒绝数、单群补拉风暴检测</li>
 *     <li>Kafka 链路：生产/消费吞吐、消费异常与 DLQ 投递计数、消费者并行度</li>
 * </ul>
 */
@Component
public class MessageObservabilityMetrics implements MQMetricsRecorder {

    private static final Set<String> ALLOWED_PLATFORMS = Set.of("web", "uniapp", "app", "h5", "mp", "other");
    private static final Set<String> ALLOWED_CHAT_TYPES = Set.of("private", "group");
    private static final int MAX_TRACKED_STORM_GROUPS = 2048;

    private final MeterRegistry registry;
    private final long stormWindowMs;
    private final int stormThreshold;
    private final long stormCooldownMs;
    private final ConcurrentHashMap<Long, StormWindow> groupStormWindows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> consumerConcurrencyGauges = new ConcurrentHashMap<>();

    @Autowired
    public MessageObservabilityMetrics(ObjectProvider<MeterRegistry> registryProvider,
                                       @Value("${im.observability.storm-window-ms:10000}") long stormWindowMs,
                                       @Value("${im.observability.storm-threshold:50}") int stormThreshold,
                                       @Value("${im.observability.storm-cooldown-ms:10000}") long stormCooldownMs) {
        this(registryProvider == null ? new SimpleMeterRegistry()
                        : registryProvider.getIfAvailable(SimpleMeterRegistry::new),
                stormWindowMs, stormThreshold, stormCooldownMs);
    }

    public MessageObservabilityMetrics(MeterRegistry registry, long stormWindowMs, int stormThreshold, long stormCooldownMs) {
        this.registry = registry == null ? new SimpleMeterRegistry() : registry;
        this.stormWindowMs = Math.max(1000L, stormWindowMs);
        this.stormThreshold = Math.max(2, stormThreshold);
        this.stormCooldownMs = Math.max(1000L, stormCooldownMs);
    }

    public MeterRegistry getRegistry() {
        return registry;
    }

    public void recordClientMetrics(ClientReorderMetricsDTO dto) {
        if (dto == null) {
            return;
        }
        String platform = sanitizePlatform(dto.getPlatform());
        String chatType = sanitizeChatType(dto.getChatType());
        if (dto.getReceivedCount() > 0) {
            counter("im.client.messages.received", "chat_type", chatType, "platform", platform)
                    .increment(dto.getReceivedCount());
        }
        if (dto.getOutOfOrderCount() > 0) {
            counter("im.client.messages.out_of_order", "chat_type", chatType, "platform", platform)
                    .increment(dto.getOutOfOrderCount());
        }
        if (dto.getGapPullTriggered() > 0) {
            counter("im.client.gap.pull.triggered", "chat_type", chatType, "platform", platform)
                    .increment(dto.getGapPullTriggered());
        }
        if (dto.getGapPullCancelled() > 0) {
            counter("im.client.gap.pull.cancelled", "chat_type", chatType, "platform", platform)
                    .increment(dto.getGapPullCancelled());
        }
        if (dto.getStormEvents() > 0) {
            counter("im.client.gap.pull.storm.events", "chat_type", chatType, "platform", platform)
                    .increment(dto.getStormEvents());
        }
        if (dto.getBufferOverflows() > 0) {
            counter("im.client.buffer.overflow", "chat_type", chatType, "platform", platform)
                    .increment(dto.getBufferOverflows());
        }
        List<Long> samples = dto.getReorderWaitMsSamples();
        if (samples != null && !samples.isEmpty()) {
            Timer timer = reorderWaitTimer(chatType, platform);
            int cap = Math.min(samples.size(), 200);
            for (int i = 0; i < cap; i++) {
                Long ms = samples.get(i);
                if (ms != null && ms >= 0) {
                    timer.record(Math.min(ms, 60_000L), TimeUnit.MILLISECONDS);
                }
            }
        }
    }

    public void recordRateLimitRejected(String scene) {
        String safeScene = (scene == null || scene.isBlank()) ? "unknown" : scene;
        counter("im.rate.limit.rejected", "scene", safeScene).increment();
        if ("group_sync".equals(safeScene)) {
            counter("im.sync.storm.detected", "chat_type", "group", "trigger", "rate_limit").increment();
        }
    }

    /** P3-09 扇出成本动态限流按维度统计拒绝数（global / group / node / storage_*） */
    public void recordFanoutRateLimitRejected(String dimension) {
        String safeDim = (dimension == null || dimension.isBlank()) ? "unknown" : dimension;
        counter("im.rate.limit.fanout.rejected", "dimension", safeDim).increment();
    }

    /** P3-10 群消息投递补偿事件计数（enqueued / recovered / retry_failed / exhausted） */
    public void recordDeliveryCompensation(String outcome) {
        String safe = (outcome == null || outcome.isBlank()) ? "unknown" : outcome;
        counter("im.delivery.compensation", "outcome", safe).increment();
    }

    /** P3-11 群消息发送全链路分阶段单调时钟耗时（validate_auth / idempotency / rate_limit / redis_enqueue / kafka_publish / total） */
    public void recordGroupSendStage(String stage, long durationNanos) {
        if (durationNanos < 0) {
            return;
        }
        String safeStage = (stage == null || stage.isBlank()) ? "unknown" : stage;
        Timer.builder("im.group.send.stage.duration")
                .description("Per-stage latency of group message send pipeline")
                .tag("stage", safeStage)
                .publishPercentileHistogram()
                .serviceLevelObjectives(
                        Duration.ofMillis(1),
                        Duration.ofMillis(5),
                        Duration.ofMillis(20),
                        Duration.ofMillis(50),
                        Duration.ofMillis(200),
                        Duration.ofSeconds(1)
                )
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    /** P3-10 / P3-11 注册暂存刷库状态 Gauge */
    public <T> void registerStoreGauge(String name, String description, T stateObject, ToDoubleFunction<T> fn) {
        Gauge.builder(name, stateObject, fn)
                .description(description)
                .register(registry);
    }

    /** P4-00 私聊消息发送全链路分阶段耗时（validate_auth / idempotency / rate_limit / redis_enqueue / kafka_publish / total） */
    public void recordPrivateSendStage(String stage, long durationNanos) {
        if (durationNanos < 0) {
            return;
        }
        String safeStage = (stage == null || stage.isBlank()) ? "unknown" : stage;
        Timer.builder("im.private.send.stage.duration")
                .description("Per-stage latency of private message send pipeline")
                .tag("stage", safeStage)
                .publishPercentileHistogram()
                .serviceLevelObjectives(
                        Duration.ofMillis(1),
                        Duration.ofMillis(5),
                        Duration.ofMillis(20),
                        Duration.ofMillis(50),
                        Duration.ofMillis(200),
                        Duration.ofSeconds(1)
                )
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    /** P4-00 私聊发送幂等命中计数（published / republish / conflict / db_fallback） */
    public void recordPrivateIdempotencyHit(String outcome) {
        String safe = (outcome == null || outcome.isBlank()) ? "unknown" : outcome;
        counter("im.private.idempotency.hit", "outcome", safe).increment();
    }

    /** P4-00 私聊链路 Redis Lua 脚本执行耗时（enqueue / ack / delivery_claim / delivery_ack / ack_track / blacklist） */
    public void recordPrivateLuaDuration(String script, long durationNanos) {
        if (durationNanos < 0) {
            return;
        }
        String safe = (script == null || script.isBlank()) ? "unknown" : script;
        Timer.builder("im.private.lua.duration")
                .description("Redis Lua execution duration in private message pipeline")
                .tag("script", safe)
                .publishPercentileHistogram()
                .serviceLevelObjectives(
                        Duration.ofMillis(1),
                        Duration.ofMillis(5),
                        Duration.ofMillis(20),
                        Duration.ofMillis(50),
                        Duration.ofMillis(200)
                )
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    /** P4-00 & P2-05 私聊批量暂存 Redisson 分布式锁等待耗时（flush / flush_contended / flush_pending / mark_delivered / update_status） */
    public void recordPrivateBatchLockWait(String op, long durationNanos) {
        if (durationNanos < 0) {
            return;
        }
        String safe = (op == null || op.isBlank()) ? "unknown" : op;
        Timer.builder("im.private.batch.lock.wait")
                .description("Redisson distributed lock acquisition wait duration for private message batch store")
                .tag("op", safe)
                .publishPercentileHistogram()
                .serviceLevelObjectives(
                        Duration.ofMillis(1),
                        Duration.ofMillis(5),
                        Duration.ofMillis(20),
                        Duration.ofMillis(50),
                        Duration.ofMillis(200),
                        Duration.ofSeconds(1)
                )
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    /** P2-05 独立采集 MySQL 私聊批量 INSERT 耗时（与 Redisson 分布式锁等待解耦） */
    public void recordPrivateMysqlBatchInsert(long durationNanos, boolean success) {
        if (durationNanos < 0) {
            return;
        }
        Timer.builder("im.private.mysql.batch_insert.duration")
                .description("Direct MySQL JDBC batch insert duration for private messages")
                .tag("outcome", success ? "ok" : "error")
                .publishPercentileHistogram()
                .serviceLevelObjectives(
                        Duration.ofMillis(1),
                        Duration.ofMillis(5),
                        Duration.ofMillis(20),
                        Duration.ofMillis(100),
                        Duration.ofMillis(500)
                )
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    /** P2-05 独立采集 MySQL InnoDB 行锁等待次数与累计等待毫秒数增量 */
    public void recordPrivateMysqlRowLockDelta(long waitsDelta, long timeMsDelta) {
        if (waitsDelta > 0) {
            Counter.builder("im.private.mysql.row_lock.waits")
                    .description("Delta count of InnoDB_row_lock_waits sampled from MySQL")
                    .register(registry)
                    .increment(waitsDelta);
        }
        if (timeMsDelta > 0) {
            Counter.builder("im.private.mysql.row_lock.time.ms")
                    .description("Delta milliseconds of InnoDB_row_lock_time sampled from MySQL")
                    .register(registry)
                    .increment(timeMsDelta);
        }
    }

    @Override
    public void recordSerialize(String topic, long durationNanos, int payloadBytes) {
        String tag = normalizeTopicTag(topic);
        Timer.builder("im.kafka.serialize.duration")
                .description("Caller-thread JSON serialization duration before Kafka enqueue")
                .tag("topic", tag)
                .register(registry)
                .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
        Counter.builder("im.kafka.serialize.bytes")
                .description("Serialized Kafka payload bytes on caller thread")
                .tag("topic", tag)
                .register(registry)
                .increment(Math.max(0, payloadBytes));
    }

    /** P4-00 私聊批量落库执行耗时与行数 */
    public void recordPrivateBatchFlush(long durationNanos, int rows, boolean success) {
        String outcome = success ? "ok" : "error";
        if (durationNanos >= 0) {
            Timer.builder("im.private.batch.flush.duration")
                    .description("MySQL batch insert flush duration for private messages")
                    .tag("outcome", outcome)
                    .publishPercentileHistogram()
                    .serviceLevelObjectives(
                            Duration.ofMillis(2),
                            Duration.ofMillis(10),
                            Duration.ofMillis(50),
                            Duration.ofMillis(200),
                            Duration.ofSeconds(1)
                    )
                    .register(registry)
                    .record(durationNanos, TimeUnit.NANOSECONDS);
        }
        if (rows > 0) {
            counter("im.private.batch.flush.rows", "outcome", outcome).increment(rows);
        }
    }

    /** P4-00 私聊投递补偿事件计数（enqueued / recovered / partial_retry / retry_failed / exhausted / offline_fallback / lease_reclaimed） */
    public void recordPrivateDeliveryCompensation(String outcome) {
        String safe = (outcome == null || outcome.isBlank()) ? "unknown" : outcome;
        counter("im.private.delivery.compensation", "outcome", safe).increment();
    }

    /** P4-00 私聊终端送达 ACK 端到端延迟与事件计数 */
    public void recordPrivateAckLatency(String terminal, long durationMs) {
        if (durationMs < 0) {
            return;
        }
        String safeTerminal = (terminal == null || terminal.isBlank()) ? "other" : terminal.toLowerCase(Locale.ROOT);
        Timer.builder("im.private.ack.latency")
                .description("Terminal-level private message delivery ACK latency")
                .tag("terminal", safeTerminal)
                .publishPercentileHistogram()
                .serviceLevelObjectives(
                        Duration.ofMillis(20),
                        Duration.ofMillis(100),
                        Duration.ofMillis(500),
                        Duration.ofSeconds(2),
                        Duration.ofSeconds(15),
                        Duration.ofSeconds(30)
                )
                .register(registry)
                .record(Math.min(durationMs, 300_000L), TimeUnit.MILLISECONDS);
    }

    public void recordPrivateAckEvent(String outcome) {
        String safe = (outcome == null || outcome.isBlank()) ? "unknown" : outcome;
        counter("im.private.ack.events", "outcome", safe).increment();
    }

    /** P4-00 私聊毒消息隔离与重放事件计数（isolated / replayed / replay_failed） */
    public void recordPrivatePoisonEvent(String outcome) {
        String safe = (outcome == null || outcome.isBlank()) ? "unknown" : outcome;
        counter("im.private.poison.events", "outcome", safe).increment();
    }

    /** P4-00 内部 Outbox 事件计数（enqueued / sent / retry / dead / reclaimed） */
    public void recordPrivateOutboxEvent(String outcome) {
        String safe = (outcome == null || outcome.isBlank()) ? "unknown" : outcome;
        counter("im.private.outbox.events", "outcome", safe).increment();
    }

    /**
     * 服务端按单群滑动窗口检测补拉风暴：同一群在 stormWindowMs 内达到 stormThreshold 次补拉时计数一次风暴事件
     */
    public boolean observeGroupSyncArrival(Long groupId, long nowMs) {
        if (groupId == null) {
            return false;
        }
        if (groupStormWindows.size() >= MAX_TRACKED_STORM_GROUPS && !groupStormWindows.containsKey(groupId)) {
            groupStormWindows.clear();
        }
        StormWindow window = groupStormWindows.computeIfAbsent(groupId, k -> new StormWindow());
        if (window.recordAndCheckStorm(nowMs, stormWindowMs, stormThreshold, stormCooldownMs)) {
            counter("im.sync.storm.detected", "chat_type", "group", "trigger", "burst_window").increment();
            return true;
        }
        return false;
    }

    public void recordSyncRequest(String chatType, String outcome, long durationNanos) {
        String ct = sanitizeChatType(chatType);
        counter("im.sync.requests", "chat_type", ct, "outcome", outcome).increment();
        if (durationNanos >= 0) {
            syncDurationTimer(ct).record(durationNanos, TimeUnit.NANOSECONDS);
        }
    }

    public void recordSyncFlushPending(String chatType) {
        counter("im.sync.flush.pending", "chat_type", sanitizeChatType(chatType)).increment();
    }

    public void recordSyncSkipRanges(String chatType, int count) {
        if (count > 0) {
            counter("im.sync.skip.ranges", "chat_type", sanitizeChatType(chatType)).increment(count);
        }
    }

    public void recordTailCheck(String outcome) {
        counter("im.tail.check.requests", "outcome", outcome).increment();
    }

    @Override
    public void recordPublish(String topic, boolean success, long durationNanos) {
        counter("im.kafka.publish", "topic", normalizeTopicTag(topic), "outcome", success ? "ok" : "error")
                .increment();
    }

    @Override
    public void recordConsumeBatch(String topic, int recordCount, long durationNanos) {
        String tag = normalizeTopicTag(topic);
        counter("im.kafka.consume.records", "topic", tag).increment(Math.max(0, recordCount));
        Timer.builder("im.kafka.consume.batch.duration")
                .tag("topic", tag)
                .register(registry)
                .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }

    @Override
    public void recordConsumeError(String topic) {
        counter("im.kafka.consume.errors", "topic", normalizeTopicTag(topic)).increment();
    }

    @Override
    public void recordDlqPublish(String dlqTopic) {
        counter("im.kafka.dlq.published", "topic", normalizeTopicTag(dlqTopic)).increment();
    }

    @Override
    public void recordDlqPublishAttempt(String dlqTopic) {
        counter("im.kafka.dlq.publish.attempt", "topic", normalizeTopicTag(dlqTopic)).increment();
    }

    @Override
    public void recordDlqPublishSuccess(String dlqTopic) {
        String tag = normalizeTopicTag(dlqTopic);
        counter("im.kafka.dlq.publish.success", "topic", tag).increment();
        // 兼容既有告警规则 ImKafkaDlqMessagesDetected，且严格在确认成功后记账
        counter("im.kafka.dlq.published", "topic", tag).increment();
    }

    @Override
    public void recordDlqPublishFailure(String dlqTopic) {
        counter("im.kafka.dlq.publish.failure", "topic", normalizeTopicTag(dlqTopic)).increment();
    }

    @Override
    public void registerConsumerConcurrency(String topic, int concurrency) {
        String tag = normalizeTopicTag(topic);
        AtomicInteger holder = consumerConcurrencyGauges.computeIfAbsent(tag, k -> {
            AtomicInteger ref = new AtomicInteger(concurrency);
            Gauge.builder("im.kafka.consumer.concurrency", ref, AtomicInteger::get)
                    .tag("topic", k)
                    .register(registry);
            return ref;
        });
        holder.set(concurrency);
    }

    private Counter counter(String name, String... tags) {
        return Counter.builder(name).tags(tags).register(registry);
    }

    private Timer reorderWaitTimer(String chatType, String platform) {
        return Timer.builder("im.client.reorder.wait")
                .description("Client-side out-of-order message reorder waiting latency")
                .tag("chat_type", chatType)
                .tag("platform", platform)
                .publishPercentileHistogram()
                .serviceLevelObjectives(
                        Duration.ofMillis(10),
                        Duration.ofMillis(50),
                        Duration.ofMillis(100),
                        Duration.ofMillis(300),
                        Duration.ofMillis(500),
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(3),
                        Duration.ofSeconds(10)
                )
                .register(registry);
    }

    private Timer syncDurationTimer(String chatType) {
        return Timer.builder("im.sync.request.duration")
                .description("Server-side /sync gap pull request duration")
                .tag("chat_type", chatType)
                .publishPercentileHistogram()
                .serviceLevelObjectives(
                        Duration.ofMillis(5),
                        Duration.ofMillis(20),
                        Duration.ofMillis(50),
                        Duration.ofMillis(100),
                        Duration.ofMillis(300),
                        Duration.ofSeconds(1)
                )
                .register(registry);
    }

    private static String sanitizePlatform(String raw) {
        if (raw == null) {
            return "other";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return ALLOWED_PLATFORMS.contains(norm) ? norm : "other";
    }

    private static String sanitizeChatType(String raw) {
        if (raw == null) {
            return "group";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return ALLOWED_CHAT_TYPES.contains(norm) ? norm : "group";
    }

    /** 归一化带节点号后缀的 Kafka Topic 标签，防止动态节点 ID 导致 Prometheus 高基数爆炸 */
    static String normalizeTopicTag(String topic) {
        if (topic == null || topic.isBlank()) {
            return "unknown";
        }
        return topic.replaceAll("\\.\\d+(\\.dlq)?$", ".node$1");
    }

    private static final class StormWindow {
        private final Deque<Long> timestamps = new ArrayDeque<>();
        private long lastAlertAt = -1L;

        synchronized boolean recordAndCheckStorm(long nowMs, long windowMs, int threshold, long cooldownMs) {
            long cutoff = nowMs - windowMs;
            while (!timestamps.isEmpty() && timestamps.peekFirst() < cutoff) {
                timestamps.pollFirst();
            }
            timestamps.addLast(nowMs);
            if (timestamps.size() >= threshold && (lastAlertAt < 0 || nowMs - lastAlertAt >= cooldownMs)) {
                lastAlertAt = nowMs;
                return true;
            }
            return false;
        }
    }
}
