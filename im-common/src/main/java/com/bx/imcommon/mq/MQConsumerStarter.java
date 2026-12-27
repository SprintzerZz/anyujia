package com.bx.imcommon.mq;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONException;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.ResolvableType;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.BatchMessageListener;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.stereotype.Component;
import org.springframework.util.backoff.FixedBackOff;

import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Starts Kafka consumer containers once consumers report ready (im-server consumers need serverId and ports).
 *
 * <p>P2 evolution: uses {@link ConcurrentMessageListenerContainer} so multi-partition node topics and shared
 * topics are consumed in parallel up to the topic's partition count, while keeping per-partition batch ordering
 * and SmartLifecycle shutdown ordering just below im-server's GracefulShutdown.
 */
@Slf4j
@Component
public class MQConsumerStarter implements SmartLifecycle {
    private final List<MQConsumer<?>> consumers;
    private final ConsumerFactory<String, byte[]> consumerFactory;
    private final KafkaTemplate<String, byte[]> kafkaTemplate;
    private final MQTopology topology;
    private final int nodeConsumerConcurrency;
    private final int sharedConsumerConcurrency;
    private final long dlqSendTimeoutMs;
    private final MQMetricsRecorder metricsRecorder;
    private final Set<MQConsumer<?>> started = ConcurrentHashMap.newKeySet();
    private final List<ConcurrentMessageListenerContainer<String, byte[]>> containers = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService scheduler;
    private volatile boolean running;

    @Autowired
    public MQConsumerStarter(List<MQConsumer<?>> consumers,
                             ConsumerFactory<String, byte[]> consumerFactory,
                             KafkaTemplate<String, byte[]> kafkaTemplate,
                             MQTopology topology,
                             @Value("${im.kafka.node-consumer-concurrency:4}") int nodeConsumerConcurrency,
                             @Value("${im.kafka.shared-consumer-concurrency:2}") int sharedConsumerConcurrency,
                             @Value("${im.kafka.send-timeout-ms:5000}") long dlqSendTimeoutMs,
                             ObjectProvider<MQMetricsRecorder> metricsRecorderProvider) {
        this(consumers, consumerFactory, kafkaTemplate, topology, nodeConsumerConcurrency, sharedConsumerConcurrency,
                dlqSendTimeoutMs, metricsRecorderProvider == null ? MQMetricsRecorder.NOOP
                        : metricsRecorderProvider.getIfAvailable(() -> MQMetricsRecorder.NOOP));
    }

    MQConsumerStarter(List<MQConsumer<?>> consumers,
                      ConsumerFactory<String, byte[]> consumerFactory,
                      KafkaTemplate<String, byte[]> kafkaTemplate,
                      MQTopology topology,
                      int nodeConsumerConcurrency,
                      int sharedConsumerConcurrency,
                      MQMetricsRecorder metricsRecorder) {
        this(consumers, consumerFactory, kafkaTemplate, topology, nodeConsumerConcurrency, sharedConsumerConcurrency,
                5000L, metricsRecorder);
    }

