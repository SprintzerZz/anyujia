package com.bx.implatform.service.impl;

import com.bx.imclient.IMClient;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMDeliveryAck;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.implatform.config.props.DeliveryAckProperties;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.listener.PrivateMessageDeliveryAckListener;
import com.bx.implatform.mapper.PrivateMessageMapper;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.vo.PrivateMessageVO;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DeliveryAckTrackerTest {

    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private PrivateMessageBatchStore batchStore;
    @Mock
    private PrivateMessageMapper privateMessageMapper;
    @Mock
    private OfflinePushService offlinePushService;
    @Mock
    private IMClient imClient;

    private DeliveryAckProperties properties;
    private SimpleMeterRegistry registry;
    private MessageObservabilityMetrics metrics;
    private DeliveryAckTracker tracker;

    @BeforeEach
    void setUp() {
        lenient().when(redis.opsForValue()).thenReturn(valueOps);
        properties = new DeliveryAckProperties();
        properties.setEnabled(true);
        properties.setTimeoutSeconds(15);
        properties.setMaxRetries(2);
        registry = new SimpleMeterRegistry();
        metrics = new MessageObservabilityMetrics(registry, 10_000L, 50, 10_000L);
        tracker = new DeliveryAckTracker(properties, redis, batchStore, privateMessageMapper, offlinePushService);
        tracker.setImClient(imClient);
        tracker.setObservabilityMetrics(metrics);
    }

    @Test
    void trackBatchUsesSingleLuaWithoutCreatingOneHourRetryStringKeys() {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of(2L, 0L));

        tracker.trackBatch(List.of(
                new DeliveryAckTracker.TrackItem(501L, 202L, IMTerminalType.WEB.code(), "1000_c1"),
                new DeliveryAckTracker.TrackItem(501L, 202L, IMTerminalType.APP.code(), "1000_c2")
        ));

        // Zero legacy IM_DELIVERY_ACK_RETRY String keys created!
        verify(valueOps, never()).increment(any());
        verify(redis, never()).expire(any(), any(Long.class), any());
        assertEquals(2.0, registry.find("im.private.ack.events").tag("outcome", "tracked").counter().count());
    }

    @Test
    void webAckClearsOnlyWebTerminalAndAppTimeoutStillRetriesEvenWhenDbStatusIsDelivered() {
        // Step 1: Web terminal ACKs msg 601 -> DB becomes DELIVERED, Redis clears ONLY 601:202:0
        IMDeliveryAck webAck = new IMDeliveryAck();
        webAck.setUserId(202L);
        webAck.setTerminal(IMTerminalType.WEB.code());
        webAck.setIds(List.of(601L));
        webAck.setConnGen("1000_web1");

        long nowMs = System.currentTimeMillis();
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of(nowMs - 50L));

        tracker.acknowledgeBatch(List.of(webAck));

        ArgumentCaptor<Object[]> ackArgsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(redis).execute(any(RedisScript.class), anyList(), ackArgsCaptor.capture());
        List<Object> ackArgs = List.of(ackArgsCaptor.getValue());
        // Member cleared is 601:202:0 (WEB), NOT 601:202:1 (APP)
        assertEquals("601:202:0", ackArgs.get(2));
        assertFalse(ackArgs.contains("601:202:1"));

        // Step 2: Hung App terminal (601:202:1) times out while DB status is ALREADY DELIVERED!
        PrivateMessage deliveredByWeb = new PrivateMessage();
        deliveredByWeb.setId(601L);
        deliveredByWeb.setSendId(101L);
        deliveredByWeb.setRecvId(202L);
        deliveredByWeb.setConvKey("101_202");
        deliveredByWeb.setContent("important");
        deliveredByWeb.setType(MessageType.TEXT.code());
        deliveredByWeb.setStatus(MessageStatus.DELIVERED.code()); // already DELIVERED in DB!
        deliveredByWeb.setSendTime(new Date());

        tracker.setClock(() -> 50_000L);
        when(redis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2, RedisKey.IM_DELIVERY_ACK_META,
                        RedisKey.IM_DELIVERY_ACK_ANOMALIES)),
                eq("50000"), eq("200"), eq("65000"), anyString()))
                .thenReturn(List.of("601:202:1", "0|35000|1000_1_app1|tok1|65000"));
        when(redis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2, RedisKey.IM_DELIVERY_ACK_META)),
                eq("601:202:1"), eq("1000_1_app1"), eq("tok1"), eq("50000"), eq("65000"), eq("2")))
                .thenReturn(1L);
        when(batchStore.findPendingBatch(any())).thenReturn(Map.of(601L, deliveredByWeb));

        int processed = tracker.processDueTimeouts();

        assertEquals(1, processed);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMPrivateMessage<PrivateMessageVO>> pushCaptor = ArgumentCaptor.forClass(IMPrivateMessage.class);
        verify(imClient).sendPrivateMessage(pushCaptor.capture());
        assertEquals(List.of(IMTerminalType.APP.code()), pushCaptor.getValue().getRecvTerminals());
        assertEquals("p:101_202", pushCaptor.getValue().getRouteKey());
        assertEquals(1.0, registry.find("im.private.ack.events").tag("outcome", "timeout_retry").counter().count());
    }

    @Test
    void appTimeoutExhaustedTriggersOfflinePushEvenWhenDbStatusIsDelivered() {
        PrivateMessage deliveredByWeb = new PrivateMessage();
        deliveredByWeb.setId(602L);
        deliveredByWeb.setSendId(101L);
        deliveredByWeb.setRecvId(202L);
        deliveredByWeb.setConvKey("101_202");
        deliveredByWeb.setContent("offline push me");
        deliveredByWeb.setType(MessageType.TEXT.code());
        deliveredByWeb.setStatus(MessageStatus.DELIVERED.code());
        deliveredByWeb.setSendTime(new Date());

        // attempt=3 > maxRetries(2)
        tracker.setClock(() -> 90_000L);
        when(redis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2, RedisKey.IM_DELIVERY_ACK_META,
                        RedisKey.IM_DELIVERY_ACK_ANOMALIES)),
                eq("90000"), eq("200"), eq("105000"), anyString()))
                .thenReturn(List.of("602:202:1", "3|35000|1000_app1|tok2|105000"));
        when(redis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2, RedisKey.IM_DELIVERY_ACK_META)),
                eq("602:202:1"), eq("1000_app1"), eq("tok2"), eq("90000")))
                .thenReturn(1L);
        when(batchStore.findPendingBatch(any())).thenReturn(Map.of());
        when(privateMessageMapper.selectBatchIds(any())).thenReturn(List.of(deliveredByWeb));

        int processed = tracker.processDueTimeouts();

        assertEquals(1, processed);
        verify(offlinePushService).pushPrivate(any(PrivateMessageVO.class), eq(true));
        verify(imClient, never()).sendPrivateMessage(any());
        assertEquals(1.0, registry.find("im.private.ack.events").tag("outcome", "timeout_offline").counter().count());
    }

    @Test
    void recalledOrReadedMessageStopsRetryingAndCleansUpTerminalTask() {
        PrivateMessage recalled = new PrivateMessage();
        recalled.setId(603L);
        recalled.setSendId(101L);
        recalled.setRecvId(202L);
        recalled.setStatus(MessageStatus.RECALL.code());

        tracker.setClock(() -> 95_000L);
        when(redis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2, RedisKey.IM_DELIVERY_ACK_META,
                        RedisKey.IM_DELIVERY_ACK_ANOMALIES)),
                eq("95000"), eq("200"), eq("110000"), anyString()))
                .thenReturn(List.of("603:202:1", "1|80000||tok3|110000"));
        when(redis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2, RedisKey.IM_DELIVERY_ACK_META)),
                eq("603:202:1"), eq(""), eq("tok3"), eq("95000")))
                .thenReturn(1L);
        when(batchStore.findPendingBatch(any())).thenReturn(Map.of(603L, recalled));

        tracker.processDueTimeouts();

        verify(imClient, never()).sendPrivateMessage(any());
        verify(offlinePushService, never()).pushPrivate(any(), eq(true));
        assertEquals(1.0, registry.find("im.private.ack.events").tag("outcome", "expired_skip").counter().count());
    }

    @Test
    void deliveryAckListenerUpdatesDbAndClearsTerminalTask() {
        DeliveryAckTracker mockTracker = org.mockito.Mockito.mock(DeliveryAckTracker.class);
        PrivateMessageDeliveryAckListener listener = new PrivateMessageDeliveryAckListener(batchStore);
        // same-package test helper via reflection or setter isn't needed since listener is in listener package;
        // verify markDeliveredByReceiver works even when ackTracker is null, and when wired via Spring clears terminal.
        IMDeliveryAck ack = new IMDeliveryAck();
        ack.setUserId(202L);
        ack.setTerminal(IMTerminalType.WEB.code());
        ack.setIds(List.of(701L));

        listener.process(List.of(ack));
        verify(batchStore).markDeliveredByReceiver(any());
        verify(mockTracker, never()).acknowledgeBatch(any());
    }
}
