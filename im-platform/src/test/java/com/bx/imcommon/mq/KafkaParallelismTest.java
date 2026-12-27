package com.bx.imcommon.mq;

import com.bx.imcommon.contant.IMRedisKey;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class KafkaParallelismTest {

    @Mock
    private KafkaAdmin kafkaAdmin;
    @Mock
    private KafkaTemplate<String, byte[]> kafkaTemplate;
    @Mock
    private ConsumerFactory<String, byte[]> consumerFactory;

    @MQListener(queue = IMRedisKey.IM_MESSAGE_GROUP_QUEUE, retries = 0)
    static class DefaultGroupConsumer extends MQConsumer<String> {
        @Override
        public String queueName() {
            return IMRedisKey.IM_MESSAGE_GROUP_QUEUE + ":1";
        }
    }

    @MQListener(queue = IMRedisKey.IM_MESSAGE_GROUP_QUEUE, retries = 0, concurrency = 12)
    static class HighConcurrencyConsumer extends MQConsumer<String> {
        @Override
        public String queueName() {
            return IMRedisKey.IM_MESSAGE_GROUP_QUEUE + ":2";
        }
    }

    @MQListener(queue = IMRedisKey.IM_RESULT_GROUP_QUEUE, retries = 2)
    static class SharedResultConsumer extends MQConsumer<String> {
    }

    @Test
    void nodeTopicsAndDlqUseConfiguredMultiPartitionCount() {
        MQTopology topology = new MQTopology(kafkaAdmin, (short) 1, 6, 4);
        String nodeQueue = IMRedisKey.IM_MESSAGE_GROUP_QUEUE + ":1";

        assertEquals(6, topology.partitionsFor(nodeQueue));
        assertEquals(4, topology.partitionsFor(IMRedisKey.IM_RESULT_GROUP_QUEUE));

        topology.ensureTopic(nodeQueue);

        ArgumentCaptor<NewTopic> captor = ArgumentCaptor.forClass(NewTopic.class);
        verify(kafkaAdmin).createOrModifyTopics(captor.capture(), captor.capture());
        List<NewTopic> topics = captor.getAllValues();
        assertEquals(2, topics.size());
        assertEquals("im.message.group.1", topics.get(0).name());
        assertEquals(6, topics.get(0).numPartitions());
        assertEquals("im.message.group.1.dlq", topics.get(1).name());
        assertEquals(6, topics.get(1).numPartitions());
    }

    @Test
    void consumerConcurrencyAutoResolvesAndClampsToPartitionCount() {
        MQTopology topology = new MQTopology(kafkaAdmin, (short) 1, 4, 4);
        MQConsumerStarter starter = new MQConsumerStarter(
                Collections.emptyList(), consumerFactory, kafkaTemplate, topology, 4, 2, MQMetricsRecorder.NOOP);

        DefaultGroupConsumer nodeConsumer = new DefaultGroupConsumer();
        HighConcurrencyConsumer overRequested = new HighConcurrencyConsumer();
        SharedResultConsumer sharedConsumer = new SharedResultConsumer();

        assertEquals(4, starter.resolveConcurrency(nodeConsumer, nodeConsumer.queueName()));
        // Requested 12 > 4 partitions, must clamp to 4 to avoid idle Kafka consumer threads
        assertEquals(4, starter.resolveConcurrency(overRequested, overRequested.queueName()));
        assertEquals(2, starter.resolveConcurrency(sharedConsumer, sharedConsumer.queueName()));
    }

    @Test
    void stripedPublisherPreservesPerKeyOrderAndDistributesAcrossStripes() throws Exception {
        MQTopology topology = new MQTopology(kafkaAdmin, (short) 1, 4, 4);
        List<Integer> observedOrder = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch latch = new CountDownLatch(20);
        when(kafkaTemplate.send(anyString(), any(), any(byte[].class))).thenAnswer(inv -> {
            byte[] body = inv.getArgument(2);
            String str = new String(body);
            observedOrder.add(Integer.parseInt(str));
            latch.countDown();
            return CompletableFuture.completedFuture((SendResult<String, byte[]>) null);
        });

        MQPublisher publisher = new MQPublisher(kafkaTemplate, topology, 5000, 4, MQMetricsRecorder.NOOP);
        try {
            String queue = IMRedisKey.IM_MESSAGE_GROUP_QUEUE + ":1";
            // Same key always lands on the exact same stripe
            int stripeA = MQPublisher.stripeIndex(queue, "g:301", 4);
            for (int i = 0; i < 10; i++) {
                assertEquals(stripeA, MQPublisher.stripeIndex(queue, "g:301", 4));
            }
            // Different group keys spread across multiple stripes
            Set<Integer> stripes = new HashSet<>();
            for (int g = 1; g <= 50; g++) {
                stripes.add(MQPublisher.stripeIndex(queue, "g:" + g, 4));
            }
            assertTrue(stripes.size() >= 3);

            // Strict FIFO submission for a single group key
            for (int seq = 1; seq <= 20; seq++) {
                publisher.sendAsync(queue, "g:301", seq);
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 20; i++) {
                assertEquals(i + 1, observedOrder.get(i));
            }
        } finally {
            publisher.shutdown();
        }
    }
}