    MQConsumerStarter(List<MQConsumer<?>> consumers,
                      ConsumerFactory<String, byte[]> consumerFactory,
                      KafkaTemplate<String, byte[]> kafkaTemplate,
                      MQTopology topology,
                      int nodeConsumerConcurrency,
                      int sharedConsumerConcurrency,
                      long dlqSendTimeoutMs,
                      MQMetricsRecorder metricsRecorder) {
        this.consumers = consumers;
        this.consumerFactory = consumerFactory;
        this.kafkaTemplate = kafkaTemplate;
        this.topology = topology;
        this.nodeConsumerConcurrency = Math.max(1, nodeConsumerConcurrency);
        this.sharedConsumerConcurrency = Math.max(1, sharedConsumerConcurrency);
        this.dlqSendTimeoutMs = Math.max(500L, dlqSendTimeoutMs);
        this.metricsRecorder = metricsRecorder == null ? MQMetricsRecorder.NOOP : metricsRecorder;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "kafka-consumer-starter");
            thread.setDaemon(true);
            return thread;
        });
        running = true;
        scheduler.scheduleWithFixedDelay(this::startReadyConsumers, 0, 1, TimeUnit.SECONDS);
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        scheduler.shutdownNow();
        try {
            scheduler.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        containers.forEach(ConcurrentMessageListenerContainer::stop);
        containers.clear();
        started.clear();
        log.info("Kafka 消费者已停止");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * 比默认 phase 小,让 im-server 的优雅下线(默认 phase)先排空连接,排空期间消费者仍在投递消息
     */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    int resolveConcurrency(MQConsumer<?> consumer, String queue) {
        int desired = consumer.concurrency() > 0
                ? consumer.concurrency()
                : (topology.isNodeQueue(queue) ? nodeConsumerConcurrency : sharedConsumerConcurrency);
        int maxPartitions = Math.max(1, topology.partitionsFor(queue));
        return Math.max(1, Math.min(desired, maxPartitions));
    }

    private void startReadyConsumers() {
        for (MQConsumer<?> consumer : consumers) {
            if (!running) {
                return;
            }
            if (started.contains(consumer)) {
                continue;
            }
            try {
                if (!consumer.isReady()) {
                    continue;
                }
                startConsumer(consumer);
            } catch (Exception e) {
                log.error("Kafka 消费者启动失败, queue:{}", consumer.queueName(), e);
            }
        }
        if (started.size() == consumers.size()) {
            scheduler.shutdown();
        }
    }

    private void startConsumer(MQConsumer<?> consumer) {
        String queue = consumer.queueName();
        topology.ensureTopic(queue);
        String topic = topology.topicName(queue);
        int concurrency = resolveConcurrency(consumer, queue);
        Type type = payloadType(consumer.getClass());
        ContainerProperties properties = new ContainerProperties(topic);
        properties.setGroupId(topology.groupId(topic));
        properties.setAckMode(ContainerProperties.AckMode.BATCH);
        properties.setMessageListener((BatchMessageListener<String, byte[]>) records ->
                dispatch(consumer, topic, type, records));
        ConcurrentMessageListenerContainer<String, byte[]> container =
                new ConcurrentMessageListenerContainer<>(consumerFactory, properties);
        container.setConcurrency(concurrency);
        DeadLetterPublishingRecoverer recoverer = createDlqRecoverer();
        DefaultErrorHandler errorHandler = createErrorHandler(recoverer, consumer.retries());
        container.setCommonErrorHandler(errorHandler);
        container.start();
        containers.add(container);
        started.add(consumer);
        metricsRecorder.registerConsumerConcurrency(topic, concurrency);
        log.info("Kafka 消费者启动, topic:{}, concurrency:{}, partitions:{}",
                topic, concurrency, topology.partitionsFor(queue));
    }

    DeadLetterPublishingRecoverer createDlqRecoverer() {
        TrackingDeadLetterPublishingRecoverer recoverer =
                new TrackingDeadLetterPublishingRecoverer(kafkaTemplate, topology, metricsRecorder);
        recoverer.setFailIfSendResultIsError(true);
        recoverer.setWaitForSendResultTimeout(Duration.ofMillis(dlqSendTimeoutMs));
        return recoverer;
    }

    DefaultErrorHandler createErrorHandler(DeadLetterPublishingRecoverer recoverer, int retries) {
        DefaultErrorHandler errorHandler =
                new DefaultErrorHandler(recoverer, new FixedBackOff(1000L, Math.max(0, retries)));
        errorHandler.setCommitRecovered(true);
        // 永久反序列化/格式错误无需无效重试，直接进入 DLQ；瞬态基础设施异常按 retries 退避重试
        errorHandler.addNotRetryableExceptions(MessageDeserializationException.class, JSONException.class);
        return errorHandler;
    }

    /**
     * getType() returns the declared type, which is still a type variable when the consumer extends an
     * intermediate generic base (e.g. AbstractPullMessageTask<T>); fastjson would then yield JSONObject.
     */
    static Type payloadType(Class<?> consumerClass) {
        ResolvableType generic = ResolvableType.forClass(consumerClass).as(MQConsumer.class).getGeneric(0);
        Type type = generic.getType();
        if (type instanceof TypeVariable) {
            return generic.resolve(Object.class);
        }
        return type;
    }

    /**
     * P3-01 批量消费异常隔离：
     * <ul>
     *     <li>正常批次整批反序列化并一次交付 {@code consumer.onMessage(batch)}，保持零额外开销。</li>
     *     <li>遇到坏记录 {@code badIndex} 时，先将有效前缀 {@code [0, badIndex)} 交付业务消费：
     *         前缀若失败，直接抛出前缀实际失败异常（不提前提交未处理的记录）；
     *         前缀成功后，再以 {@code badIndex} 抛出 {@link BatchListenerFailedException}，
     *         让 Spring Kafka 仅提交已成功消费的前缀、单独恢复/死信坏记录，并重投后续记录。</li>
     * </ul>
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    void dispatch(MQConsumer consumer, String topic, Type type, List<ConsumerRecord<String, byte[]>> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        long startNanos = System.nanoTime();
        List<Object> batch = new ArrayList<>(records.size());
        int badIndex = -1;
        RuntimeException badError = null;
        for (int i = 0; i < records.size(); i++) {
            try {
                byte[] value = records.get(i).value();
                if (value == null || value.length == 0) {
                    throw new MessageDeserializationException("消息体为空, offset:" + records.get(i).offset());
                }
                Object parsed = JSON.parseObject(value, type);
                if (parsed == null) {
                    throw new MessageDeserializationException("消息体反序列化结果为 null, offset:" + records.get(i).offset());
                }
                batch.add(parsed);
            } catch (RuntimeException e) {
                badIndex = i;
                badError = (e instanceof MessageDeserializationException)
                        ? e
                        : new MessageDeserializationException("消息反序列化失败, offset:" + records.get(i).offset(), e);
                break;
            }
        }
        if (badIndex >= 0) {
            if (!batch.isEmpty()) {
                try {
                    consumer.onMessage(batch);
                    metricsRecorder.recordConsumeBatch(topic, batch.size(), System.nanoTime() - startNanos);
                } catch (RuntimeException prefixError) {
                    metricsRecorder.recordConsumeError(topic);
                    throw prefixError;
                }
            }
            metricsRecorder.recordConsumeError(topic);
            throw new BatchListenerFailedException("消息反序列化失败, queue:" + consumer.queueName(), badError, badIndex);
        }
        try {
            consumer.onMessage(batch);
            metricsRecorder.recordConsumeBatch(topic, batch.size(), System.nanoTime() - startNanos);
        } catch (RuntimeException e) {
            metricsRecorder.recordConsumeError(topic);
            throw e;
        }
    }

    /** 标识永久性的消息格式/反序列化异常，与瞬态基础设施异常区分开，避免无意义重试。 */
    static final class MessageDeserializationException extends RuntimeException {
        MessageDeserializationException(String message) {
            super(message);
        }

        MessageDeserializationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * P3-02 DLQ 发送确认与指标拆分：
     * 仅在 Kafka Broker 确认写入成功后记录 success（与兼容旧指标 published），发送超时或异常时记录 failure 并抛回
     * DefaultErrorHandler，禁止提交故障记录的 offset。
     */
    static final class TrackingDeadLetterPublishingRecoverer extends DeadLetterPublishingRecoverer {
        private final MQMetricsRecorder metricsRecorder;

        TrackingDeadLetterPublishingRecoverer(KafkaTemplate<String, byte[]> kafkaTemplate,
                                              MQTopology topology,
                                              MQMetricsRecorder metricsRecorder) {
            super(kafkaTemplate, (record, error) ->
                    new TopicPartition(topology.dlqTopic(record.topic()), record.partition()));
            this.metricsRecorder = metricsRecorder == null ? MQMetricsRecorder.NOOP : metricsRecorder;
        }

        @Override
        protected void publish(ProducerRecord<Object, Object> outRecord,
                               KafkaOperations<Object, Object> kafkaTemplate,
                               ConsumerRecord<?, ?> inRecord) {
            String dlqTopic = outRecord.topic();
            metricsRecorder.recordDlqPublishAttempt(dlqTopic);
            try {
                super.publish(outRecord, kafkaTemplate, inRecord);
                metricsRecorder.recordDlqPublishSuccess(dlqTopic);
            } catch (RuntimeException e) {
                metricsRecorder.recordDlqPublishFailure(dlqTopic);
                log.error("Kafka DLQ 投递失败，拒绝提交原偏移量, origTopic:{}, partition:{}, offset:{}, dlqTopic:{}",
                        inRecord.topic(), inRecord.partition(), inRecord.offset(), dlqTopic, e);
                throw e;
            }
        }
    }
}
