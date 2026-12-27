package com.bx.imserver.netty.push;

import com.bx.imserver.metrics.ServerPrometheusMetrics;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * P3-04 断连与推送异常日志治理：
 * <ul>
 *     <li>ClosedChannelException / 对端断连等常态异常热路径只做无锁计数，不打印单条堆栈；</li>
 *     <li>未知异常每窗口仅保留首个样本堆栈，且绝不输出消息正文；</li>
 *     <li>默认每 10 秒按节点与异常类别输出一条汇总日志，杜绝断连日志风暴拖垮 EventLoop 与磁盘 IO。</li>
 * </ul>
 */
@Slf4j
@Component
public class PushFailureLogAggregator {

    public enum FailureCategory {
        CLOSED_CHANNEL("closed_channel"),
        CHANNEL_INACTIVE("channel_inactive"),
        QUEUE_REJECTED("queue_rejected"),
        UNKNOWN_ERROR("unknown_error");

        private final String tag;

        FailureCategory(String tag) {
            this.tag = tag;
        }

        public String tag() {
            return tag;
        }
    }

    public record UnknownErrorSample(String exceptionClass, String message, Long senderId, Long receiverId, Throwable cause) {
    }

    public record SummarySnapshot(long closedChannel, long channelInactive, long queueRejected,
                                  long unknownError, UnknownErrorSample firstUnknownSample) {
        public long total() {
            return closedChannel + channelInactive + queueRejected + unknownError;
        }
    }

    private final EnumMap<FailureCategory, LongAdder> counters = new EnumMap<>(FailureCategory.class);
    private final AtomicReference<UnknownErrorSample> firstUnknownSample = new AtomicReference<>();
    private final GroupPushProperties properties;
    private final ServerPrometheusMetrics metrics;
    private ScheduledExecutorService scheduler;

    @Autowired
    public PushFailureLogAggregator(GroupPushProperties properties,
                                    ObjectProvider<ServerPrometheusMetrics> metricsProvider) {
        this(properties, metricsProvider == null ? null : metricsProvider.getIfAvailable());
    }

    public PushFailureLogAggregator(GroupPushProperties properties, ServerPrometheusMetrics metrics) {
        this.properties = properties == null ? new GroupPushProperties() : properties;
        this.metrics = metrics;
        for (FailureCategory category : FailureCategory.values()) {
            counters.put(category, new LongAdder());
        }
    }

    @PostConstruct
    public void start() {
        long intervalSeconds = Math.max(1L, properties.getFailureLogSummaryIntervalSeconds());
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "im-push-failure-log-summary");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::flushSummary, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        flushSummary();
    }

    public static FailureCategory classify(Throwable cause) {
        Throwable root = unwrap(cause);
        if (root == null) {
            return FailureCategory.UNKNOWN_ERROR;
        }
        if (root instanceof ClosedChannelException) {
            return FailureCategory.CLOSED_CHANNEL;
        }
        if (root instanceof IOException) {
            String msg = root.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("broken pipe")
                        || lower.contains("connection reset")
                        || lower.contains("reset by peer")
                        || lower.contains("channel closed")
                        || lower.contains("closed")) {
                    return FailureCategory.CLOSED_CHANNEL;
                }
            }
        }
        return FailureCategory.UNKNOWN_ERROR;
    }

    public static boolean isClosedChannelLike(Throwable cause) {
        return classify(cause) == FailureCategory.CLOSED_CHANNEL;
    }

    public FailureCategory recordFailure(Throwable cause, Long senderId, Long receiverId) {
        FailureCategory category = classify(cause);
        counters.get(category).increment();
        if (metrics != null) {
            metrics.recordPushFailure(category.tag(), 1);
        }
        if (category == FailureCategory.UNKNOWN_ERROR) {
            Throwable root = unwrap(cause);
            String cls = root == null ? "null" : root.getClass().getName();
            String msg = root == null ? "" : root.getMessage();
            firstUnknownSample.compareAndSet(null, new UnknownErrorSample(cls, msg, senderId, receiverId, root));
        }
        return category;
    }

    public void recordCategory(FailureCategory category, long count) {
        if (category == null || count <= 0) {
            return;
        }
        counters.get(category).add(count);
        if (metrics != null) {
            metrics.recordPushFailure(category.tag(), count);
        }
    }

    /**
     * 输出当前窗口的推送异常聚合汇总并清零窗口计数（不输出消息正文）。
     */
    public SummarySnapshot flushSummary() {
        long closed = counters.get(FailureCategory.CLOSED_CHANNEL).sumThenReset();
        long inactive = counters.get(FailureCategory.CHANNEL_INACTIVE).sumThenReset();
        long rejected = counters.get(FailureCategory.QUEUE_REJECTED).sumThenReset();
        long unknown = counters.get(FailureCategory.UNKNOWN_ERROR).sumThenReset();
        UnknownErrorSample sample = firstUnknownSample.getAndSet(null);
        SummarySnapshot snapshot = new SummarySnapshot(closed, inactive, rejected, unknown, sample);
        if (snapshot.total() > 0) {
            log.warn("群消息推送异常{}s汇总: closed_channel={}, channel_inactive={}, queue_rejected={}, unknown_error={}",
                    properties.getFailureLogSummaryIntervalSeconds(), closed, inactive, rejected, unknown);
            if (sample != null) {
                log.warn("群消息推送未知异常首个样本(已脱敏正文): type={}, senderId={}, receiverId={}, message={}",
                        sample.exceptionClass(), sample.senderId(), sample.receiverId(), sample.message(), sample.cause());
            }
        }
        return snapshot;
    }

    private static Throwable unwrap(Throwable cause) {
        Throwable current = cause;
        int depth = 0;
        while (current != null && depth < 8
                && (current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
            depth++;
        }
        return current;
    }

    public Map<FailureCategory, Long> currentWindowSnapshot() {
        EnumMap<FailureCategory, Long> snap = new EnumMap<>(FailureCategory.class);
        for (FailureCategory category : FailureCategory.values()) {
            snap.put(category, counters.get(category).sum());
        }
        return snap;
    }
}
