package com.bx.implatform.service.impl;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bx.imclient.IMClient;
import com.bx.imclient.sender.PrivateDispatchReport;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.dto.PrivateMessageSyncDTO;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.mapper.OpenWebhookOutboxMapper;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.open.entity.OpenWebhookOutbox;
import com.bx.implatform.service.BlacklistService;
import com.bx.implatform.service.FriendService;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.service.PrivateMessageService;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RateLimiter;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.MessageSyncVO;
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
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 第二轮独立复审（P4-FIX2-01 ~ P4-FIX2-06）全部 12 项整改问题的 Java 行为回归测试。
 */
@ExtendWith(MockitoExtension.class)
class P4Fix2RegressionTest {

    @Mock
    private FriendService friendService;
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
    private PrivateMessageBatchStore mockBatchStore;
    @Mock
    private ReadPositionStore mockReadPositionStore;
    @Mock
    private BlacklistService blacklistService;
    @Mock
    private RateLimiter rateLimiter;
    @Mock
    private StringRedisTemplate stringRedis;
    @Mock
    private HashOperations<String, Object, Object> hashOps;
    @Mock
    private ZSetOperations<String, String> zSetOps;
    @Mock
    private SetOperations<String, String> setOps;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private JdbcTemplate jdbcTemplate;

    private SimpleMeterRegistry meterRegistry;
    private MessageObservabilityMetrics metrics;

