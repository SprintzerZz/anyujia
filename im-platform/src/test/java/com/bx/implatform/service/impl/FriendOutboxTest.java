package com.bx.implatform.service.impl;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bx.imclient.IMClient;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.open.entity.OpenWebhookOutbox;
import com.bx.implatform.mapper.OpenWebhookOutboxMapper;
import com.bx.implatform.service.PrivateMessageService;
import com.bx.implatform.vo.FriendVO;
import com.bx.implatform.vo.PrivateMessageVO;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FriendOutboxTest {

    @Mock
    private OpenWebhookOutboxMapper outboxMapper;
    @Mock
    private PrivateMessageService privateMessageService;
    @Mock
    private PrivateMessageBatchStore batchStore;
    @Mock
    private IMClient imClient;

    private SimpleMeterRegistry registry;
    private MessageObservabilityMetrics metrics;
    private InternalOutboxDispatcher dispatcher;

    @BeforeAll
    static void initTableInfo() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, ""), OpenWebhookOutbox.class);
    }

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MessageObservabilityMetrics(registry, 10_000L, 50, 10_000L);
        dispatcher = new InternalOutboxDispatcher(
                outboxMapper, privateMessageService, batchStore, imClient, metrics, Runnable::run, 5, 30L);
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void rollbackDoesNotDeliverWhileAfterCommitWakesDispatcherImmediately() {
        TransactionSynchronizationManager.initSynchronization();
        doAnswer(inv -> {
            OpenWebhookOutbox row = inv.getArgument(0);
            row.setId(100L);
            return 1;
        }).when(outboxMapper).insert(any(OpenWebhookOutbox.class));

        FriendVO f1 = new FriendVO();
        f1.setId(202L);
        FriendVO f2 = new FriendVO();
        f2.setId(101L);
        InternalOutboxDispatcher.FriendOutboxPayload payload = new InternalOutboxDispatcher.FriendOutboxPayload(
                "101_202", 101L, IMTerminalType.WEB.code(), 202L, 1L, f1, f2);

        OpenWebhookOutbox row = dispatcher.enqueueFriendEvent(InternalOutboxDispatcher.EVENT_FRIEND_ADDED, payload);

        // Before commit: Outbox row inserted in tx, ZERO Kafka messages sent!
        assertEquals(InternalOutboxDispatcher.CLIENT_IM_FRIEND, row.getClientId());
        assertTrue(row.getEventId().length() <= 32);
        verify(imClient, never()).sendPrivateMessage(any());

        // Simulate transaction commit -> afterCommit triggers immediate DB-ordered claim & delivery
        when(outboxMapper.claimOrderedByConv(eq(100L), eq(InternalOutboxDispatcher.CLIENT_IM_FRIEND),
                eq("101_202"), anyString(), any(Date.class), any(Date.class))).thenReturn(1);
        doAnswer(inv -> {
            PrivateMessage m = inv.getArgument(0);
            m.setId(500L);
            m.setSeqNo(1L);
            return true;
        }).when(privateMessageService).saveMessageIdempotent(any(PrivateMessage.class), anyString(), anyLong());

        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }

        verify(outboxMapper).markSent(eq(100L), anyString(), any(Date.class));
        // 2 FRIEND_NEW + 2 TIP_TEXT (target + actor), all with unified p:101_202 routeKey
        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMPrivateMessage<PrivateMessageVO>> captor = ArgumentCaptor.forClass(IMPrivateMessage.class);
        verify(imClient, times(4)).sendPrivateMessage(captor.capture());
        captor.getAllValues().forEach(m -> assertEquals("p:101_202", m.getRouteKey()));
    }

    @Test
    void rapidAddDeleteRespectsStrictConvKeyOrdering() {
        InternalOutboxDispatcher.FriendOutboxPayload addPayload = new InternalOutboxDispatcher.FriendOutboxPayload(
                "101_202", 101L, 0, 202L, 1L, null, null);
        InternalOutboxDispatcher.FriendOutboxPayload delPayload = new InternalOutboxDispatcher.FriendOutboxPayload(
                "101_202", 101L, 0, 202L, 2L, null, null);

        OpenWebhookOutbox earlierAdd = new OpenWebhookOutbox();
        earlierAdd.setId(10L);
        earlierAdd.setClientId(InternalOutboxDispatcher.CLIENT_IM_FRIEND);
        earlierAdd.setEventType(InternalOutboxDispatcher.EVENT_FRIEND_ADDED);
        earlierAdd.setPayloadJson(JSON.toJSONString(addPayload));

        OpenWebhookOutbox laterDel = new OpenWebhookOutbox();
        laterDel.setId(11L);
        laterDel.setEventId("fo_del_11");
        laterDel.setClientId(InternalOutboxDispatcher.CLIENT_IM_FRIEND);
        laterDel.setConvKey("101_202");
        laterDel.setEventType(InternalOutboxDispatcher.EVENT_FRIEND_DELETED);
        laterDel.setPayloadJson(JSON.toJSONString(delPayload));

        // P1-07: DB-level ordered claim refuses because earlier ADD (id=10) is unfinished for convKey 101_202
        when(outboxMapper.claimOrderedByConv(eq(11L), eq(InternalOutboxDispatcher.CLIENT_IM_FRIEND),
                eq("101_202"), anyString(), any(), any())).thenReturn(0);
        when(outboxMapper.countEarlierUnfinishedByConv(InternalOutboxDispatcher.CLIENT_IM_FRIEND, "101_202", 11L))
                .thenReturn(1);

        boolean ok = dispatcher.claimAndDeliver(laterDel);

        assertFalse(ok);
        verify(imClient, never()).sendPrivateMessage(any());
    }

    @Test
    void friendDeletedFixesDoublePushAndReusesIdempotentLocalIdOnLeaseReclaim() {
        InternalOutboxDispatcher.FriendOutboxPayload delPayload = new InternalOutboxDispatcher.FriendOutboxPayload(
                "101_202", 101L, IMTerminalType.WEB.code(), 202L, 3L, null, null);
        OpenWebhookOutbox delRow = new OpenWebhookOutbox();
        delRow.setId(12L);
        delRow.setEventId("fo_del_12");
        delRow.setClientId(InternalOutboxDispatcher.CLIENT_IM_FRIEND);
        delRow.setConvKey("101_202");
        delRow.setEventType(InternalOutboxDispatcher.EVENT_FRIEND_DELETED);
        delRow.setPayloadJson(JSON.toJSONString(delPayload));

        when(outboxMapper.claimOrderedByConv(eq(12L), eq(InternalOutboxDispatcher.CLIENT_IM_FRIEND),
                eq("101_202"), anyString(), any(), any())).thenReturn(1);
        // Simulate lease reclaim: tip message already saved on first attempt
        String idempKey = PrivateMessageBatchStore.buildIdempotencyKey("101_202", 101L, "fo_del_12");
        when(batchStore.findIdempotencyRecord(idempKey))
                .thenReturn(new PrivateMessageBatchStore.IdempotencyRecord(888L, 9L, 1700000000000L, "", true));
        when(imClient.isOnline(eq(202L), any(IMTerminalType.class))).thenReturn(false);

        boolean ok = dispatcher.claimAndDeliver(delRow);

        assertTrue(ok);
        // Tip message NOT saved a second time!
        verify(privateMessageService, never()).saveMessageIdempotent(any(), anyString(), anyLong());
        // Verify TIP_TEXT push: sendToSelf=false (no double push!), sender=101, recv=202, routeKey=p:101_202
        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMPrivateMessage<PrivateMessageVO>> captor = ArgumentCaptor.forClass(IMPrivateMessage.class);
        verify(imClient, times(2 + 1 + IMTerminalType.validCodes().size())).sendPrivateMessage(captor.capture());
        List<IMPrivateMessage<PrivateMessageVO>> tipPushes = captor.getAllValues().stream()
                .filter(m -> MessageType.TIP_TEXT.code().equals(m.getData().getType()))
                .toList();
        assertEquals(1, tipPushes.size());
        assertEquals(101L, tipPushes.get(0).getSender().getId());
        assertEquals(202L, tipPushes.get(0).getRecvId());
        assertFalse(tipPushes.get(0).getSendToSelf());
        assertEquals("p:101_202", tipPushes.get(0).getRouteKey());
        verify(outboxMapper).markSent(eq(12L), anyString(), any());
    }
}
