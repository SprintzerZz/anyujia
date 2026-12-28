package com.bx.imcommon.mq;

import com.alibaba.fastjson.JSON;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Slf4j
@Component
public class MQPublisher {
    private static final int QUEUE_CAPACITY = 100_000;

    private final KafkaTemplate<String, byte[]> kafkaTemplate;
    private final MQTopology topology;
    private final long sendTimeoutMs;
    private final MQMetricsRecorder metricsRecorder;
    /**
     * Partition-key-striped single-thread executors keep KafkaTemplate.send() off caller threads
     * (Netty event loops / HTTP workers) while preserving strict per-(queue, key) FIFO submission order
     * and scaling publish throughput linearly across multiple partitions and conversations.
     */
    private final ThreadPoolExecutor[] dispatchers;

    public MQPublisher(KafkaTemplate<String, byte[]> kafkaTemplate, MQTopology topology, long sendTimeoutMs) {
        this(kafkaTemplate, topology, sendTimeoutMs, 4, MQMetricsRecorder.NOOP);
    }

    @Autowired
    public MQPublisher(KafkaTemplate<String, byte[]> kafkaTemplate,
                       MQTopology topology,
                       @Value("${im.kafka.send-timeout-ms:5000}") long sendTimeoutMs,
                       @Value("${im.kafka.publisher-threads:4}") int publisherThreads,
                       ObjectProvider<MQMetricsRecorder> metricsRecorderProvider) {
        this(kafkaTemplate, topology, sendTimeoutMs, publisherThreads,
                metricsRecorderProvider == null ? MQMetricsRecorder.NOOP
                        : metricsRecorderProvider.getIfAvailable(() -> MQMetricsRecorder.NOOP));
    }

    MQPublisher(KafkaTemplate<String, byte[]> kafkaTemplate,
                MQTopology topology,
                long sendTimeoutMs,
                int publisherThreads,
                MQMetricsRecorder metricsRecorder) {
        this.kafkaTemplate = kafkaTemplate;
        this.topology = topology;
        this.sendTimeoutMs = sendTimeoutMs;
        this.metricsRecorder = metricsRecorder == null ? MQMetricsRecorder.NOOP : metricsRecorder;
        int stripes = Math.max(1, Math.min(32, publisherThreads));
        int perStripeCapacity = Math.max(4_096, QUEUE_CAPACITY / stripes);
        this.dispatchers = new ThreadPoolExecutor[stripes];
        for (int i = 0; i < stripes; i++) {
            final int idx = i;
            this.dispatchers[i] = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(perStripeCapacity), r -> {
                        Thread thread = new Thread(r, "kafka-publisher-" + idx);
                        thread.setDaemon(true);
                        return thread;
                    }, new ThreadPoolExecutor.AbortPolicy());
        }
    }

    public int getPublisherThreads() {
        return dispatchers.length;
    }

    static int stripeIndex(String queue, String key, int stripes) {
        if (stripes <= 1) {
            return 0;
        }
        String routing = (key != null && !key.isEmpty()) ? (queue + "#" + key) : queue;
        return (routing.hashCode() & Integer.MAX_VALUE) % stripes;
    }

    public long getSendTimeoutMs() {
        return sendTimeoutMs;
    }

    /** Waits for the broker acknowledgement and throws if the message could not be delivered. */
    public void send(String queue, Object payload) {
        send(queue, null, payload);
    }

    public void send(String queue, String key, Object payload) {
        try {
            submit(queue, key, payload).get(sendTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Kafka 投递被中断, queue:" + queue, e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Kafka 投递失败, queue:" + queue, e.getCause());
        } catch (TimeoutException e) {
            throw new IllegalStateException("Kafka 投递超时, queue:" + queue, e);
        }
    }

    /** Never blocks the caller; failures are logged and reported through the returned future. */
    public CompletableFuture<Void> sendAsync(String queue, Object payload) {
        return sendAsync(queue, null, payload);
    }

    public CompletableFuture<Void> sendAsync(String queue, String key, Object payload) {
        CompletableFuture<Void> future = submit(queue, key, payload);
        future.whenComplete((result, error) -> {
            if (error != null) {
                log.error("Kafka 投递失败, queue:{}", queue, error);
            }
        });
        return future;
    }

    private CompletableFuture<Void> submit(String queue, String key, Object payload) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        // Serialize on the caller thread so later mutations of the payload cannot leak into the message.
        long serStartNanos = System.nanoTime();
        byte[] body = JSON.toJSONBytes(payload);
        long serElapsedNanos = System.nanoTime() - serStartNanos;
        metricsRecorder.recordSerialize(topology.topicName(queue), serElapsedNanos, body.length);
        long startNanos = System.nanoTime();
        ThreadPoolExecutor stripe = dispatchers[stripeIndex(queue, key, dispatchers.length)];
        try {
            stripe.execute(() -> doSend(queue, key, body, startNanos, future));
        } catch (RejectedExecutionException e) {
            metricsRecorder.recordPublish(topology.topicName(queue), false, System.nanoTime() - startNanos);
            future.completeExceptionally(e);
        }
        return future;
    }

    private void doSend(String queue, String key, byte[] body, long startNanos, CompletableFuture<Void> future) {
        String topic = topology.topicName(queue);
        try {
            // Node topics are created by their owning im-server; creating them here would resurrect topics
            // of dead nodes that the cleanup task has removed.
            if (!topology.isNodeQueue(queue)) {
                topology.ensureTopic(queue);
            }
            kafkaTemplate.send(topic, key, body).whenComplete((result, error) -> {
                long elapsed = System.nanoTime() - startNanos;
                if (error != null) {
                    metricsRecorder.recordPublish(topic, false, elapsed);
                    future.completeExceptionally(error);
                } else {
                    metricsRecorder.recordPublish(topic, true, elapsed);
                    future.complete(null);
                }
            });
        } catch (Exception e) {
            metricsRecorder.recordPublish(topic, false, System.nanoTime() - startNanos);
            future.completeExceptionally(e);
        }
    }

    @PreDestroy
    public void shutdown() {
        for (ThreadPoolExecutor dispatcher : dispatchers) {
            dispatcher.shutdown();
        }
        for (int i = 0; i < dispatchers.length; i++) {
            try {
                if (!dispatchers[i].awaitTermination(10, TimeUnit.SECONDS)) {
                    log.warn("Kafka 投递线程 kafka-publisher-{} 未在超时时间内结束, 剩余消息:{}",
                            i, dispatchers[i].getQueue().size());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }
}