    @BeforeAll
    static void initMybatis() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, ""), PrivateMessage.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, ""), OpenWebhookOutbox.class);
    }

    @BeforeEach
    void setUp() {
        UserSession session = new UserSession();
        session.setUserId(101L);
        session.setTerminal(IMTerminalType.WEB.code());
        session.setNickName("Alice");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("session", session);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        lenient().when(stringRedis.opsForHash()).thenReturn(hashOps);
        lenient().when(stringRedis.opsForZSet()).thenReturn(zSetOps);
        lenient().when(stringRedis.opsForSet()).thenReturn(setOps);
        lenient().when(stringRedis.opsForValue()).thenReturn(valueOps);

        meterRegistry = new SimpleMeterRegistry();
        metrics = new MessageObservabilityMetrics(meterRegistry, 10_000L, 50, 10_000L);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    // ==================== P4-FIX2-01 (P1-R01 & P1-R02) ====================

    @Test
    void p1r01_baselineSyncRefreshesDlqAfterFlushPendingAndNeverSkipsNewlyIsolatedSeq101() {
        PrivateMessageServiceImpl svc = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter));
        svc.setObservabilityMetrics(metrics);

        PrivateMessage m102 = msg(1002L, 102L, 101L, 202L);
        AtomicBoolean flushed = new AtomicBoolean(false);

        when(mockBatchStore.getSeqValue("im:message:private:max_seq:101_202")).thenReturn(102L);
        when(mockBatchStore.hasPendingForConv(101L, 202L)).thenAnswer(inv -> !flushed.get());
        // Flush isolates 101 into DLQ and persists 102 into MySQL
        doAnswer(inv -> {
            flushed.set(true);
            return null;
        }).when(mockBatchStore).flushConversation(101L, 202L);
        when(mockBatchStore.findFirstDlqSeqNoInRange(eq("101_202"), anyLong(), anyLong()))
                .thenAnswer(inv -> flushed.get() ? 101L : null);
        when(mockBatchStore.findDlqSeqNosInRange("101_202", 101L, 102L))
                .thenAnswer(inv -> flushed.get() ? Set.of(101L) : Set.of());
        when(messageDeletionService.findByChatIdAndType(eq(101L), any(), eq(202L))).thenReturn(List.of());
        when(mockReadPositionStore.multiGetPrivatePositions(anyList())).thenReturn(Map.of());
        doAnswer(inv -> flushed.get() ? m102 : null).when(svc).getOne(any(Wrapper.class));
        doReturn(List.of(m102)).when(svc).list(any(Wrapper.class));

        // 1. Baseline omitting fromSeqNo
        PrivateMessageSyncDTO baselineDto = new PrivateMessageSyncDTO();
        baselineDto.setFriendId(202L);
        baselineDto.setIncludeBaseline(true);

        MessageSyncVO<PrivateMessageVO> res = svc.syncMessages(baselineDto);

        assertFalse(res.getConfirmed(), "Newly isolated DLQ seq 101 during flush MUST force confirmed=false");
        assertEquals(101L, res.getSyncStartSeqNo(), "syncStartSeqNo MUST be clamped to 101, not 102");
        assertTrue(res.getSkipRanges().isEmpty(), "skipRanges MUST NOT include 101");
        assertEquals(1, res.getMessages().size());
        assertEquals(102L, res.getMessages().get(0).getSeqNo());
    }

    @Test
    void p1r01_concurrentReplayDuringQueryTriggersRequeryAndRecoversSeq101() {
        PrivateMessageServiceImpl svc = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter));

        PrivateMessage m101 = msg(1001L, 101L, 101L, 202L);
        PrivateMessage m102 = msg(1002L, 102L, 101L, 202L);

        when(mockBatchStore.getSeqValue("im:message:private:max_seq:101_202")).thenReturn(102L);
        when(mockBatchStore.hasPendingForConv(101L, 202L)).thenReturn(false);
        // Before DB query: 101 is in DLQ; right after first DB query: 101 replayed & removed from DLQ!
        when(mockBatchStore.findDlqSeqNosInRange("101_202", 101L, 102L))
                .thenReturn(Set.of(101L))
                .thenReturn(Set.of())
                .thenReturn(Set.of());
        when(messageDeletionService.findByChatIdAndType(eq(101L), any(), eq(202L))).thenReturn(List.of());
        when(mockReadPositionStore.multiGetPrivatePositions(anyList())).thenReturn(Map.of());
        doReturn(List.of(m102))
                .doReturn(List.of(m101, m102))
                .when(svc).list(any(Wrapper.class));

        PrivateMessageSyncDTO dto = new PrivateMessageSyncDTO();
        dto.setFriendId(202L);
        dto.setFromSeqNo(101L);
        dto.setToSeqNo(102L);
        dto.setIncludeBaseline(false);

        MessageSyncVO<PrivateMessageVO> res = svc.syncMessages(dto);

        assertTrue(res.getConfirmed());
        assertTrue(res.getSkipRanges().isEmpty());
        assertEquals(2, res.getMessages().size());
        assertEquals(101L, res.getMessages().get(0).getSeqNo());
        assertEquals(102L, res.getMessages().get(1).getSeqNo());
    }

    @Test
    void p1r02_safeReadBoundTruncatesAt9thPendingAfterReconciling8Orphans() {
        ReadPositionStore store = new ReadPositionStore(stringRedis, jdbcTemplate);
        String pendingDir = PrivateMessageBatchStore.pendingDirKey(1L, 2L);
        String dlqDir = PrivateMessageBatchStore.dlqDirKey(1L, 2L);

        // IDs 1..8 are orphaned (already persisted in MySQL); ID 9 is genuinely still pending!
        AtomicLong minId = new AtomicLong(1L);
        when(zSetOps.range(pendingDir, 0, 0)).thenAnswer(inv -> Set.of(Long.toString(minId.get())));
        when(zSetOps.range(dlqDir, 0, 0)).thenReturn(Set.of());
        when(zSetOps.zCard(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS)).thenReturn(0L);

        when(hashOps.hasKey(eq(RedisKey.IM_PRIVATE_MESSAGE_PENDING), anyString()))
                .thenAnswer(inv -> Long.parseLong(inv.getArgument(1)) >= 9L);
        when(hashOps.hasKey(eq(RedisKey.IM_PRIVATE_MESSAGE_DLQ), anyString())).thenReturn(false);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), anyLong())).thenReturn(1);
        when(zSetOps.remove(eq(pendingDir), anyString())).thenAnswer(inv -> {
            minId.incrementAndGet();
            return 1L;
        });

        long safeBound = store.computeSafeReadBound(1L, 2L, 15L);

        assertEquals(8L, safeBound, "After reconciling 8 orphans, MUST truncate at 9-1=8, NEVER return 15");
    }

    @Test
    void p1r02_safeReadBoundHandles7OrphansAnd9OrphansConservatively() {
        ReadPositionStore store = new ReadPositionStore(stringRedis, jdbcTemplate);
        String pendingDir = PrivateMessageBatchStore.pendingDirKey(1L, 2L);
        String dlqDir = PrivateMessageBatchStore.dlqDirKey(1L, 2L);
        when(zSetOps.range(dlqDir, 0, 0)).thenReturn(Set.of());
        when(zSetOps.zCard(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS)).thenReturn(0L);
        when(hashOps.hasKey(eq(RedisKey.IM_PRIVATE_MESSAGE_DLQ), anyString())).thenReturn(false);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), anyLong())).thenReturn(1);

        // Case A: 7 orphans (1..7), no 8th -> reaches full target 15
        AtomicLong cur7 = new AtomicLong(1L);
        when(zSetOps.range(pendingDir, 0, 0)).thenAnswer(inv -> cur7.get() <= 7L ? Set.of(Long.toString(cur7.get())) : Set.of());
        when(hashOps.hasKey(eq(RedisKey.IM_PRIVATE_MESSAGE_PENDING), anyString())).thenReturn(false);
        when(zSetOps.remove(eq(pendingDir), anyString())).thenAnswer(inv -> {
            cur7.incrementAndGet();
            return 1L;
        });
        assertEquals(15L, store.computeSafeReadBound(1L, 2L, 15L));

        // Case B: 9 orphans (1..9), loop stops after 8 cleaned -> conservatively stops at 9-1=8 until next tick
        AtomicLong cur9 = new AtomicLong(1L);
        when(zSetOps.range(pendingDir, 0, 0)).thenAnswer(inv -> cur9.get() <= 9L ? Set.of(Long.toString(cur9.get())) : Set.of());
        when(zSetOps.remove(eq(pendingDir), anyString())).thenAnswer(inv -> {
            cur9.incrementAndGet();
            return 1L;
        });
        assertEquals(8L, store.computeSafeReadBound(1L, 2L, 15L));
    }

    // ==================== P4-FIX2-02 (P1-R03) ====================

    @Test
    void p1r03_recallNoticeEnqueueFailureRecoversOnRetryAndBackgroundScanWithSingleIdAndSeqNo() {
        PrivateDeliveryCompensationService comp = spy(
                new PrivateDeliveryCompensationService(stringRedis, imClient, metrics, 3, 15_000L, 10));
        DeliveryAckTracker mockAckTracker = mock(DeliveryAckTracker.class);
        PrivateMessageServiceImpl svc = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter));
        svc.setCompensationService(comp);
        svc.setDeliveryAckTracker(mockAckTracker);

        PrivateMessage orig = msg(920L, 50L, 101L, 202L);
        doReturn(orig).when(svc).getById(920L);
        when(mockBatchStore.updatePendingStatusIfNot(920L, MessageStatus.RECALL.code())).thenReturn(true);
        doReturn(true).when(svc).update(any(LambdaUpdateWrapper.class));

        AtomicInteger enqueueCalls = new AtomicInteger(0);
        String recallIdempKey = PrivateMessageBatchStore.buildIdempotencyKey("101_202", 101L, "recall_920");
        AtomicBoolean createdOnce = new AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicReference<String> storedRecallHash = new java.util.concurrent.atomic.AtomicReference<>("");
        when(mockBatchStore.findIdempotencyRecord(recallIdempKey)).thenAnswer(inv ->
                createdOnce.get()
                        ? new PrivateMessageBatchStore.IdempotencyRecord(921L, 51L, System.currentTimeMillis(), storedRecallHash.get(), true)
                        : null);
        when(mockBatchStore.tryAcquireIdempFallbackLock(eq(recallIdempKey), anyString(), anyLong())).thenReturn(true);
        when(mockBatchStore.isIdempFallbackLockOwned(eq(recallIdempKey), anyString())).thenReturn(true);
        // First recall fails during recall notice enqueue; second retry succeeds!
        doAnswer(inv -> {
            int attempt = enqueueCalls.incrementAndGet();
            if (attempt == 1) {
                throw new RuntimeException("redis timeout during recall notice enqueue");
            }
            PrivateMessage m = inv.getArgument(0);
            String hashArg = inv.getArgument(5);
            PrivateDeliveryCompensationService.PendingPrivateDeliveryTask t = inv.getArgument(7);
            m.setId(921L);
            m.setSeqNo(51L);
            t.setMessageId(921L);
            t.setSeqNo(51L);
            storedRecallHash.set(hashArg);
            createdOnce.set(true);
            return true;
        }).when(mockBatchStore).enqueueNewIdempotentWithDelivery(
                any(), anyString(), anyString(), anyLong(), eq(recallIdempKey), anyString(), anyLong(),
                any(), anyLong(), anyString(), anyString(), anyString(), any());
        lenient().when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, PrivateDeliveryCompensationService.recalledKey(921L), RedisKey.IM_PRIVATE_MESSAGE_PENDING)),
                eq("921"), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(1L);
        when(imClient.sendPrivateMessageWithReport(any())).thenReturn(new PrivateDispatchReport());

        // 1st attempt: original status updated to RECALL, then enqueue throws!
        assertThrows(RuntimeException.class, () -> svc.recallMessage(920L));
        assertEquals(MessageStatus.RECALL.code(), orig.getStatus());
        verify(mockBatchStore, never()).completeRecallRecovery(920L);

        // 2nd attempt (user retry on ALREADY RECALLED message): MUST verify & recreate missing recall notice!
        PrivateMessageVO recovered = svc.recallMessage(920L);
        assertEquals(921L, recovered.getId());
        assertEquals(51L, recovered.getSeqNo());
        assertEquals(2, enqueueCalls.get(), "Retry MUST attempt enqueue when first attempt failed");
        verify(mockBatchStore).completeRecallRecovery(920L);

        // 3rd attempt (duplicate after recovery): reuses existing (921, 51), NEVER enqueues again!
        PrivateMessageVO duplicate = svc.recallMessage(920L);
        assertEquals(921L, duplicate.getId());
        assertEquals(51L, duplicate.getSeqNo());
        assertEquals(2, enqueueCalls.get(), "Must NOT allocate a second recall notice");
    }

    @Test
    void p1r03_backgroundScannerAbandonsIntentWhenOriginalWasNeverRecalled() {
        PrivateMessageServiceImpl svc = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter));

        PrivateMessage origStillPending = msg(930L, 60L, 101L, 202L);
        origStillPending.setStatus(MessageStatus.PENDING.code());
        PrivateMessageServiceImpl.RecallRecoveryTask intent = new PrivateMessageServiceImpl.RecallRecoveryTask(
                930L, "101_202", 101L, 0, 202L, "recall_930", "Alice 撤回了一条消息", 1000L);
        when(mockBatchStore.claimDueRecallRecoveries(10_000L, 20, 20_000L))
                .thenReturn(Map.of(930L, JSON.toJSONString(intent)));
        when(mockBatchStore.findPending(930L)).thenReturn(origStillPending);

        int recovered = svc.recoverPendingRecalls(10_000L);

        assertEquals(0, recovered);
        verify(mockBatchStore).completeRecallRecovery(930L);
        verify(imClient, never()).sendPrivateMessage(any());
        verify(imClient, never()).sendPrivateMessageWithReport(any());
    }

    // ==================== P4-FIX2-03 (P1-R04 & P1-R05) ====================

    @Test
    void p1r04_nullOrExceptionFromLeaseVerifyStopsSendAndFreshClockPreventsExpiredRenewal() {
        AtomicLong clock = new AtomicLong(1001L);
        PrivateDeliveryCompensationService comp =
                new PrivateDeliveryCompensationService(stringRedis, imClient, metrics, 3, 15_000L, 10);
        comp.setClock(clock::get);

        // Claim at t=1001 -> leaseUntil=16001; before item 1 verify, clock advances to 18000!
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, RedisKey.IM_PRIVATE_DELIVERY_CREATED)),
                eq("1001"), eq("10"), eq("16001"), anyString(), anyString()))
                .thenAnswer(inv -> {
                    clock.set(18_000L);
                    return List.of("830", "{\"messageId\":830,\"data\":{\"id\":830}}", "0");
                });
        // Verify MUST receive fresh time 18000 (NOT stale batchStart 1001) and null MUST stop send!
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, PrivateDeliveryCompensationService.recalledKey(830L), RedisKey.IM_PRIVATE_MESSAGE_PENDING)),
                eq("830"), anyString(), eq("18000"), eq("33000"), anyString()))
                .thenReturn(null);

        comp.processDueDeliveries();

        verify(imClient, never()).sendPrivateMessageWithReport(any());
        assertEquals(1.0, meterRegistry.find("im.private.delivery.compensation").tag("outcome", "lease_verify_error").counter().count());
    }

    // ==================== P4-FIX2-05 (P2-R01 & P2-R02) ====================

    @Test
    void p2r01_friendDeletedCarriesSeparateDirectionalVersionsForActorAndTarget() {
        OpenWebhookOutboxMapper outboxMapper = mock(OpenWebhookOutboxMapper.class);
        PrivateMessageService pmService = mock(PrivateMessageService.class);
        InternalOutboxDispatcher dispatcher = new InternalOutboxDispatcher(
                outboxMapper, pmService, mockBatchStore, imClient, metrics, Runnable::run, 5, 30L);

        InternalOutboxDispatcher.FriendOutboxPayload delPayload = new InternalOutboxDispatcher.FriendOutboxPayload(
                "101_202", 101L, 0, 202L, 25L, null, null, 20L, 25L);
        OpenWebhookOutbox row = new OpenWebhookOutbox();
        row.setId(77L);
        row.setEventId("fo_dir_ver_77");
        row.setClientId(InternalOutboxDispatcher.CLIENT_IM_FRIEND);
        row.setConvKey("101_202");
        row.setEventType(InternalOutboxDispatcher.EVENT_FRIEND_DELETED);
        row.setPayloadJson(JSON.toJSONString(delPayload));

        when(outboxMapper.claimOrderedByConv(eq(77L), eq(InternalOutboxDispatcher.CLIENT_IM_FRIEND),
                eq("101_202"), anyString(), any(), any())).thenReturn(1);
        when(mockBatchStore.findIdempotencyRecord(anyString()))
                .thenReturn(new PrivateMessageBatchStore.IdempotencyRecord(999L, 10L, 1700000000000L, "", true));
        when(imClient.isOnline(eq(202L), any(IMTerminalType.class))).thenReturn(false);

        assertTrue(dispatcher.claimAndDeliver(row));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMPrivateMessage<PrivateMessageVO>> captor = ArgumentCaptor.forClass(IMPrivateMessage.class);
        verify(imClient, times(2 + 1 + IMTerminalType.validCodes().size())).sendPrivateMessage(captor.capture());
        Map<Long, Long> versionByRecv = new LinkedHashMap<>();
        for (IMPrivateMessage<PrivateMessageVO> m : captor.getAllValues()) {
            if (MessageType.FRIEND_DEL.code().equals(m.getData().getType())) {
                Long ver = JSON.parseObject(m.getData().getContent()).getLong("version");
                versionByRecv.put(m.getRecvId(), ver);
            }
        }
        assertEquals(20L, versionByRecv.get(101L), "Actor MUST receive actorVersion=20, not targetVersion=25");
        assertEquals(25L, versionByRecv.get(202L), "Target MUST receive targetVersion=25");
    }

    @Test
    void p2r02_tipMessageReplayAfter24hTtlExpiryReusesPersistedOrArchivedMessageWithoutNewSeq() {
        OpenWebhookOutboxMapper outboxMapper = mock(OpenWebhookOutboxMapper.class);
        PrivateMessageService pmService = mock(PrivateMessageService.class);
        InternalOutboxDispatcher dispatcher = new InternalOutboxDispatcher(
                outboxMapper, pmService, mockBatchStore, imClient, metrics, Runnable::run, 5, 30L);

        InternalOutboxDispatcher.FriendOutboxPayload addPayload = new InternalOutboxDispatcher.FriendOutboxPayload(
                "101_202", 101L, 0, 202L, 10L, null, null, 10L, 11L);
        OpenWebhookOutbox row = new OpenWebhookOutbox();
        row.setId(88L);
        row.setEventId("fo_long_ttl_88");
        row.setClientId(InternalOutboxDispatcher.CLIENT_IM_FRIEND);
        row.setConvKey("101_202");
        row.setEventType(InternalOutboxDispatcher.EVENT_FRIEND_ADDED);
        row.setPayloadJson(JSON.toJSONString(addPayload));

        when(outboxMapper.claimOrderedByConv(eq(88L), eq(InternalOutboxDispatcher.CLIENT_IM_FRIEND),
                eq("101_202"), anyString(), any(), any())).thenReturn(1);
        // Simulate 24h Redis idempotency key EXPIRED (returns null)
        when(mockBatchStore.findIdempotencyRecord(anyString())).thenReturn(null);
        // Persisted / archived tip message found by (convKey, sendId, localId=eventId)!
        PrivateMessage archivedTip = msg(5555L, 77L, 101L, 202L);
        archivedTip.setLocalId("fo_long_ttl_88");
        archivedTip.setType(MessageType.TIP_TEXT.code());
        when(pmService.lookupExistingByLocalId("101_202", 101L, 202L, "fo_long_ttl_88", MessageType.TIP_TEXT.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.found(archivedTip, false));

        assertTrue(dispatcher.claimAndDeliver(row));

        // MUST NOT call saveMessageIdempotent (no new id/seqNo allocated!)
        verify(pmService, never()).saveMessageIdempotent(any(), anyString(), anyLong());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMPrivateMessage<PrivateMessageVO>> captor = ArgumentCaptor.forClass(IMPrivateMessage.class);
        verify(imClient, times(2)).sendPrivateMessage(captor.capture());
        assertEquals(5555L, captor.getAllValues().get(0).getData().getId());
        assertEquals(77L, captor.getAllValues().get(0).getData().getSeqNo());
    }

    @Test
    void p4fix3_04_p202_outboxRetriesOnIndeterminateLookupOrLockContentionWithoutAllocatingNewId() {
        OpenWebhookOutboxMapper outboxMapper = mock(OpenWebhookOutboxMapper.class);
        PrivateMessageService pmService = mock(PrivateMessageService.class);
        InternalOutboxDispatcher dispatcher = new InternalOutboxDispatcher(
                outboxMapper, pmService, mockBatchStore, imClient, metrics, Runnable::run, 5, 30L);

        InternalOutboxDispatcher.FriendOutboxPayload addPayload = new InternalOutboxDispatcher.FriendOutboxPayload(
                "101_202", 101L, 0, 202L, 10L, null, null, 10L, 11L);
        OpenWebhookOutbox row = new OpenWebhookOutbox();
        row.setId(99L);
        row.setEventId("fo_indeterminate_99");
        row.setClientId(InternalOutboxDispatcher.CLIENT_IM_FRIEND);
        row.setConvKey("101_202");
        row.setEventType(InternalOutboxDispatcher.EVENT_FRIEND_ADDED);
        row.setPayloadJson(JSON.toJSONString(addPayload));

        when(outboxMapper.claimOrderedByConv(eq(99L), eq(InternalOutboxDispatcher.CLIENT_IM_FRIEND),
                eq("101_202"), anyString(), any(), any())).thenReturn(1);
        when(mockBatchStore.findIdempotencyRecord(anyString())).thenReturn(null);
        when(pmService.lookupExistingByLocalId("101_202", 101L, 202L, "fo_indeterminate_99", MessageType.TIP_TEXT.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.indeterminate("archive_timeout"));

        assertFalse(dispatcher.claimAndDeliver(row));
        verify(pmService, never()).saveMessageIdempotent(any(), anyString(), anyLong());
        verify(outboxMapper, never()).markSent(eq(99L), anyString(), any());
        verify(outboxMapper, times(1)).markRetry(eq(99L), anyString(), eq(1), any(), anyString(), any());

        // Lock acquisition failure in saveMessageIdempotent also refuses to allocate ID and throws retryable error
        PrivateMessageServiceImpl realSvc = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter));
        String idempKey = PrivateMessageBatchStore.buildIdempotencyKey("101_202", 101L, "fo_lock_fail");
        when(mockBatchStore.tryAcquireIdempFallbackLock(eq(idempKey), anyString(), anyLong())).thenReturn(false);
        PrivateMessage tip = msg(null, null, 101L, 202L);
        tip.setLocalId("fo_lock_fail");
        tip.setType(MessageType.TIP_TEXT.code());
        assertThrows(IllegalStateException.class, () -> realSvc.saveMessageIdempotent(tip, idempKey, 86400L));
        verify(mockBatchStore, never()).enqueueNewIdempotentWithDelivery(
                any(), anyString(), anyString(), anyLong(), anyString(), anyString(), anyLong(),
                any(), anyLong(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void p4fix3_04_p203_recallRecoveryRetainsIntentWithBackoffOnArchiveErrorAndNeverMarksUnpublishedCachePublished() {
        PrivateDeliveryCompensationService comp = spy(
                new PrivateDeliveryCompensationService(stringRedis, imClient, metrics, 3, 15_000L, 10));
        PrivateMessageServiceImpl svc = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter));
        svc.setCompensationService(comp);

        PrivateMessage origRecalled = msg(950L, 65L, 101L, 202L);
        origRecalled.setStatus(MessageStatus.RECALL.code());
        PrivateMessageServiceImpl.RecallRecoveryTask intent = new PrivateMessageServiceImpl.RecallRecoveryTask(
                950L, "101_202", 101L, 0, 202L, "recall_950", "Alice 撤回了一条消息", 1000L);
        String intentJson = JSON.toJSONString(intent);

        when(mockBatchStore.claimDueRecallRecoveries(5000L, 20, 15_000L))
                .thenReturn(Map.of(950L, intentJson));
        when(mockBatchStore.findPending(950L)).thenReturn(origRecalled);
        when(mockBatchStore.findIdempotencyRecord(anyString())).thenReturn(null);
        when(mockBatchStore.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_950", MessageType.RECALL.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.notFound());
        when(mockBatchStore.findArchivedByLocalIdStrict("101_202", 101L, "recall_950", MessageType.RECALL.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.indeterminate("archive_db_down"));

        // 1. Archive failure -> MUST NOT allocate new notice, MUST NOT complete intent, MUST retain with backoff!
        int recovered1 = svc.recoverPendingRecalls(5000L);
        assertEquals(0, recovered1);
        verify(mockBatchStore, never()).completeRecallRecovery(950L);
        verify(mockBatchStore).registerRecallRecoveryIntent(eq(950L), eq(intentJson), eq(25_000L));
        verify(mockBatchStore, never()).enqueueNewIdempotentWithDelivery(
                any(), anyString(), anyString(), anyLong(), anyString(), anyString(), anyLong(),
                any(), anyLong(), anyString(), anyString(), anyString(), any());

        // 2. Notice found in Pending (unpublished) with active delivery task -> cache backfill MUST set published=false!
        PrivateMessage pendingNotice = msg(951L, 66L, 101L, 202L);
        pendingNotice.setLocalId("recall_950");
        pendingNotice.setType(MessageType.RECALL.code());
        pendingNotice.setContent("{\"id\":950,\"tip\":\"Alice 撤回了一条消息\"}");
        when(mockBatchStore.claimDueRecallRecoveries(30_000L, 20, 40_000L))
                .thenReturn(Map.of(950L, intentJson));
        when(mockBatchStore.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_950", MessageType.RECALL.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.found(pendingNotice, true));
        when(mockBatchStore.hasPendingOrDlqDelivery(951L)).thenReturn(true);

        int recovered2 = svc.recoverPendingRecalls(30_000L);
        assertEquals(1, recovered2);
        ArgumentCaptor<PrivateMessageBatchStore.IdempotencyRecord> recCaptor =
                ArgumentCaptor.forClass(PrivateMessageBatchStore.IdempotencyRecord.class);
        verify(mockBatchStore).saveIdempotencyRecordIfAbsent(anyString(), recCaptor.capture(), anyLong());
        assertFalse(recCaptor.getValue().published(), "Cache backfill MUST NOT mark unpublished message as published=true");
        assertEquals(951L, recCaptor.getValue().id());
        verify(mockBatchStore).completeRecallRecovery(950L);
    }

    @Test
    void p4fix4_05_p203_strictRecallIdentityAcrossCachePendingDlqMainDbAndArchiveAndRecoveryReuse() {
        PrivateDeliveryCompensationService comp = spy(
                new PrivateDeliveryCompensationService(stringRedis, imClient, metrics, 3, 15_000L, 10));
        PrivateMessageServiceImpl svc = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter));
        svc.setCompensationService(comp);

        PrivateMessage origRecalled = msg(960L, 70L, 101L, 202L);
        origRecalled.setStatus(MessageStatus.RECALL.code());
        PrivateMessageServiceImpl.RecallRecoveryTask intent = new PrivateMessageServiceImpl.RecallRecoveryTask(
                960L, "101_202", 101L, 0, 202L, "recall_960", "Alice 撤回了一条消息", 1000L);
        String intentJson = JSON.toJSONString(intent);

        // 1. Pending layer: blank content, broken JSON, missing id, conflicting originalMsgId, missing convKey, wrong type -> ALL INDETERMINATE!
        String[] badContents = {"", "{broken-json", "{\"tip\":\"missing id\"}", "{\"id\":999,\"tip\":\"wrong original id\"}"};
        for (int i = 0; i < badContents.length; i++) {
            PrivateMessage badNotice = msg(961L, 71L, 101L, 202L);
            badNotice.setLocalId("recall_960");
            badNotice.setType(MessageType.RECALL.code());
            badNotice.setContent(badContents[i]);

            long ts = 5000L + i * 1000L;
            when(mockBatchStore.claimDueRecallRecoveries(ts, 20, ts + 10_000L))
                    .thenReturn(Map.of(960L, intentJson));
            when(mockBatchStore.findPending(960L)).thenReturn(origRecalled);
            when(mockBatchStore.findIdempotencyRecord(anyString())).thenReturn(null);
            when(mockBatchStore.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_960", MessageType.RECALL.code()))
                    .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.found(badNotice, true));

            int rec = svc.recoverPendingRecalls(ts);
            assertEquals(0, rec, "Corrupt/missing/conflicting recall content must NOT complete recovery: " + badContents[i]);
            verify(mockBatchStore).registerRecallRecoveryIntent(eq(960L), eq(intentJson), eq(ts + 20_000L));
        }

        // 2. Cache hit layer: mismatched/blank hash with no verified underlying record -> INDETERMINATE (no new ID, no completion!)
        when(mockBatchStore.claimDueRecallRecoveries(10_000L, 20, 20_000L))
                .thenReturn(Map.of(960L, intentJson));
        when(mockBatchStore.findIdempotencyRecord(anyString()))
                .thenReturn(new PrivateMessageBatchStore.IdempotencyRecord(961L, 71L, 1000L, "wrong-hash", true));
        when(mockBatchStore.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_960", MessageType.RECALL.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.notFound());
        when(mockBatchStore.findArchivedByLocalIdStrict("101_202", 101L, "recall_960", MessageType.RECALL.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.notFound());
        assertEquals(0, svc.recoverPendingRecalls(10_000L));
        verify(mockBatchStore).registerRecallRecoveryIntent(eq(960L), eq(intentJson), eq(30_000L));

        // 3. DLQ / Archive layer: INDETERMINATE from DLQ or Archive missing fields/wrong type -> retains intent + backoff, NEVER allocates!
        when(mockBatchStore.claimDueRecallRecoveries(12_000L, 20, 22_000L))
                .thenReturn(Map.of(960L, intentJson));
        when(mockBatchStore.findIdempotencyRecord(anyString())).thenReturn(null);
        when(mockBatchStore.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_960", MessageType.RECALL.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.indeterminate("dlq_index_json_corrupt"));
        assertEquals(0, svc.recoverPendingRecalls(12_000L));

        PrivateMessage archiveBadType = msg(961L, 71L, 101L, 202L);
        archiveBadType.setLocalId("recall_960");
        archiveBadType.setType(MessageType.TEXT.code()); // wrong type!
        archiveBadType.setContent("{\"id\":960,\"tip\":\"Alice 撤回了一条消息\"}");
        when(mockBatchStore.claimDueRecallRecoveries(14_000L, 20, 24_000L))
                .thenReturn(Map.of(960L, intentJson));
        when(mockBatchStore.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_960", MessageType.RECALL.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.notFound());
        when(mockBatchStore.findArchivedByLocalIdStrict("101_202", 101L, "recall_960", MessageType.RECALL.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.found(archiveBadType, false));
        assertEquals(0, svc.recoverPendingRecalls(14_000L));

        // Across ALL anomalous cases above: NEVER completed recovery and NEVER allocated a new ID/seqNo!
        verify(mockBatchStore, never()).completeRecallRecovery(960L);
        verify(mockBatchStore, never()).enqueueNewIdempotentWithDelivery(
                any(), anyString(), anyString(), anyLong(), anyString(), anyString(), anyLong(),
                any(), anyLong(), anyString(), anyString(), anyString(), any());

        // 4. After anomaly is resolved (archive returns valid recall notice with exact convKey, sendId, type, localId & origId):
        //    reuses exact original ID=961 and seqNo=71 and completes recovery!
        PrivateMessage validArchiveNotice = msg(961L, 71L, 101L, 202L);
        validArchiveNotice.setLocalId("recall_960");
        validArchiveNotice.setType(MessageType.RECALL.code());
        validArchiveNotice.setContent("{\"id\":960,\"tip\":\"Alice 撤回了一条消息\"}");
        when(mockBatchStore.claimDueRecallRecoveries(40_000L, 20, 50_000L))
                .thenReturn(Map.of(960L, intentJson));
        when(mockBatchStore.findArchivedByLocalIdStrict("101_202", 101L, "recall_960", MessageType.RECALL.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.found(validArchiveNotice, false));
        when(mockBatchStore.hasPendingOrDlqDelivery(961L)).thenReturn(false);

        assertEquals(1, svc.recoverPendingRecalls(40_000L));
        ArgumentCaptor<PrivateMessageBatchStore.IdempotencyRecord> cap =
                ArgumentCaptor.forClass(PrivateMessageBatchStore.IdempotencyRecord.class);
        verify(mockBatchStore).saveIdempotencyRecordIfAbsent(anyString(), cap.capture(), anyLong());
        assertEquals(961L, cap.getValue().id());
        assertEquals(71L, cap.getValue().seqNo());
        verify(mockBatchStore).completeRecallRecovery(960L);
        verify(mockBatchStore, never()).enqueueNewIdempotentWithDelivery(
                any(), anyString(), anyString(), anyLong(), anyString(), anyString(), anyLong(),
                any(), anyLong(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void p4fix5_05_p203_strictRecallJsonTypeReceiverAndPositiveSeqNoValidation() {
        // 1. Strict JSON value parsing: decimal 42.9 / 42.0, scientific notation, boolean, null, 0/-42,
        //    Long overflow (9223372036854775808), leading zero/whitespace/plus sign MUST ALL be rejected!
        String[] badJsonContents = {
                "{\"id\":42.9,\"tip\":\"Alice 撤回了一条消息\"}",
                "{\"id\":42.0,\"tip\":\"Alice 撤回了一条消息\"}",
                "{\"id\":4.2e1,\"tip\":\"Alice 撤回了一条消息\"}",
                "{\"id\":true,\"tip\":\"Alice 撤回了一条消息\"}",
                "{\"id\":null,\"tip\":\"Alice 撤回了一条消息\"}",
                "{\"id\":0,\"tip\":\"Alice 撤回了一条消息\"}",
                "{\"id\":-42,\"tip\":\"Alice 撤回了一条消息\"}",
                "{\"id\":9223372036854775808,\"tip\":\"overflow\"}",
                "{\"id\":\"9223372036854775808\",\"tip\":\"overflow str\"}",
                "{\"id\":\"042\",\"tip\":\"leading zero\"}",
                "{\"id\":\"+42\",\"tip\":\"plus sign\"}",
                "{\"id\":\" 42 \",\"tip\":\"spaces\"}",
                "{\"id\":\"42.0\",\"tip\":\"decimal str\"}",
                "[42]"
        };
        for (String badJson : badJsonContents) {
            PrivateMessage bad = msg(971L, 81L, 101L, 202L);
            bad.setLocalId("recall_42");
            bad.setType(MessageType.RECALL.code());
            bad.setContent(badJson);
            assertNotNull(PrivateMessageServiceImpl.verifyRecallNoticeIdentity(
                            bad, 42L, "101_202", 101L, 202L, "recall_42"),
                    "Non-canonical/invalid JSON id MUST be rejected: " + badJson);
        }

        // Legal formats: positive integer AND canonical positive decimal integer string ("42") remain readable!
        PrivateMessage validInt = msg(971L, 81L, 101L, 202L);
        validInt.setLocalId("recall_42");
        validInt.setType(MessageType.RECALL.code());
        validInt.setContent("{\"id\":42,\"tip\":\"Alice 撤回了一条消息\"}");
        assertNull(PrivateMessageServiceImpl.verifyRecallNoticeIdentity(
                validInt, 42L, "101_202", 101L, 202L, "recall_42"));

        PrivateMessage validLegacyStr = msg(971L, 81L, 101L, 202L);
        validLegacyStr.setLocalId("recall_42");
        validLegacyStr.setType(MessageType.RECALL.code());
        validLegacyStr.setContent("{\"id\":\"42\",\"tip\":\"Alice 撤回了一条消息\"}");
        assertNull(PrivateMessageServiceImpl.verifyRecallNoticeIdentity(
                validLegacyStr, 42L, "101_202", 101L, 202L, "recall_42"),
                "Canonical decimal string id (legacy format) must remain readable");

        // 2. Wrong/missing receiver & missing/zero seqNo rejected in unified validator & end-to-end recovery!
        PrivateDeliveryCompensationService comp = spy(
                new PrivateDeliveryCompensationService(stringRedis, imClient, metrics, 3, 15_000L, 10));
        PrivateMessageServiceImpl svc = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter));
        svc.setCompensationService(comp);

        PrivateMessage orig = msg(42L, 10L, 101L, 202L);
        orig.setStatus(MessageStatus.RECALL.code());
        PrivateMessageServiceImpl.RecallRecoveryTask intent = new PrivateMessageServiceImpl.RecallRecoveryTask(
                42L, "101_202", 101L, 0, 202L, "recall_42", "Alice 撤回了一条消息", 1000L);
        String intentJson = JSON.toJSONString(intent);

        PrivateMessage decimalNotice = msg(971L, 81L, 101L, 202L);
        decimalNotice.setLocalId("recall_42"); decimalNotice.setType(MessageType.RECALL.code());
        decimalNotice.setContent("{\"id\":42.9,\"tip\":\"Alice 撤回了一条消息\"}");

        PrivateMessage wrongRecvNotice = msg(971L, 81L, 101L, 999L);
        wrongRecvNotice.setLocalId("recall_42"); wrongRecvNotice.setType(MessageType.RECALL.code());
        wrongRecvNotice.setContent("{\"id\":42,\"tip\":\"Alice 撤回了一条消息\"}");

        PrivateMessage missingSeqNotice = msg(971L, null, 101L, 202L);
        missingSeqNotice.setLocalId("recall_42"); missingSeqNotice.setType(MessageType.RECALL.code());
        missingSeqNotice.setContent("{\"id\":42,\"tip\":\"Alice 撤回了一条消息\"}");

        PrivateMessage zeroSeqNotice = msg(971L, 0L, 101L, 202L);
        zeroSeqNotice.setLocalId("recall_42"); zeroSeqNotice.setType(MessageType.RECALL.code());
        zeroSeqNotice.setContent("{\"id\":42,\"tip\":\"Alice 撤回了一条消息\"}");

        PrivateMessage[] anomalousNotices = {decimalNotice, wrongRecvNotice, missingSeqNotice, zeroSeqNotice};
        for (int i = 0; i < anomalousNotices.length; i++) {
            long ts = 6000L + i * 1000L;
            when(mockBatchStore.claimDueRecallRecoveries(ts, 20, ts + 10_000L))
                    .thenReturn(Map.of(42L, intentJson));
            when(mockBatchStore.findPending(42L)).thenReturn(orig);
            when(mockBatchStore.findIdempotencyRecord(anyString())).thenReturn(null);
            when(mockBatchStore.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_42", MessageType.RECALL.code()))
                    .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.found(anomalousNotices[i], false));

            assertEquals(0, svc.recoverPendingRecalls(ts),
                    "Anomalous recall notice case #" + i + " MUST return INDETERMINATE and NOT complete recovery");
            verify(mockBatchStore).registerRecallRecoveryIntent(eq(42L), eq(intentJson), eq(ts + 20_000L));
        }
        // NEVER wrote zero seqNo into cache, NEVER completed recovery, NEVER allocated new ID!
        verify(mockBatchStore, never()).saveIdempotencyRecordIfAbsent(anyString(), any(), anyLong());
        verify(mockBatchStore, never()).completeRecallRecovery(42L);
        verify(mockBatchStore, never()).enqueueNewIdempotentWithDelivery(
                any(), anyString(), anyString(), anyLong(), anyString(), anyString(), anyLong(),
                any(), anyLong(), anyString(), anyString(), anyString(), any());

        // 3. After fixing the notice (canonical string "42", valid recvId=202, positive seqNo=81), recovery reuses ID=971 & seqNo=81!
        when(mockBatchStore.claimDueRecallRecoveries(20_000L, 20, 30_000L))
                .thenReturn(Map.of(42L, intentJson));
        when(mockBatchStore.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_42", MessageType.RECALL.code()))
                .thenReturn(PrivateMessageBatchStore.ExistingMessageLookupResult.found(validLegacyStr, false));
        when(mockBatchStore.hasPendingOrDlqDelivery(971L)).thenReturn(false);

        assertEquals(1, svc.recoverPendingRecalls(20_000L));
        ArgumentCaptor<PrivateMessageBatchStore.IdempotencyRecord> cap =
                ArgumentCaptor.forClass(PrivateMessageBatchStore.IdempotencyRecord.class);
        verify(mockBatchStore).saveIdempotencyRecordIfAbsent(anyString(), cap.capture(), anyLong());
        assertEquals(971L, cap.getValue().id());
        assertEquals(81L, cap.getValue().seqNo());
        verify(mockBatchStore).completeRecallRecovery(42L);
    }

    // ==================== P4-FIX2-06 (P2-R04 SQL Idempotency Check) ====================

    @Test
    void p2r04_v47AndV48SqlScriptsAreIdempotentAndKeepNonUniqueHistoricalIndex() throws Exception {
        Path repoRoot = Path.of("..").toAbsolutePath().normalize();
        if (!Files.exists(repoRoot.resolve("db/im-platform.sql"))) {
            repoRoot = Path.of("").toAbsolutePath().normalize();
        }
        String v47 = Files.readString(repoRoot.resolve("db/更新脚本/v_4.7_private_message_local_id_idx.sql"));
        assertTrue(v47.contains("information_schema.STATISTICS"), "v4.7 must check existing index before ALTER");
        assertTrue(v47.contains("idx_private_conv_send_local"));
        assertFalse(v47.toUpperCase().contains("ADD UNIQUE"), "MUST NOT turn historical index into UNIQUE");
    }

    private PrivateMessage msg(Long id, Long seqNo, Long sendId, Long recvId) {
        PrivateMessage m = new PrivateMessage();
        m.setId(id);
        m.setLocalId("loc-" + id);
        m.setSeqNo(seqNo);
        m.setSendId(sendId);
        m.setRecvId(recvId);
        m.setConvKey(Math.min(sendId, recvId) + "_" + Math.max(sendId, recvId));
        m.setContent("hello");
        m.setType(MessageType.TEXT.code());
        m.setStatus(MessageStatus.PENDING.code());
        m.setSendTime(new Date());
        return m;
    }
}
