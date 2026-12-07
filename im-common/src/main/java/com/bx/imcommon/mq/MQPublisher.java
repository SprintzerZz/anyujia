package com.bx.imcommon.mq;

import com.alibaba.fastjson.JSON;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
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
    /**
     * KafkaTemplate.send and topic creation can block for up to max.block.ms when the broker is unreachable.
     * A single dispatcher thread keeps that wait off caller threads (Netty event loops) and preserves the
     * per-JVM send order that the single-partition node topics rely on.
     */
    private final ThreadPoolExecutor dispatcher = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(QUEUE_CAPACITY), r -> {
                Thread thread = new Thread(r, "kafka-publisher");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    public MQPublisher(KafkaTemplate<String, byte[]> kafkaTemplate, MQTopology topology,
                       @Value("${im.kafka.send-timeout-ms:5000}") long sendTimeoutMs) {
        this.kafkaTemplate = kafkaTemplate;
        this.topology = topology;
        this.sendTimeoutMs = sendTimeoutMs;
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
        byte[] body = JSON.toJSONBytes(payload);
        try {
            dispatcher.execute(() -> doSend(queue, key, body, future));
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    private void doSend(String queue, String key, byte[] body, CompletableFuture<Void> future) {
        try {
            // Node topics are created by their owning im-server; creating them here would resurrect topics
            // of dead nodes that the cleanup task has removed.
            if (!topology.isNodeQueue(queue)) {
                topology.ensureTopic(queue);
            }
            kafkaTemplate.send(topology.topicName(queue), key, body).whenComplete((result, error) -> {
                if (error != null) {
                    future.completeExceptionally(error);
                } else {
                    future.complete(null);
                }
            });
        } catch (Exception e) {
            future.completeExceptionally(e);
        }
    }

    @PreDestroy
    public void shutdown() {
        dispatcher.shutdown();
        try {
            if (!dispatcher.awaitTermination(10, TimeUnit.SECONDS)) {
                log.warn("Kafka 投递线程未在超时时间内结束, 剩余消息:{}", dispatcher.getQueue().size());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
