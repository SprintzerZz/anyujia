package com.bx.implatform.service.impl;

import com.bx.imclient.IMClient;
import com.bx.imcommon.model.IMGroupMessage;
import com.bx.implatform.dto.GroupMessageDTO;
import com.bx.implatform.entity.GroupMember;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.service.GroupMemberService;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RateLimiter;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.GroupMessageVO;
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

import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3-03 群聊消息发送幂等单元测试（sendId + groupId + localId）。
 */
@ExtendWith(MockitoExtension.class)
class GroupMessageIdempotencyTest {

    @Mock
    private GroupMemberService groupMemberService;
    @Mock
    private MessageDeletionService messageDeletionService;
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private IMClient imClient;
    @Mock
    private SensitiveFilterUtil sensitiveFilterUtil;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private RateLimiter rateLimiter;
    @Mock
    private ReadPositionStore readPositionStore;
    @Mock
    private GroupMessageBatchStore batchStore;

    private GroupMessageServiceImpl service;

    @BeforeEach
    void setUp() {
        service = spy(new GroupMessageServiceImpl(
                groupMemberService,
                messageDeletionService,
                redisTemplate,
                imClient,
                sensitiveFilterUtil,
                redissonClient,
                rateLimiter,
                readPositionStore,
                batchStore
        ));
        service.setIdempotencyConfig(true, 86400L, false);

        UserSession session = new UserSession();
        session.setUserId(1001L);
        session.setTerminal(0);
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("session", session);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        GroupMember member = new GroupMember();
        member.setGroupId(301L);
        member.setUserId(1001L);
        member.setQuit(false);
        member.setUserNickName("Alice");
        when(groupMemberService.findByGroupAndUserId(301L, 1001L)).thenReturn(member);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    private GroupMessageDTO textDto(String localId, String content) {
        GroupMessageDTO dto = new GroupMessageDTO();
        dto.setLocalId(localId);
        dto.setGroupId(301L);
        dto.setType(MessageType.TEXT.code());
        dto.setContent(content);
        dto.setReceipt(false);
        return dto;
    }

    private String hashOf(String content) {
        GroupMessage m = new GroupMessage();
        m.setType(MessageType.TEXT.code());
        m.setContent(content);
        m.setAtUserIds("");
        m.setReceipt(false);
        return GroupMessageServiceImpl.computePayloadHash(m);
    }

    @Test
    void firstSendAllocatesAtomicallyPublishesAndMarksPublished() {
        GroupMessageDTO dto = textDto("loc-1", "hello group");
        String idempKey = GroupMessageBatchStore.buildIdempotencyKey(301L, 1001L, "loc-1");
        when(sensitiveFilterUtil.filter("hello group")).thenReturn("hello group");
        when(batchStore.findIdempotencyRecord(idempKey)).thenReturn(null);
        when(groupMemberService.findUserIdsByGroupId(301L)).thenReturn(List.of(1001L, 1002L, 1003L));
        when(batchStore.enqueueNewIdempotent(any(), anyString(), anyString(), anyLong(),
                eq(idempKey), anyString(), eq(86400L), any())).thenAnswer(inv -> {
            GroupMessage msg = inv.getArgument(0);
            msg.setId(5001L);
            msg.setSeqNo(42L);
            return true;
        });

        GroupMessageVO vo = service.sendMessage(dto);

        assertEquals(5001L, vo.getId());
        assertEquals(42L, vo.getSeqNo());
        assertEquals("loc-1", vo.getLocalId());
        verify(rateLimiter, times(1)).checkGroupMessage(1001L);
        verify(imClient, times(1)).sendGroupMessage(any(IMGroupMessage.class));
        verify(batchStore, times(1)).markIdempotentPublished(idempKey);
    }

    @Test
    void publishedDuplicateRetryReturnsOriginalIdentityWithoutRateLimitOrRepush() {
        GroupMessageDTO dto = textDto("loc-dup", "same text");
        String idempKey = GroupMessageBatchStore.buildIdempotencyKey(301L, 1001L, "loc-dup");
        when(sensitiveFilterUtil.filter("same text")).thenReturn("same text");
        long sendTimeMs = 1735200000000L;
        when(batchStore.findIdempotencyRecord(idempKey)).thenReturn(
                new GroupMessageBatchStore.IdempotencyRecord(5002L, 43L, sendTimeMs, hashOf("same text"), true));

        GroupMessageVO vo = service.sendMessage(dto);

        assertEquals(5002L, vo.getId());
        assertEquals(43L, vo.getSeqNo());
        assertEquals(sendTimeMs, vo.getSendTime().getTime());
        // 已发布的重复请求不扣限流、不新分配序号、不重复推送 Kafka
        verify(rateLimiter, never()).checkGroupMessage(anyLong());
        verify(batchStore, never()).enqueueNewIdempotent(any(), anyString(), anyString(), anyLong(),
                anyString(), anyString(), anyLong(), any());
        verify(imClient, never()).sendGroupMessage(any());
    }

    @Test
    void stagedDuplicateRetryReplaysKafkaWithOriginalIdAndSeqNoWithoutAllocatingNewSeq() {
        GroupMessageDTO dto = textDto("loc-retry", "retry after kafka timeout");
        String idempKey = GroupMessageBatchStore.buildIdempotencyKey(301L, 1001L, "loc-retry");
        when(sensitiveFilterUtil.filter("retry after kafka timeout")).thenReturn("retry after kafka timeout");
        when(groupMemberService.findUserIdsByGroupId(301L)).thenReturn(List.of(1001L, 1002L));
        long sendTimeMs = 1735200001000L;
        // 首次分配成功但 Kafka 投递超时，published=false
        when(batchStore.findIdempotencyRecord(idempKey)).thenReturn(
                new GroupMessageBatchStore.IdempotencyRecord(5003L, 44L, sendTimeMs, hashOf("retry after kafka timeout"), false));

        GroupMessageVO vo = service.sendMessage(dto);

        assertEquals(5003L, vo.getId());
        assertEquals(44L, vo.getSeqNo());
        verify(batchStore, never()).enqueueNewIdempotent(any(), anyString(), anyString(), anyLong(),
                anyString(), anyString(), anyLong(), any());
        ArgumentCaptor<IMGroupMessage<GroupMessageVO>> captor = ArgumentCaptor.forClass(IMGroupMessage.class);
        verify(imClient, times(1)).sendGroupMessage(captor.capture());
        assertEquals(5003L, captor.getValue().getData().getId());
        assertEquals(44L, captor.getValue().getData().getSeqNo());
        verify(batchStore, times(1)).markIdempotentPublished(idempKey);
    }

    @Test
    void duplicateLocalIdWithDifferentBodyThrowsConflict() {
        GroupMessageDTO dto = textDto("loc-conflict", "tampered text");
        String idempKey = GroupMessageBatchStore.buildIdempotencyKey(301L, 1001L, "loc-conflict");
        when(sensitiveFilterUtil.filter("tampered text")).thenReturn("tampered text");
        when(batchStore.findIdempotencyRecord(idempKey)).thenReturn(
                new GroupMessageBatchStore.IdempotencyRecord(5004L, 45L, 1735200002000L, hashOf("original text"), true));

        GlobalException ex = assertThrows(GlobalException.class, () -> service.sendMessage(dto));
        assertEquals("重复的localId且消息内容不一致", ex.getMessage());
        verify(imClient, never()).sendGroupMessage(any());
    }

    @Test
    void concurrentRaceHitsAtomicLuaDedupAndReturnsAuthoritativeIdentity() {
        GroupMessageDTO dto = textDto("loc-race", "concurrent msg");
        String idempKey = GroupMessageBatchStore.buildIdempotencyKey(301L, 1001L, "loc-race");
        when(sensitiveFilterUtil.filter("concurrent msg")).thenReturn("concurrent msg");
        // 预检未命中，随后 Lua 原子入队返回 false（另一实例抢先写入），再读取权威幂等记录
        when(batchStore.findIdempotencyRecord(idempKey)).thenReturn(
                null,
                new GroupMessageBatchStore.IdempotencyRecord(5005L, 46L, 1735200003000L, hashOf("concurrent msg"), true));
        when(batchStore.enqueueNewIdempotent(any(), anyString(), anyString(), anyLong(),
                eq(idempKey), anyString(), eq(86400L), any())).thenReturn(false);

        GroupMessageVO vo = service.sendMessage(dto);

        assertEquals(5005L, vo.getId());
        assertEquals(46L, vo.getSeqNo());
        verify(imClient, never()).sendGroupMessage(any());
    }

    @Test
    void expiredRedisKeyFallsBackToDbWhenEnabledAndBackfillsCache() {
        service.setIdempotencyConfig(true, 86400L, true);
        GroupMessageDTO dto = textDto("loc-expired", "old message");
        String idempKey = GroupMessageBatchStore.buildIdempotencyKey(301L, 1001L, "loc-expired");
        when(sensitiveFilterUtil.filter("old message")).thenReturn("old message");
        when(batchStore.findIdempotencyRecord(idempKey)).thenReturn(null);

        GroupMessage persisted = new GroupMessage();
        persisted.setId(5006L);
        persisted.setSeqNo(47L);
        persisted.setGroupId(301L);
        persisted.setSendId(1001L);
        persisted.setLocalId("loc-expired");
        persisted.setType(MessageType.TEXT.code());
        persisted.setContent("old message");
        persisted.setAtUserIds("");
        persisted.setReceipt(false);
        persisted.setSendTime(new Date(1735200004000L));
        doReturn(persisted).when(service).getOne(any());

        GroupMessageVO vo = service.sendMessage(dto);

        assertEquals(5006L, vo.getId());
        assertEquals(47L, vo.getSeqNo());
        verify(batchStore, times(1)).saveIdempotencyRecordIfAbsent(eq(idempKey), any(), eq(86400L));
        verify(rateLimiter, never()).checkGroupMessage(anyLong());
        verify(imClient, never()).sendGroupMessage(any());
    }
}
