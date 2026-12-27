package com.bx.imcommon.mq;

import com.alibaba.fastjson.JSON;
import com.bx.imcommon.contant.IMRedisKey;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.SendResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3-01（Kafka 批量消费异常隔离）与 P3-02（DLQ 发送确认与指标拆分）单元测试。
 */
@ExtendWith(MockitoExtension.class)
class MQConsumerBatchIsolationAndDlqTest {

    @Mock
    private KafkaAdmin kafkaAdmin;
    @Mock
    private KafkaTemplate<String, byte[]> kafkaTemplate;
    @Mock
    private ConsumerFactory<String, byte[]> consumerFactory;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    static class SamplePayload {
        private String id;
    }

    @MQListener(queue = IMRedisKey.IM_MESSAGE_GROUP_QUEUE, retries = 0)
    static class RecordingConsumer extends MQConsumer<SamplePayload> {
        final List<String> processed = new ArrayList<>();
        String failOnId;

        @Override
        public void onMessage(SamplePayload data) {
            if (failOnId != null && failOnId.equals(data.getId())) {
                throw new IllegalStateException("business fail on " + data.getId());
            }
            processed.add(data.getId());
        }
    }

    static class RecordingMetrics implements MQMetricsRecorder {
        final AtomicInteger consumeBatches = new AtomicInteger();
        final AtomicInteger consumeRecords = new AtomicInteger();
        final AtomicInteger consumeErrors = new AtomicInteger();
        final AtomicInteger dlqAttempt = new AtomicInteger();
        final AtomicInteger dlqSuccess = new AtomicInteger();
        final AtomicInteger dlqFailure = new AtomicInteger();

        @Override
        public void recordConsumeBatch(String topic, int recordCount, long durationNanos) {
            consumeBatches.incrementAndGet();
            consumeRecords.addAndGet(recordCount);
        }

        @Override
        public void recordConsumeError(String topic) {
            consumeErrors.incrementAndGet();
        }

        @Override
        public void recordDlqPublishAttempt(String dlqTopic) {
            dlqAttempt.incrementAndGet();
        }

        @Override
        public void recordDlqPublishSuccess(String dlqTopic) {
            dlqSuccess.incrementAndGet();
        }

        @Override
        public void recordDlqPublishFailure(String dlqTopic) {
            dlqFailure.incrementAndGet();
        }
    }

    private ConsumerRecord<String, byte[]> jsonRecord(String topic, int partition, long offset, String id) {
        byte[] bytes = JSON.toJSONBytes(new SamplePayload(id));
        return new ConsumerRecord<>(topic, partition, offset, "g:101", bytes);
    }

    private ConsumerRecord<String, byte[]> rawRecord(String topic, int partition, long offset, byte[] bytes) {
        return new ConsumerRecord<>(topic, partition, offset, "g:101", bytes);
    }

    @Test
    void middlePoisonRecordProcessesValidPrefixBeforeThrowingIndex() {
        MQTopology topology = new MQTopology(kafkaAdmin, (short) 1, 4, 4);
        RecordingMetrics metrics = new RecordingMetrics();
        MQConsumerStarter starter = new MQConsumerStarter(
                Collections.emptyList(), consumerFactory, kafkaTemplate, topology, 4, 2, 1000L, metrics);
        RecordingConsumer consumer = new RecordingConsumer();

        // [A, B, BAD_JSON, D, E]
        List<ConsumerRecord<String, byte[]>> records = List.of(
                jsonRecord("im.message.group.1", 0, 10, "A"),
                jsonRecord("im.message.group.1", 0, 11, "B"),
                rawRecord("im.message.group.1", 0, 12, "{broken-json".getBytes(StandardCharsets.UTF_8)),
                jsonRecord("im.message.group.1", 0, 13, "D"),
                jsonRecord("im.message.group.1", 0, 14, "E")
        );

        BatchListenerFailedException ex = assertThrows(BatchListenerFailedException.class,
                () -> starter.dispatch(consumer, "im.message.group.1", SamplePayload.class, records));

        // 坏消息索引为 2，且前缀 A、B 必须在抛异常提交偏移量之前已完成业务消费
        assertEquals(2, ex.getIndex());
        assertEquals(List.of("A", "B"), consumer.processed);
        assertInstanceOf(MQConsumerStarter.MessageDeserializationException.class, ex.getCause());
        assertEquals(2, metrics.consumeRecords.get());
        assertEquals(1, metrics.consumeErrors.get());

        // 模拟 Spring Kafka 跳过已死信的索引 2 后重投 [D, E]
        starter.dispatch(consumer, "im.message.group.1", SamplePayload.class, records.subList(3, 5));
        assertEquals(List.of("A", "B", "D", "E"), consumer.processed);
    }

