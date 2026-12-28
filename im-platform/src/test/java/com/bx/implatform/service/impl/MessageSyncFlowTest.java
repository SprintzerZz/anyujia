package com.bx.implatform.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bx.imclient.IMClient;
import com.bx.implatform.controller.MessageSyncController;
import com.bx.implatform.dto.GroupMessageSyncDTO;
import com.bx.implatform.dto.MessageTailCheckDTO;
import com.bx.implatform.dto.PrivateMessageSyncDTO;
import com.bx.implatform.entity.GroupMember;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.entity.MessageDeletion;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.ChatType;
import com.bx.implatform.enums.DeleteType;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.result.Result;
import com.bx.implatform.service.BlacklistService;
import com.bx.implatform.service.FriendService;
import com.bx.implatform.service.GroupMemberService;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RateLimiter;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.GroupMessageVO;
import com.bx.implatform.vo.MessageSyncVO;
import com.bx.implatform.vo.MessageTailVO;
import com.bx.implatform.vo.PrivateMessageVO;
import com.bx.implatform.vo.SeqRangeVO;
import org.apache.commons.lang3.time.DateUtils;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MessageSyncFlowTest {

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
    private PrivateMessageBatchStore privateBatchStore;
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

    @BeforeAll
    static void initMybatisTableInfo() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, ""), PrivateMessage.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, ""), GroupMessage.class);
    }

    @BeforeEach
    void setUp() {
        UserSession session = new UserSession();
        session.setUserId(2L);
        session.setTerminal(1);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("session", session);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        privateService = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, privateBatchStore, readPositionStore, blacklistService, rateLimiter
        ));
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
    void privateSync_skipsFlushWhenAllSeqNosExistAndMarksChatDeletedAsSkipRange() {
        Date now = new Date();
        PrivateMessage m101 = privateMsg(1001L, 101L, 1L, 2L, now);
        PrivateMessage m102 = privateMsg(1002L, 102L, 1L, 2L, now);
        PrivateMessage m103 = privateMsg(1003L, 103L, 1L, 2L, now);

        MessageDeletion chatDel = new MessageDeletion();
        chatDel.setChatId(1L);
        chatDel.setDeleteType(DeleteType.BY_CHAT.getCode());
        chatDel.setMessageId(1001L);

        when(privateBatchStore.getSeqValue("im:message:private:max_seq:1_2")).thenReturn(103L);
        when(privateBatchStore.hasPendingForConv(2L, 1L)).thenReturn(false);
        when(messageDeletionService.findByChatIdAndType(2L, ChatType.PRIVATE.getCode(), 1L))
                .thenReturn(List.of(chatDel));
        doReturn(List.of(m101, m102, m103)).when(privateService).list(any(Wrapper.class));
        when(readPositionStore.multiGetPrivatePositions(anyList())).thenReturn(Map.of());

        PrivateMessageSyncDTO dto = new PrivateMessageSyncDTO();
        dto.setFriendId(1L);
        dto.setFromSeqNo(101L);
        dto.setToSeqNo(103L);

        MessageSyncVO<PrivateMessageVO> vo = privateService.syncMessages(dto);

        verify(rateLimiter).checkMessageSync(2L);
        verify(privateBatchStore, never()).flushConversation(2L, 1L);
        assertTrue(vo.getConfirmed());
        assertFalse(vo.getHasMore());
        assertEquals(103L, vo.getServerMaxSeqNo());
        assertEquals(2, vo.getMessages().size());
        assertEquals(102L, vo.getMessages().get(0).getSeqNo());
        assertEquals(103L, vo.getMessages().get(1).getSeqNo());
        assertEquals(List.of(new SeqRangeVO(101L, 101L)), vo.getSkipRanges());
    }

    @Test
    void privateSync_flushesPendingWhenMissingAndRecoversStagedMessageWithoutSkipping() {
        Date now = new Date();
        PrivateMessage m101 = privateMsg(1001L, 101L, 1L, 2L, now);
        PrivateMessage m102 = privateMsg(1002L, 102L, 1L, 2L, now);

        when(privateBatchStore.getSeqValue("im:message:private:max_seq:1_2")).thenReturn(102L);
        when(privateBatchStore.hasPendingForConv(2L, 1L)).thenReturn(true, false);
        when(messageDeletionService.findByChatIdAndType(2L, ChatType.PRIVATE.getCode(), 1L))
                .thenReturn(List.of());
        doReturn(List.of(m102))
                .doReturn(List.of(m101, m102))
                .when(privateService).list(any(Wrapper.class));
        when(readPositionStore.multiGetPrivatePositions(anyList())).thenReturn(Map.of());

        PrivateMessageSyncDTO dto = new PrivateMessageSyncDTO();
        dto.setFriendId(1L);
        dto.setFromSeqNo(101L);
        dto.setToSeqNo(102L);

        MessageSyncVO<PrivateMessageVO> vo = privateService.syncMessages(dto);

        verify(privateBatchStore, times(1)).flushConversation(2L, 1L);
        assertTrue(vo.getConfirmed());
        assertEquals(2, vo.getMessages().size());
        assertEquals(101L, vo.getMessages().get(0).getSeqNo());
        assertTrue(vo.getSkipRanges().isEmpty());
    }

    @Test
    void privateSync_doesNotReturnSkipRangeWhenPendingFlushFails() {
        Date now = new Date();
        PrivateMessage m102 = privateMsg(1002L, 102L, 1L, 2L, now);

        when(privateBatchStore.getSeqValue("im:message:private:max_seq:1_2")).thenReturn(102L);
        when(privateBatchStore.hasPendingForConv(2L, 1L)).thenReturn(true);
        doThrow(new RuntimeException("redis/mysql busy")).when(privateBatchStore).flushConversation(2L, 1L);
        when(messageDeletionService.findByChatIdAndType(2L, ChatType.PRIVATE.getCode(), 1L))
                .thenReturn(List.of());
        doReturn(List.of(m102)).when(privateService).list(any(Wrapper.class));
        when(readPositionStore.multiGetPrivatePositions(anyList())).thenReturn(Map.of());

        PrivateMessageSyncDTO dto = new PrivateMessageSyncDTO();
        dto.setFriendId(1L);
        dto.setFromSeqNo(101L);
        dto.setToSeqNo(102L);

        MessageSyncVO<PrivateMessageVO> vo = privateService.syncMessages(dto);

        assertFalse(vo.getConfirmed());
        assertEquals(1, vo.getMessages().size());
        assertEquals(102L, vo.getMessages().get(0).getSeqNo());
        assertTrue(vo.getSkipRanges().isEmpty());
    }

    @Test
    void privateSync_baselineSkipsExpiredOrDeletedPrefixAndReturnsVisibleMessages() {
        Date now = new Date();
        PrivateMessage m51 = privateMsg(2051L, 51L, 1L, 2L, now);
        PrivateMessage m52 = privateMsg(2052L, 52L, 1L, 2L, now);

        when(privateBatchStore.getSeqValue("im:message:private:max_seq:1_2")).thenReturn(52L);
        when(privateBatchStore.hasPendingForConv(2L, 1L)).thenReturn(false);
        when(messageDeletionService.findByChatIdAndType(2L, ChatType.PRIVATE.getCode(), 1L))
                .thenReturn(List.of());
        doReturn(m51).when(privateService).getOne(any(Wrapper.class));
        doReturn(List.of(m51, m52)).when(privateService).list(any(Wrapper.class));
        when(readPositionStore.multiGetPrivatePositions(anyList())).thenReturn(Map.of());

        PrivateMessageSyncDTO dto = new PrivateMessageSyncDTO();
        dto.setFriendId(1L);
        dto.setFromSeqNo(1L);
        dto.setToSeqNo(52L);
        dto.setIncludeBaseline(true);

        MessageSyncVO<PrivateMessageVO> vo = privateService.syncMessages(dto);

        assertTrue(vo.getConfirmed());
        assertEquals(51L, vo.getSyncStartSeqNo());
        assertEquals(List.of(new SeqRangeVO(1L, 50L)), vo.getSkipRanges());
        assertEquals(2, vo.getMessages().size());
        assertEquals(51L, vo.getMessages().get(0).getSeqNo());
        assertEquals(52L, vo.getMessages().get(1).getSeqNo());
    }

    @Test
    void groupSync_baselineJumpsPreJoinHistoryAndReturnsVisibleMessages() {
        Date joinTime = DateUtils.addMinutes(new Date(), -10);
        GroupMember member = new GroupMember();
        member.setGroupId(10L);
        member.setUserId(2L);
        member.setQuit(false);
        member.setCreatedTime(joinTime);

        GroupMessage firstVisible = groupMsg(50001L, 5001L, 10L, 1L, new Date());
        GroupMessage secondVisible = groupMsg(50002L, 5002L, 10L, 1L, new Date());

        when(groupMemberService.findByGroupAndUserId(10L, 2L)).thenReturn(member);
        when(groupBatchStore.getSeqValue("im:message:group:max_seq:10")).thenReturn(5002L);
        when(groupBatchStore.hasPending()).thenReturn(false);
        when(messageDeletionService.findByChatIdAndType(2L, ChatType.GROUP.getCode(), 10L))
                .thenReturn(List.of());
        doReturn(firstVisible).when(groupService).getOne(any(Wrapper.class));
        doReturn(List.of(firstVisible, secondVisible)).when(groupService).list(any(Wrapper.class));
        when(readPositionStore.getGroupReadedMaxId(10L, 2L)).thenReturn(0L);
        when(readPositionStore.getGroupReadPositions(10L)).thenReturn(Map.of());

        GroupMessageSyncDTO dto = new GroupMessageSyncDTO();
        dto.setGroupId(10L);
        dto.setFromSeqNo(1L);
        dto.setToSeqNo(5002L);
        dto.setIncludeBaseline(true);

        MessageSyncVO<GroupMessageVO> vo = groupService.syncMessages(dto);

        verify(rateLimiter).checkMessageSync(2L);
        verify(rateLimiter).checkGroupSync(10L);
        assertTrue(vo.getConfirmed());
        assertEquals(5001L, vo.getSyncStartSeqNo());
        assertEquals(5002L, vo.getServerMaxSeqNo());
        assertEquals(List.of(new SeqRangeVO(1L, 5000L)), vo.getSkipRanges());
        assertEquals(2, vo.getMessages().size());
        assertEquals(5001L, vo.getMessages().get(0).getSeqNo());
        assertEquals(5002L, vo.getMessages().get(1).getSeqNo());
    }

    @Test
    void groupSync_rejectsNonMember() {
        when(groupMemberService.findByGroupAndUserId(99L, 2L)).thenReturn(null);

        GroupMessageSyncDTO dto = new GroupMessageSyncDTO();
        dto.setGroupId(99L);
        dto.setFromSeqNo(1L);

        assertThrows(GlobalException.class, () -> groupService.syncMessages(dto));
    }

    @Test
    void groupSync_paginatesAndCapsQuitMemberAtQuitTime() {
        Date joinTime = DateUtils.addDays(new Date(), -5);
        Date quitTime = DateUtils.addHours(new Date(), -1);
        GroupMember member = new GroupMember();
        member.setGroupId(10L);
        member.setUserId(2L);
        member.setQuit(true);
        member.setCreatedTime(joinTime);
        member.setQuitTime(quitTime);

        GroupMessage m1 = groupMsg(101L, 1L, 10L, 1L, DateUtils.addHours(quitTime, -2));
        GroupMessage m2 = groupMsg(102L, 2L, 10L, 1L, DateUtils.addHours(quitTime, -1));

        when(groupMemberService.findByGroupAndUserId(10L, 2L)).thenReturn(member);
        doReturn(5L).when(groupService).findMaxSeqNoBefore(10L, quitTime);
        when(groupBatchStore.hasPending()).thenReturn(false);
        when(messageDeletionService.findByChatIdAndType(2L, ChatType.GROUP.getCode(), 10L))
                .thenReturn(List.of());
        doReturn(List.of(m1, m2)).when(groupService).list(any(Wrapper.class));
        when(readPositionStore.getGroupReadedMaxId(10L, 2L)).thenReturn(0L);
        when(readPositionStore.getGroupReadPositions(10L)).thenReturn(Map.of());

        GroupMessageSyncDTO dto = new GroupMessageSyncDTO();
        dto.setGroupId(10L);
        dto.setFromSeqNo(1L);
        dto.setToSeqNo(10L);
        dto.setLimit(2);

        MessageSyncVO<GroupMessageVO> vo = groupService.syncMessages(dto);

        assertEquals(5L, vo.getServerMaxSeqNo());
        assertTrue(vo.getHasMore());
        assertEquals(3L, vo.getNextSeqNo());
        assertEquals(2, vo.getMessages().size());
    }

    @Test
    void tailCheck_returnsPrivateAndGroupMaxSeqNosWithFallbackAndQuitCap() {
        when(privateBatchStore.multiGetSeqValues(List.of(
                "im:message:private:max_seq:1_2",
                "im:message:private:max_seq:2_3"
        ))).thenReturn(java.util.Arrays.asList(42L, null));
        doReturn(7L).when(privateService).findMaxSeqNoFromDb("2_3");

        GroupMember active = new GroupMember();
        active.setGroupId(10L);
        active.setUserId(2L);
        active.setQuit(false);

        Date quitTime = DateUtils.addMinutes(new Date(), -30);
        GroupMember quit = new GroupMember();
        quit.setGroupId(20L);
        quit.setUserId(2L);
        quit.setQuit(true);
        quit.setQuitTime(quitTime);

        when(groupMemberService.findByUserId(2L)).thenReturn(List.of(active));
        when(groupMemberService.findByGroupAndUserId(20L, 2L)).thenReturn(quit);
        when(groupMemberService.findByGroupAndUserId(30L, 2L)).thenReturn(null);
        when(groupBatchStore.multiGetSeqValues(List.of("im:message:group:max_seq:10")))
                .thenReturn(List.of(88L));
        doReturn(15L).when(groupService).findMaxSeqNoBefore(20L, quitTime);

        MessageSyncController controller = new MessageSyncController(privateService, groupService, rateLimiter);
        MessageTailCheckDTO dto = new MessageTailCheckDTO();
        dto.setFriendIds(List.of(1L, 3L));
        dto.setGroupIds(List.of(10L, 20L, 30L));

        Result<MessageTailVO> res = controller.checkTail(dto);

        verify(rateLimiter).checkMessageTail(2L);
        assertEquals(Map.of(1L, 42L, 3L, 7L), res.getData().getPrivateMaxSeqNos());
        assertEquals(Map.of(10L, 88L, 20L, 15L), res.getData().getGroupMaxSeqNos());
    }

    private PrivateMessage privateMsg(Long id, Long seqNo, Long sendId, Long recvId, Date sendTime) {
        PrivateMessage m = new PrivateMessage();
        m.setId(id);
        m.setLocalId("loc-" + id);
        m.setSeqNo(seqNo);
        m.setSendId(sendId);
        m.setRecvId(recvId);
        m.setConvKey("1_2");
        m.setContent("msg-" + seqNo);
        m.setType(0);
        m.setStatus(MessageStatus.PENDING.code());
        m.setSendTime(sendTime);
        return m;
    }

    private GroupMessage groupMsg(Long id, Long seqNo, Long groupId, Long sendId, Date sendTime) {
        GroupMessage m = new GroupMessage();
        m.setId(id);
        m.setLocalId("gloc-" + id);
        m.setSeqNo(seqNo);
        m.setGroupId(groupId);
        m.setSendId(sendId);
        m.setSendNickName("u" + sendId);
        m.setContent("gmsg-" + seqNo);
        m.setType(0);
        m.setStatus(MessageStatus.PENDING.code());
        m.setReceipt(false);
        m.setReceiptOk(false);
        m.setSendTime(sendTime);
        return m;
    }
}
