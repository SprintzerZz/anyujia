package com.bx.implatform.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.bx.imclient.IMClient;
import com.bx.imcommon.model.IMGroupMessage;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.service.BlacklistService;
import com.bx.implatform.service.FriendService;
import com.bx.implatform.service.GroupMemberService;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RateLimiter;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.GroupMessageVO;
import com.bx.implatform.vo.PrivateMessageVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReadReceiptFlowTest {

    @Mock
    private FriendService friendService;
    @Mock
    private GroupMemberService groupMemberService;
    @Mock
    private IMClient imClient;
    @Mock
    private MessageDeletionService messageDeletionService;
    @Mock
    private SensitiveFilterUtil sensitiveFilterUtil;
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private PrivateMessageBatchStore batchStore;
    @Mock
    private GroupMessageBatchStore groupBatchStore;
    @Mock
    private ReadPositionStore readPositionStore;
    @Mock
    private BlacklistService blacklistService;
    @Mock
    private RateLimiter rateLimiter;

    private PrivateMessageServiceImpl privateService;
    private GroupMessageServiceImpl groupService;

    @BeforeEach
    void setUp() {
        UserSession session = new UserSession();
        session.setUserId(2L);
        session.setTerminal(1);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("session", session);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        privateService = new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, batchStore, readPositionStore, blacklistService, rateLimiter
        );
        groupService = spy(new GroupMessageServiceImpl(
                groupMemberService, messageDeletionService, redisTemplate, imClient,
                sensitiveFilterUtil, redissonClient, rateLimiter, readPositionStore, groupBatchStore
        ));
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void privateReadedMessage_skipsAllPushesWhenCursorDoesNotAdvance() {
        when(readPositionStore.getCachedPrivatePosition(1L, 2L)).thenReturn(150L);
        when(readPositionStore.advancePrivatePosition(1L, 2L, 120L, 0L))
                .thenReturn(new ReadPositionStore.AdvanceResult(false, 150L, 150L));

        privateService.readedMessage(1L, 120L);

        verify(batchStore, never()).flushPending();
        verify(imClient, never()).sendPrivateMessage(any());
    }

    @Test
    void privateReadedMessage_pushesReadedAndReceiptOnlyWhenAdvancedWithoutBlockingFlush() {
        when(readPositionStore.getCachedPrivatePosition(1L, 2L)).thenReturn(100L);
        when(readPositionStore.advancePrivatePosition(1L, 2L, 120L, 0L))
                .thenReturn(new ReadPositionStore.AdvanceResult(true, 100L, 120L));

        privateService.readedMessage(1L, 120L);

        verify(batchStore, never()).flushPending();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMPrivateMessage<PrivateMessageVO>> captor = ArgumentCaptor.forClass(IMPrivateMessage.class);
        verify(imClient, times(2)).sendPrivateMessage(captor.capture());

        IMPrivateMessage<PrivateMessageVO> readedPush = captor.getAllValues().get(0);
        assertEquals(MessageType.READED.code(), readedPush.getData().getType());
        assertTrue(readedPush.getSendToSelf());

        IMPrivateMessage<PrivateMessageVO> receiptPush = captor.getAllValues().get(1);
        assertEquals(MessageType.RECEIPT.code(), receiptPush.getData().getType());
        assertFalse(receiptPush.getSendToSelf());
        assertEquals(1L, receiptPush.getRecvId());
        assertTrue(receiptPush.getData().getContent().contains("120"));
    }

    @Test
    void groupReadedMessage_pushesOnlySelfSyncAndDefersReceiptToBatchWindow() {
        when(readPositionStore.advanceGroupPosition(10L, 2L, 500L))
                .thenReturn(new ReadPositionStore.AdvanceResult(true, 450L, 500L));

        groupService.readedMessage(10L, 500L);

        verify(groupMemberService, never()).findUserIdsByGroupId(any());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMGroupMessage<GroupMessageVO>> captor = ArgumentCaptor.forClass(IMGroupMessage.class);
        verify(imClient, times(1)).sendGroupMessage(captor.capture());
        assertEquals(MessageType.READED.code(), captor.getValue().getData().getType());
        assertTrue(captor.getValue().getSendToSelf());
    }

    @Test
    void groupReadedMessage_skipsPushWhenCursorDoesNotAdvance() {
        when(readPositionStore.advanceGroupPosition(10L, 2L, 400L))
                .thenReturn(new ReadPositionStore.AdvanceResult(false, 500L, 500L));

        groupService.readedMessage(10L, 400L);

        verify(imClient, never()).sendGroupMessage(any());
    }

    @Test
    void flushGroupReceiptPushes_aggregatesReadCountAndMarksReceiptOkWhenAllRead() {
        GroupMessage msg = new GroupMessage();
        msg.setId(500L);
        msg.setLocalId("local-500");
        msg.setGroupId(10L);
        msg.setSendId(1L);
        msg.setReceipt(true);
        msg.setReceiptOk(false);

        when(readPositionStore.popPendingGroupReceipts())
                .thenReturn(List.of(new ReadPositionStore.ReceiptWindow(10L, 450L, 520L)));
        doReturn(List.of(msg)).when(groupService).list(any(Wrapper.class));
        doReturn(true).when(groupService).updateById(eq(msg));
        when(groupMemberService.findUserIdsByGroupId(10L)).thenReturn(List.of(1L, 2L, 3L));
        when(readPositionStore.getGroupReadPositions(10L)).thenReturn(Map.of(2L, 500L, 3L, 520L));

        groupService.flushGroupReceiptPushes();

        assertTrue(msg.getReceiptOk());
        verify(groupService).updateById(msg);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMGroupMessage<GroupMessageVO>> captor = ArgumentCaptor.forClass(IMGroupMessage.class);
        verify(imClient, times(1)).sendGroupMessage(captor.capture());
        assertEquals(MessageType.RECEIPT.code(), captor.getValue().getData().getType());
        assertEquals(2, captor.getValue().getData().getReadedCount());
        assertTrue(captor.getValue().getData().getReceiptOk());
        assertEquals(List.of(1L), captor.getValue().getRecvIds());
    }
}
