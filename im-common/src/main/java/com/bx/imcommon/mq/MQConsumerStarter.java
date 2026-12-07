package com.bx.imcommon.mq;

import com.alibaba.fastjson.JSON;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.ResolvableType;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.BatchMessageListener;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.stereotype.Component;
import org.springframework.util.backoff.FixedBackOff;

import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Starts consumers once they report ready (im-server consumers need the server id and ports).
 * As a SmartLifecycle it stops before any bean is destroyed, so listeners never run against already
 * shut-down executors or Netty servers. Its phase sits just below im-server's GracefulShutdown, which
 * drains connections first while consumers keep delivering.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MQConsumerStarter implements SmartLifecycle {
    private final List<MQConsumer<?>> consumers;
    private final ConsumerFactory<String, byte[]> consumerFactory;
    private final KafkaTemplate<String, byte[]> kafkaTemplate;
    private final MQTopology topology;
    private final Set<MQConsumer<?>> started = ConcurrentHashMap.newKeySet();
    private final List<KafkaMessageListenerContainer<String, byte[]>> containers = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService scheduler;
    private volatile boolean running;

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
        containers.forEach(KafkaMessageListenerContainer::stop);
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
        Type type = payloadType(consumer.getClass());
        ContainerProperties properties = new ContainerProperties(topic);
        properties.setGroupId(topology.groupId(topic));
        properties.setAckMode(ContainerProperties.AckMode.BATCH);
        properties.setMessageListener((BatchMessageListener<String, byte[]>) records ->
                dispatch(consumer, type, records));
        KafkaMessageListenerContainer<String, byte[]> container =
                new KafkaMessageListenerContainer<>(consumerFactory, properties);
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (record, error) -> new TopicPartition(topology.dlqTopic(record.topic()), record.partition()));
        recoverer.setFailIfSendResultIsError(true);
        DefaultErrorHandler errorHandler =
                new DefaultErrorHandler(recoverer, new FixedBackOff(1000L, consumer.retries()));
        errorHandler.setCommitRecovered(true);
        container.setCommonErrorHandler(errorHandler);
        container.start();
        containers.add(container);
        started.add(consumer);
        log.info("Kafka 消费者启动, topic:{}", topic);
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

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void dispatch(MQConsumer consumer, Type type, List<ConsumerRecord<String, byte[]>> records) {
        List<Object> batch = new ArrayList<>(records.size());
        for (int i = 0; i < records.size(); i++) {
            try {
                batch.add(JSON.parseObject(records.get(i).value(), type));
            } catch (RuntimeException e) {
                // The error handler treats records before the failed index as processed, so consume them first.
                if (!batch.isEmpty()) {
                    consumer.onMessage(batch);
                }
                throw new BatchListenerFailedException("消息反序列化失败, topic:" + records.get(i).topic(), e, i);
            }
        }
        consumer.onMessage(batch);
    }
}