    @Test
    void headAndTailPoisonRecordsReportExactIndices() {
        MQTopology topology = new MQTopology(kafkaAdmin, (short) 1, 4, 4);
        RecordingMetrics metrics = new RecordingMetrics();
        MQConsumerStarter starter = new MQConsumerStarter(
                Collections.emptyList(), consumerFactory, kafkaTemplate, topology, 4, 2, 1000L, metrics);

        // 首条坏记录：空字节数组
        RecordingConsumer headConsumer = new RecordingConsumer();
        List<ConsumerRecord<String, byte[]>> headBad = List.of(
                rawRecord("im.message.group.1", 1, 0, new byte[0]),
                jsonRecord("im.message.group.1", 1, 1, "A")
        );
        BatchListenerFailedException headEx = assertThrows(BatchListenerFailedException.class,
                () -> starter.dispatch(headConsumer, "im.message.group.1", SamplePayload.class, headBad));
        assertEquals(0, headEx.getIndex());
        assertEquals(List.of(), headConsumer.processed);

        // 尾条坏记录：JSON "null"
        RecordingConsumer tailConsumer = new RecordingConsumer();
        List<ConsumerRecord<String, byte[]>> tailBad = List.of(
                jsonRecord("im.message.group.1", 2, 0, "A"),
                jsonRecord("im.message.group.1", 2, 1, "B"),
                rawRecord("im.message.group.1", 2, 2, "null".getBytes(StandardCharsets.UTF_8))
        );
        BatchListenerFailedException tailEx = assertThrows(BatchListenerFailedException.class,
                () -> starter.dispatch(tailConsumer, "im.message.group.1", SamplePayload.class, tailBad));
        assertEquals(2, tailEx.getIndex());
        assertEquals(List.of("A", "B"), tailConsumer.processed);
    }

    @Test
    void prefixBusinessFailureReportsBusinessIndexRatherThanLaterPoisonIndex() {
        MQTopology topology = new MQTopology(kafkaAdmin, (short) 1, 4, 4);
        RecordingMetrics metrics = new RecordingMetrics();
        MQConsumerStarter starter = new MQConsumerStarter(
                Collections.emptyList(), consumerFactory, kafkaTemplate, topology, 4, 2, 1000L, metrics);
        RecordingConsumer consumer = new RecordingConsumer();
        consumer.failOnId = "B";

        List<ConsumerRecord<String, byte[]>> records = List.of(
                jsonRecord("im.message.group.1", 0, 20, "A"),
                jsonRecord("im.message.group.1", 0, 21, "B"),
                rawRecord("im.message.group.1", 0, 22, "not-json".getBytes(StandardCharsets.UTF_8)),
                jsonRecord("im.message.group.1", 0, 23, "D")
        );

        BatchListenerFailedException ex = assertThrows(BatchListenerFailedException.class,
                () -> starter.dispatch(consumer, "im.message.group.1", SamplePayload.class, records));

        // 必须上报索引 1（B 的业务失败），绝不能误报索引 2 导致 B 被静默提交跳过
        assertEquals(1, ex.getIndex());
        assertEquals(List.of("A"), consumer.processed);
        assertEquals(1, metrics.consumeErrors.get());
    }

