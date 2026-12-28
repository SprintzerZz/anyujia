package com.bx.imserver.metrics;

import com.bx.imcommon.mq.MQMetricsRecorder;
import com.bx.imserver.lifecycle.GracefulShutdown;
import com.bx.imserver.netty.IMChannelGroup;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToDoubleFunction;

/**
 * im-server 轻量级 Prometheus 指标注册中心（通过 HealthServer /metrics 暴露，零 Tomcat 开销）
 */
@Component
@RequiredArgsConstructor
public class ServerPrometheusMetrics implements MQMetricsRecorder {

    private final GracefulShutdown gracefulShutdown;
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final ConcurrentHashMap<String, AtomicInteger> concurrencyGauges = new ConcurrentHashMap<>();

    @PostConstruct
    public void init() {
        Gauge.builder("im.server.online.channels", IMChannelGroup::size)
                .description("Current active authenticated WebSocket/TCP channels on this im-server")
                .register(registry);
        Gauge.builder("im.server.draining", gracefulShutdown, gs -> gs.isDraining() ? 1.0 : 0.0)
                .description("Whether this im-server instance is draining connections for graceful shutdown")
                .register(registry);
    }

    public String scrape() {
        return registry.scrape();
    }

    public PrometheusMeterRegistry getRegistry() {
        return registry;
    }

    @Override
    public void recordPublish(String topic, boolean success, long durationNanos) {
        Counter.builder("im.kafka.publish")
                .tag("topic", normalizeTopic(topic))
                .tag("outcome", success ? "ok" : "error")
                .register(registry)
                .increment();
    }

    @Override
    public void recordSerialize(String topic, long durationNanos, int payloadBytes) {
        String tag = normalizeTopic(topic);
        Timer.builder("im.kafka.serialize.duration")
                .description("Caller-thread / EventLoop JSON serialization duration before Kafka enqueue")
                .tag("topic", tag)
                .register(registry)
                .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
        Counter.builder("im.kafka.serialize.bytes")
                .description("Serialized Kafka payload bytes on caller thread")
                .tag("topic", tag)
                .register(registry)
                .increment(Math.max(0, payloadBytes));
    }

    @Override
    public void recordConsumeBatch(String topic, int recordCount, long durationNanos) {
        String tag = normalizeTopic(topic);
        Counter.builder("im.kafka.consume.records")
                .tag("topic", tag)
                .register(registry)
                .increment(Math.max(0, recordCount));
        Timer.builder("im.kafka.consume.batch.duration")
                .tag("topic", tag)
                .register(registry)
                .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }

    @Override
    public void recordConsumeError(String topic) {
        Counter.builder("im.kafka.consume.errors")
                .tag("topic", normalizeTopic(topic))
                .register(registry)
                .increment();
    }

    @Override
    public void recordDlqPublish(String dlqTopic) {
        Counter.builder("im.kafka.dlq.published")
                .tag("topic", normalizeTopic(dlqTopic))
                .register(registry)
                .increment();
    }

    @Override
    public void recordDlqPublishAttempt(String dlqTopic) {
        Counter.builder("im.kafka.dlq.publish.attempt")
                .tag("topic", normalizeTopic(dlqTopic))
                .register(registry)
                .increment();
    }

    @Override
    public void recordDlqPublishSuccess(String dlqTopic) {
        String tag = normalizeTopic(dlqTopic);
        Counter.builder("im.kafka.dlq.publish.success")
                .tag("topic", tag)
                .register(registry)
                .increment();
        // 保持既有告警规则 ImKafkaDlqMessagesDetected 兼容，仅在 Broker 确认成功后递增
        Counter.builder("im.kafka.dlq.published")
                .tag("topic", tag)
                .register(registry)
                .increment();
    }

    @Override
    public void recordDlqPublishFailure(String dlqTopic) {
        Counter.builder("im.kafka.dlq.publish.failure")
                .tag("topic", normalizeTopic(dlqTopic))
                .register(registry)
                .increment();
    }

    @Override
    public void registerConsumerConcurrency(String topic, int concurrency) {
        String tag = normalizeTopic(topic);
        AtomicInteger holder = concurrencyGauges.computeIfAbsent(tag, k -> {
            AtomicInteger ref = new AtomicInteger(concurrency);
            Gauge.builder("im.kafka.consumer.concurrency", ref, AtomicInteger::get)
                    .tag("topic", k)
                    .register(registry);
            return ref;
        });
        holder.set(concurrency);
    }

    public void recordPushResult(String outcome, long count) {
        if (count <= 0) {
            return;
        }
        Counter.builder("im.server.push.results")
                .tag("outcome", outcome == null ? "unknown" : outcome)
                .register(registry)
                .increment(count);
    }

    public void recordPushFailure(String category, long count) {
        if (count <= 0) {
            return;
        }
        Counter.builder("im.server.push.failures")
                .tag("category", category == null ? "unknown" : category)
                .register(registry)
                .increment(count);
    }

    public void recordFlushCoalesced(String reason) {
        Counter.builder("im.server.push.flush.coalesced")
                .tag("reason", reason == null ? "unknown" : reason)
                .register(registry)
                .increment();
    }

    public void recordPushQueueRejected(long count) {
        if (count <= 0) {
            return;
        }
        Counter.builder("im.server.push.queue.rejected")
                .register(registry)
                .increment(count);
    }

    public void recordEventLoopQueueWait(long durationNanos) {
        if (durationNanos < 0) {
            return;
        }
        Timer.builder("im.server.push.eventloop.queue.wait")
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    public <T> void registerPushQueueGauge(String name, String description, T stateObject, ToDoubleFunction<T> fn) {
        Gauge.builder(name, stateObject, fn)
                .description(description)
                .register(registry);
    }

    public void recordBackpressureDegraded(long count) {
        if (count <= 0) {
            return;
        }
        Counter.builder("im.server.backpressure.degraded")
                .register(registry)
                .increment(count);
    }

    public void recordBackpressureClosed() {
        Counter.builder("im.server.backpressure.closed")
                .register(registry)
                .increment();
    }

    public void recordBackpressureSyncHint() {
        Counter.builder("im.server.backpressure.sync.hints")
                .register(registry)
                .increment();
    }

    public void recordPushWriteDuration(long durationNanos) {
        if (durationNanos < 0) {
            return;
        }
        Timer.builder("im.server.push.write.duration")
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    private static String normalizeTopic(String topic) {
        if (topic == null || topic.isBlank()) {
            return "unknown";
        }
        return topic.replaceAll("\\.\\d+(\\.dlq)?$", ".node$1");
    }
}
