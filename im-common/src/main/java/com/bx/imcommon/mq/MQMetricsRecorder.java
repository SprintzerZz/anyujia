package com.bx.imcommon.mq;

/**
 * Optional telemetry hook for Kafka publishing, consumption, errors, and DLQ routing.
 * Implementations in im-platform / im-server can bridge these callbacks to Micrometer / Prometheus.
 */
public interface MQMetricsRecorder {

    MQMetricsRecorder NOOP = new MQMetricsRecorder() {};

    default void recordPublish(String topic, boolean success, long durationNanos) {
    }

    /** P2-05 观察调用线程（含 Netty EventLoop）同步序列化 Kafka 载荷的耗时与字节数 */
    default void recordSerialize(String topic, long durationNanos, int payloadBytes) {
    }

    default void recordConsumeBatch(String topic, int recordCount, long durationNanos) {
    }

    default void recordConsumeError(String topic) {
    }

    default void recordDlqPublish(String dlqTopic) {
    }

    default void recordDlqPublishAttempt(String dlqTopic) {
    }

    default void recordDlqPublishSuccess(String dlqTopic) {
        recordDlqPublish(dlqTopic);
    }

    default void recordDlqPublishFailure(String dlqTopic) {
    }

    default void registerConsumerConcurrency(String topic, int concurrency) {
    }
}