    @Test
    @SuppressWarnings("unchecked")
    void dlqRecovererRecordsSuccessOnlyAfterBrokerAckAndPreservesPartition() {
        MQTopology topology = new MQTopology(kafkaAdmin, (short) 1, 4, 4);
        RecordingMetrics metrics = new RecordingMetrics();
        MQConsumerStarter starter = new MQConsumerStarter(
                Collections.emptyList(), consumerFactory, kafkaTemplate, topology, 4, 2, 1000L, metrics);

        DeadLetterPublishingRecoverer recoverer = starter.createDlqRecoverer();

        when(kafkaTemplate.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            ProducerRecord<String, byte[]> out = inv.getArgument(0);
            RecordMetadata meta = new RecordMetadata(
                    new TopicPartition(out.topic(), out.partition()), 0L, 0, 0L, 0, 0);
            SendResult<String, byte[]> sendResult = new SendResult<>(out, meta);
            return CompletableFuture.completedFuture(sendResult);
        });

        for (int p = 0; p < 4; p++) {
            ConsumerRecord<String, byte[]> poison =
                    rawRecord("im.message.group.1", p, 100L + p, "{bad}".getBytes(StandardCharsets.UTF_8));
            recoverer.accept(poison, new MQConsumerStarter.MessageDeserializationException("bad json"));
        }

        ArgumentCaptor<ProducerRecord<String, byte[]>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, times(4)).send(captor.capture());
        List<ProducerRecord<String, byte[]>> sent = captor.getAllValues();
        for (int p = 0; p < 4; p++) {
            assertEquals("im.message.group.1.dlq", sent.get(p).topic());
            assertEquals(p, sent.get(p).partition());
        }
        assertEquals(4, metrics.dlqAttempt.get());
        assertEquals(4, metrics.dlqSuccess.get());
        assertEquals(0, metrics.dlqFailure.get());
    }

    @Test
    @SuppressWarnings("unchecked")
    void dlqSendFailureIncrementsFailureMetricAndThrowsSoOffsetIsNotCommitted() {
        MQTopology topology = new MQTopology(kafkaAdmin, (short) 1, 4, 4);
        RecordingMetrics metrics = new RecordingMetrics();
        MQConsumerStarter starter = new MQConsumerStarter(
                Collections.emptyList(), consumerFactory, kafkaTemplate, topology, 4, 2, 500L, metrics);

        DeadLetterPublishingRecoverer recoverer = starter.createDlqRecoverer();
        CompletableFuture<SendResult<Object, Object>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("broker down"));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn((CompletableFuture) failedFuture);

        ConsumerRecord<String, byte[]> poison =
                rawRecord("im.message.group.1", 2, 55L, "{bad}".getBytes(StandardCharsets.UTF_8));

        assertThrows(KafkaException.class,
                () -> recoverer.accept(poison, new MQConsumerStarter.MessageDeserializationException("bad json")));

        assertEquals(1, metrics.dlqAttempt.get());
        assertEquals(0, metrics.dlqSuccess.get());
        assertEquals(1, metrics.dlqFailure.get());
    }

    @Test
    void errorHandlerMarksDeserializationExceptionAsNonRetryable() {
        MQTopology topology = new MQTopology(kafkaAdmin, (short) 1, 4, 4);
        MQConsumerStarter starter = new MQConsumerStarter(
                Collections.emptyList(), consumerFactory, kafkaTemplate, topology, 4, 2, 1000L, MQMetricsRecorder.NOOP);
        DeadLetterPublishingRecoverer recoverer = mock(DeadLetterPublishingRecoverer.class);
        DefaultErrorHandler handler = starter.createErrorHandler(recoverer, 2);

        // 反序列化异常永久不可恢复，应立刻交由 recoverer，无需经过 2 次重试
        ConsumerRecord<String, byte[]> poison =
                rawRecord("im.message.group.1", 0, 1L, "{bad}".getBytes(StandardCharsets.UTF_8));
        handler.handleOne(new MQConsumerStarter.MessageDeserializationException("bad"), poison, null, null);
        verify(recoverer, times(1)).accept(any(), any(), any());
    }
}
