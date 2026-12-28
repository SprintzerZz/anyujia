package com.bx.implatform.service.impl;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bx.imclient.IMClient;
import com.bx.imcommon.model.IMGroupMessage;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.dto.PrivateMessageDTO;
import com.bx.implatform.entity.GroupMember;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.service.BlacklistService;
import com.bx.implatform.service.FriendService;
import com.bx.implatform.service.GroupMemberService;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RateLimiter;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.GroupMessageVO;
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
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PrivateMessageCoreReliabilityTest {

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
    @Mock
    private StringRedisTemplate stringRedis;
    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private HashOperations<String, Object, Object> hashOps;
    @Mock
    private ZSetOperations<String, String> zSetOps;
    @Mock
    private ValueOperations<String, Object> objValueOps;
    @Mock
    private RLock lock;

    private SimpleMeterRegistry meterRegistry;
    private MessageObservabilityMetrics metrics;
    private PrivateMessageServiceImpl privateService;
    private GroupMessageServiceImpl groupService;

    @BeforeAll
    static void initMybatis() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, ""), PrivateMessage.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, ""), GroupMessage.class);
    }

    @BeforeEach
    void setUp() {
        UserSession session = new UserSession();
        session.setUserId(101L);
        session.setTerminal(1);
        session.setNickName("Alice");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("session", session);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        meterRegistry = new SimpleMeterRegistry();
        metrics = new MessageObservabilityMetrics(meterRegistry, 10_000L, 50, 10_000L);

        privateService = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, privateBatchStore, readPositionStore, blacklistService, rateLimiter
        ));
        privateService.setObservabilityMetrics(metrics);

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
    void p400_sendMessageRecordsStagesAndRegistersStoreGauges() {
        privateService.registerStoreMetrics();
        assertNotNull(meterRegistry.find("im.private.store.pending.count").gauge());
        assertNotNull(meterRegistry.find("im.private.store.oldest.age.ms").gauge());
        assertNotNull(meterRegistry.find("im.private.store.flush.consecutive.failures").gauge());
        assertNotNull(meterRegistry.find("im.private.store.dlq.count").gauge());
        assertNotNull(meterRegistry.find("im.private.batch.worker.utilization").gauge());

        when(friendService.isFriend(101L, 202L)).thenReturn(true);
        when(sensitiveFilterUtil.filter("hello")).thenReturn("hello");
        when(privateBatchStore.findIdempotencyRecord(anyString())).thenReturn(null);
        doAnswer(inv -> {
            PrivateMessage msg = inv.getArgument(0);
            msg.setId(5001L);
            msg.setSeqNo(11L);
            return true;
        }).when(privateBatchStore).enqueueNewIdempotentWithDelivery(
                any(PrivateMessage.class), anyString(), anyString(), anyLong(),
                any(), any(), anyLong(), any(), anyLong(), any(), any());

        PrivateMessageDTO dto = new PrivateMessageDTO();
        dto.setLocalId("loc-1001");
        dto.setRecvId(202L);
        dto.setType(MessageType.TEXT.code());
        dto.setContent("hello");

        PrivateMessageVO vo = privateService.sendMessage(dto);

        assertEquals(5001L, vo.getId());
        assertEquals(11L, vo.getSeqNo());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMPrivateMessage<PrivateMessageVO>> captor = ArgumentCaptor.forClass(IMPrivateMessage.class);
        verify(imClient).sendPrivateMessage(captor.capture());
        assertEquals("p:101_202", captor.getValue().getRouteKey());
        assertEquals(1L, meterRegistry.find("im.private.send.stage.duration").tag("stage", "validate_auth").timer().count());
        assertEquals(1L, meterRegistry.find("im.private.send.stage.duration").tag("stage", "redis_enqueue").timer().count());
        assertEquals(1L, meterRegistry.find("im.private.send.stage.duration").tag("stage", "kafka_publish").timer().count());
        assertEquals(1L, meterRegistry.find("im.private.send.stage.duration").tag("stage", "total").timer().count());
    }

    @Test
    void p401_readedMessageUsesUnifiedUnderscoreRouteKeyForBothSelfSyncAndReceipt() {
        when(readPositionStore.getCachedPrivatePosition(202L, 101L)).thenReturn(10L);
        when(readPositionStore.advancePrivatePosition(202L, 101L, 20L, 0L))
                .thenReturn(new ReadPositionStore.AdvanceResult(true, 10L, 20L));

        privateService.readedMessage(202L, 20L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMPrivateMessage<PrivateMessageVO>> captor = ArgumentCaptor.forClass(IMPrivateMessage.class);
        verify(imClient, times(2)).sendPrivateMessage(captor.capture());
        assertEquals("p:101_202", captor.getAllValues().get(0).getRouteKey());
        assertEquals("p:101_202", captor.getAllValues().get(1).getRouteKey());
    }

    @Test
    void p402_privateRecallIsIdempotentWhenAlreadyRecalledOrConcurrentLose() {
        PrivateMessage existing = new PrivateMessage();
        existing.setId(8001L);
        existing.setSendId(101L);
        existing.setRecvId(202L);
        existing.setConvKey("101_202");
        existing.setStatus(MessageStatus.PENDING.code());
        existing.setSendTime(new Date());

        doReturn(existing).when(privateService).getById(8001L);
        when(privateBatchStore.updatePendingStatusIfNot(8001L, MessageStatus.RECALL.code())).thenReturn(false);
        doReturn(false).when(privateService).update(any(LambdaUpdateWrapper.class));

        PrivateMessageVO vo = privateService.recallMessage(8001L);

        assertEquals(MessageType.RECALL.code(), vo.getType());
        assertEquals(MessageStatus.RECALL.code(), vo.getStatus());
        verify(privateBatchStore, never()).enqueueNew(any(), anyString(), anyString(), anyLong(), any());
        verify(imClient, never()).sendPrivateMessage(any());
    }

    @Test
    void p402_groupRecallSetsUnifiedRouteKeyAndIsIdempotent() {
        GroupMember member = new GroupMember();
        member.setGroupId(77L);
        member.setUserId(101L);
        member.setQuit(false);
        member.setUserNickName("Alice");

        GroupMessage existing = new GroupMessage();
        existing.setId(9001L);
        existing.setGroupId(77L);
        existing.setSendId(101L);
        existing.setStatus(MessageStatus.PENDING.code());
        existing.setSendTime(new Date());

        doReturn(existing).when(groupService).getById(9001L);
        when(groupMemberService.findByGroupAndUserId(77L, 101L)).thenReturn(member);
        when(groupBatchStore.updatePendingStatusIfNot(9001L, MessageStatus.RECALL.code())).thenReturn(true);
        doReturn(false).when(groupService).update(any(LambdaUpdateWrapper.class));
        when(groupMemberService.findUserIdsByGroupId(77L)).thenReturn(List.of(101L, 202L));

        groupService.recallMessage(9001L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMGroupMessage<GroupMessageVO>> captor = ArgumentCaptor.forClass(IMGroupMessage.class);
        verify(imClient, times(1)).sendGroupMessage(captor.capture());
        assertEquals("g:77", captor.getValue().getRouteKey());

        // Second recall sees RECALL status and does not emit duplicate recall push
        existing.setStatus(MessageStatus.RECALL.code());
        groupService.recallMessage(9001L);
        verify(imClient, times(1)).sendGroupMessage(any());
    }

    @Test
    void p402_loadOfflineMessageGuardsDeliveredUpdateWithPendingStatus() {
        PrivateMessage pendingMsg = new PrivateMessage();
        pendingMsg.setId(7001L);
        pendingMsg.setSendId(202L);
        pendingMsg.setRecvId(101L);
        pendingMsg.setConvKey("101_202");
        pendingMsg.setStatus(MessageStatus.PENDING.code());
        pendingMsg.setSendTime(new Date());

        when(redisTemplate.opsForValue()).thenReturn(objValueOps);
        when(objValueOps.get(RedisKey.IM_PRIVATE_OFFLINE_TIME_MIN_ID)).thenReturn(0L);
        doReturn(List.of(pendingMsg)).doReturn(List.of()).when(privateService).list(any(Wrapper.class));
        when(messageDeletionService.findByChatType(eq(101L), any())).thenReturn(List.of());
        when(readPositionStore.multiGetPrivatePositions(anyList())).thenReturn(Map.of());
        doReturn(true).when(privateService).update(any(LambdaUpdateWrapper.class));

        privateService.loadOfflineMessage(0L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<LambdaUpdateWrapper<PrivateMessage>> captor = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(privateService).update(captor.capture());
        String sqlSegment = captor.getValue().getSqlSegment();
        assertTrue(sqlSegment.contains("status ="), "Expected conditional status=PENDING guard, got: " + sqlSegment);
    }

    @Test
    void p402_markDeliveredByReceiverDoesNotAllowRogueUserToShadowRealReceiver() {
        lenient().when(stringRedis.opsForHash()).thenReturn(hashOps);
        lenient().when(stringRedis.opsForZSet()).thenReturn(zSetOps);
        when(redissonClient.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH)).thenReturn(lock);

        PrivateMessage staged = new PrivateMessage();
        staged.setId(6001L);
        staged.setSendId(101L);
        staged.setRecvId(202L);
        staged.setStatus(MessageStatus.PENDING.code());
        when(hashOps.multiGet(eq(RedisKey.IM_PRIVATE_MESSAGE_PENDING), anyList()))
                .thenReturn(List.of(JSON.toJSONString(staged)));

        PrivateMessageBatchStore realStore = new PrivateMessageBatchStore(
                stringRedis, jdbcTemplate, redissonClient, redisTemplate);
        realStore.setObservabilityMetrics(metrics);

        // Rogue user 999 reports msg 6001 BEFORE real receiver 202 in same batch
        Map<Long, List<Long>> idsByRecv = new LinkedHashMap<>();
        idsByRecv.put(999L, List.of(6001L));
        idsByRecv.put(202L, List.of(6001L));

        realStore.markDeliveredByReceiver(idsByRecv);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> putAllCaptor = ArgumentCaptor.forClass(Map.class);
        verify(hashOps).putAll(eq(RedisKey.IM_PRIVATE_MESSAGE_PENDING), putAllCaptor.capture());
        PrivateMessage updated = JSON.parseObject(putAllCaptor.getValue().get("6001"), PrivateMessage.class);
        assertEquals(MessageStatus.DELIVERED.code(), updated.getStatus());

        // DB update must include BOTH (6001, 999) and (6001, 202) pairs so real receiver 202 is updated
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).update(anyString(), argsCaptor.capture());
        List<Object> args = List.of(argsCaptor.getValue());
        assertTrue(args.contains(202L), "Real receiver 202 must not be shadowed by rogue user 999");

        // Verify P4-00 sharding extension default = 1 preserves exact legacy keys
        assertEquals(1, realStore.getShardCount());
        assertEquals(RedisKey.IM_PRIVATE_MESSAGE_PENDING, realStore.pendingHashKey(realStore.resolveShard("101_202")));
        realStore.setShardConfig(4, null);
        int shard = realStore.resolveShard("101_202");
        assertTrue(shard >= 0 && shard < 4);
        assertEquals(RedisKey.IM_PRIVATE_MESSAGE_PENDING + ":" + shard, realStore.pendingHashKey(shard));
    }
}
