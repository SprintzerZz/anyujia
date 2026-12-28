package com.bx.implatform.service.impl;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bx.imclient.IMClient;
import com.bx.imclient.listener.MessageListener;
import com.bx.imclient.listener.MessageListenerMulticaster;
import com.bx.imcommon.enums.IMListenerType;
import com.bx.imcommon.enums.IMSendCode;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMBatchSendResult;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMSendResult;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.mq.MQMetricsRecorder;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imcommon.mq.MQTopology;
import com.bx.implatform.config.props.DeliveryAckProperties;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.dto.PrivateMessageDTO;
import com.bx.implatform.dto.PrivateMessageSyncDTO;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.listener.PrivateMessageListener;
import com.bx.implatform.mapper.OpenWebhookOutboxMapper;
import com.bx.implatform.mapper.PrivateMessageMapper;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.open.config.OpenPlatformConfig;
import com.bx.implatform.open.entity.OpenWebhookOutbox;
import com.bx.implatform.open.interceptor.OpenOAuthInterceptor;
import com.bx.implatform.open.mapper.OpenOAuthClientMapper;
import com.bx.implatform.open.mapper.OpenOAuthTokenMapper;
import com.bx.implatform.open.service.OpenWebhookService;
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
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mybatis.spring.annotation.MapperScan;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 针对 docs/ai/REVIEW.md 中 P4-FIX-01 ~ P4-FIX-06 全部 16 项审查问题的专项回归测试。
 */
@ExtendWith(MockitoExtension.class)
class P4ReviewFixesTest {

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
    @Mock
    private PrivateMessageMapper privateMessageMapper;
    @Mock
    private OfflinePushService offlinePushService;
    @Mock
    private RLock rLock;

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

    // ==================== P4-FIX-01 (P0-01) ====================

    @Configuration
    @MapperScan(basePackages = {"com.bx.implatform.mapper"})
    static class BaseMapperStartupTestConfig {
        @Bean
        SqlSessionFactory sqlSessionFactory() {
            MybatisConfiguration cfg = new MybatisConfiguration();
            cfg.setEnvironment(new org.apache.ibatis.mapping.Environment(
                    "test",
                    new org.mybatis.spring.transaction.SpringManagedTransactionFactory(),
                    mock(javax.sql.DataSource.class)));
            return new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(cfg);
        }

        @Bean
        PrivateMessageService privateMessageService() {
            return mock(PrivateMessageService.class);
        }

        @Bean
        PrivateMessageBatchStore privateMessageBatchStore() {
            return mock(PrivateMessageBatchStore.class);
        }

        @Bean
        IMClient imClient() {
            return mock(IMClient.class);
        }

        @Bean
        OpenOAuthInterceptor openOAuthInterceptor() {
            return mock(OpenOAuthInterceptor.class);
        }
    }

    @Test
    void p001_internalOutboxStartsWhenOpenPlatformDisabledAndNoDuplicateWhenEnabled() throws Exception {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(
                        BaseMapperStartupTestConfig.class,
                        OpenPlatformConfig.class,
                        InternalOutboxDispatcher.class,
                        OpenWebhookService.class
                );

        // 1. Default config (open-platform.enabled=false): OpenWebhookOutboxMapper & InternalOutboxDispatcher load cleanly!
        runner.withPropertyValues("open-platform.enabled=false")
                .run(ctx -> {
                    assertTrue(ctx.getStartupFailure() == null,
                            () -> "Context failed to start with open-platform.enabled=false: " + ctx.getStartupFailure());
                    assertEquals(1, ctx.getBeansOfType(OpenWebhookOutboxMapper.class).size());
                    assertNotNull(ctx.getBean(InternalOutboxDispatcher.class));
                    assertTrue(ctx.getBeansOfType(OpenWebhookService.class).isEmpty());
                    assertTrue(ctx.getBeansOfType(OpenOAuthClientMapper.class).isEmpty());
                });

        // 2. Open platform enabled (open-platform.enabled=true): ZERO duplicate OpenWebhookOutboxMapper bean registration!
        runner.withPropertyValues("open-platform.enabled=true")
                .run(ctx -> {
                    assertTrue(ctx.getStartupFailure() == null,
                            () -> "Context failed to start with open-platform.enabled=true: " + ctx.getStartupFailure());
                    assertEquals(1, ctx.getBeansOfType(OpenWebhookOutboxMapper.class).size());
                    assertNotNull(ctx.getBean(InternalOutboxDispatcher.class));
                    assertNotNull(ctx.getBean(OpenWebhookService.class));
                    assertNotNull(ctx.getBean(OpenOAuthClientMapper.class));
                    assertNotNull(ctx.getBean(OpenOAuthTokenMapper.class));
                });

        // 3. Base SQL & P4 upgrade SQL both define open_webhook_outbox + conv_key + lease columns
        Path repoRoot = Path.of("..").toAbsolutePath().normalize();
        if (!Files.exists(repoRoot.resolve("db/im-platform.sql"))) {
            repoRoot = Path.of("").toAbsolutePath().normalize();
        }
        String baseSql = Files.readString(repoRoot.resolve("db/im-platform.sql"));
        String upgradeSql = Files.readString(repoRoot.resolve("db/更新脚本/v_4.8_outbox_base_and_conv_key.sql"));
        assertTrue(baseSql.contains("open_webhook_outbox") && baseSql.contains("conv_key") && baseSql.contains("lease_until"));
        assertTrue(upgradeSql.contains("open_webhook_outbox") && upgradeSql.contains("idx_open_webhook_client_conv_status"));
    }

    // ==================== P4-FIX-02 (P1-01 ~ P1-04) ====================

    @Test
    void p101_corruptedPayloadMovesToDeliveryDlqAndReplayRestoresOriginalIdentity() {
        PrivateDeliveryCompensationService comp =
                new PrivateDeliveryCompensationService(stringRedis, imClient, metrics, 3, 15_000L, 10);

        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, RedisKey.IM_PRIVATE_DELIVERY_CREATED)),
                eq("30000"), eq("10"), eq("45000"), anyString(), anyString()))
                .thenReturn(List.of("701", "{corrupted-json", "0"));
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, PrivateDeliveryCompensationService.recalledKey(701L), RedisKey.IM_PRIVATE_MESSAGE_PENDING)),
                eq("701"), anyString(), eq("30000"), eq("45000"), anyString()))
                .thenReturn(1L);
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, RedisKey.IM_PRIVATE_DELIVERY_CREATED,
                        RedisKey.IM_PRIVATE_DELIVERY_DLQ)),
                eq("701"), anyString(), eq("30000"), anyString()))
                .thenReturn(1L);

        assertEquals(1, comp.processDueDeliveries(30_000L));
        // Corrupted payload must move to DLQ, NEVER deleted via completeDelivery
        assertEquals(1.0, meterRegistry.find("im.private.delivery.compensation").tag("outcome", "moved_to_dlq").counter().count());

        // Replay DLQ restores task into active queue while preserving id, seqNo, remaining targets, createdAtMs
        PrivateMessageVO vo = new PrivateMessageVO();
        vo.setId(702L);
        vo.setSeqNo(55L);
        vo.setContent("recovered from dlq");
        PrivateDeliveryCompensationService.PendingPrivateDeliveryTask task =
                new PrivateDeliveryCompensationService.PendingPrivateDeliveryTask(
                        702L, 55L, "101_202", "p:101_202",
                        new IMUserInfo(101L, 0), 202L, IMTerminalType.validCodes(), true, true, vo,
                        "idemp-702", List.of(new IMUserInfo(202L, 1)), List.of(), 5, 12_345L);
        PrivateDeliveryCompensationService.DeliveryDlqRecord dlqRec =
                new PrivateDeliveryCompensationService.DeliveryDlqRecord(
                        702L, JSON.toJSONString(task), task, List.of(new IMUserInfo(202L, 1)), List.of(),
                        List.of(), List.of(), 5, "max_retries_exhausted", 40_000L);
        when(hashOps.get(RedisKey.IM_PRIVATE_DELIVERY_DLQ, "702")).thenReturn(JSON.toJSONString(dlqRec));
        when(stringRedis.hasKey(PrivateDeliveryCompensationService.recalledKey(702L))).thenReturn(false);
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_DLQ, RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD,
                        RedisKey.IM_PRIVATE_DELIVERY_ZSET, RedisKey.IM_PRIVATE_DELIVERY_CREATED,
                        PrivateDeliveryCompensationService.recalledKey(702L))),
                eq("702"), anyString(), eq("60000"), eq("12345")))
                .thenReturn(1L);

        assertTrue(comp.replayDeliveryDlq(702L, 60_000L));
        assertEquals(1.0, meterRegistry.find("im.private.delivery.compensation").tag("outcome", "dlq_replayed").counter().count());
    }

    @Test
    void p102_idempotentUnpublishedHitDoesNotBypassActiveLease() {
        PrivateDeliveryCompensationService comp =
                new PrivateDeliveryCompensationService(stringRedis, imClient, metrics, 3, 15_000L, 10);
        PrivateMessageServiceImpl svc = new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter);
        svc.setObservabilityMetrics(metrics);
        svc.setCompensationService(comp);
        svc.setPrivateIdempotencyConfig(true, 86400L, false);

        PrivateMessageDTO dto = new PrivateMessageDTO();
        dto.setLocalId("loc-inflight-1");
        dto.setRecvId(202L);
        dto.setType(MessageType.TEXT.code());
        dto.setContent("hello");
        when(friendService.isFriend(101L, 202L)).thenReturn(true);
        when(sensitiveFilterUtil.filter("hello")).thenReturn("hello");

        PrivateMessage probe = new PrivateMessage();
        probe.setRecvId(202L);
        probe.setType(MessageType.TEXT.code());
        probe.setContent("hello");
        String hash = PrivateMessageServiceImpl.computePayloadHash(probe);
        String idempKey = PrivateMessageBatchStore.buildIdempotencyKey("101_202", 101L, "loc-inflight-1");

        // Record exists with published=false while Request A still holds active lease (-1)
        when(mockBatchStore.findIdempotencyRecord(idempKey))
                .thenReturn(new PrivateMessageBatchStore.IdempotencyRecord(811L, 19L, 1700000000000L, hash, false));
        when(stringRedis.hasKey(PrivateDeliveryCompensationService.recalledKey(811L))).thenReturn(false);
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, PrivateDeliveryCompensationService.recalledKey(811L), RedisKey.IM_PRIVATE_MESSAGE_PENDING)),
                eq("811"), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(List.of("-1", ""));

        PrivateMessageVO vo = svc.sendMessage(dto);

        assertEquals(811L, vo.getId());
        assertEquals(19L, vo.getSeqNo());
        verify(imClient, never()).sendPrivateMessageWithReport(any());
        verify(imClient, never()).sendPrivateMessage(any());
        assertEquals(1.0, meterRegistry.find("im.private.idempotency.hit").tag("outcome", "in_flight").counter().count());
    }

    @Test
    void p103_staleWorkerWithExpiredOrMissingLeaseCannotSendOrResurrectTask() {
        PrivateDeliveryCompensationService comp =
                new PrivateDeliveryCompensationService(stringRedis, imClient, metrics, 3, 15_000L, 10);

        // Pre-send VERIFY_AND_RENEW_LEASE returns 0 (lease expired or stolen by worker B) -> must NOT call imClient
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, RedisKey.IM_PRIVATE_DELIVERY_CREATED)),
                eq("20000"), eq("10"), eq("35000"), anyString(), anyString()))
                .thenReturn(List.of("820", "{\"messageId\":820,\"data\":{\"id\":820}}", "0"));
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, PrivateDeliveryCompensationService.recalledKey(820L), RedisKey.IM_PRIVATE_MESSAGE_PENDING)),
                eq("820"), anyString(), eq("20000"), eq("35000"), anyString()))
                .thenReturn(0L);

        comp.processDueDeliveries(20_000L);

        verify(imClient, never()).sendPrivateMessageWithReport(any());
        assertEquals(1.0, meterRegistry.find("im.private.delivery.compensation").tag("outcome", "lease_lost").counter().count());
    }

    @Test
    void p104_recallCancelsOriginalDeliveryAndEnrollsRecallNoticeInRecoverablePipeline() {
        PrivateDeliveryCompensationService comp = spy(
                new PrivateDeliveryCompensationService(stringRedis, imClient, metrics, 3, 15_000L, 10));
        DeliveryAckTracker mockAckTracker = mock(DeliveryAckTracker.class);
        PrivateMessageServiceImpl svc = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter));
        svc.setCompensationService(comp);
        svc.setDeliveryAckTracker(mockAckTracker);

        PrivateMessage orig = new PrivateMessage();
        orig.setId(910L);
        orig.setSendId(101L);
        orig.setRecvId(202L);
        orig.setConvKey("101_202");
        orig.setStatus(MessageStatus.PENDING.code());
        orig.setSendTime(new Date());

        doReturn(orig).when(svc).getById(910L);
        when(mockBatchStore.updatePendingStatusIfNot(910L, MessageStatus.RECALL.code())).thenReturn(true);
        doReturn(true).when(svc).update(any(LambdaUpdateWrapper.class));
        when(mockBatchStore.tryAcquireIdempFallbackLock(anyString(), anyString(), anyLong())).thenReturn(true);
        when(mockBatchStore.isIdempFallbackLockOwned(anyString(), anyString())).thenReturn(true);
        doAnswer(inv -> {
            PrivateMessage m = inv.getArgument(0);
            PrivateDeliveryCompensationService.PendingPrivateDeliveryTask t = inv.getArgument(7);
            m.setId(911L);
            m.setSeqNo(88L);
            t.setMessageId(911L);
            t.setSeqNo(88L);
            return true;
        }).when(mockBatchStore).enqueueNewIdempotentWithDelivery(
                any(), anyString(), anyString(), anyLong(), anyString(), anyString(), anyLong(),
                any(), anyLong(), anyString(), anyString(), anyString(), any());
        lenient().when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, PrivateDeliveryCompensationService.recalledKey(911L), RedisKey.IM_PRIVATE_MESSAGE_PENDING)),
                eq("911"), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(1L);
        when(imClient.sendPrivateMessageWithReport(any())).thenReturn(new com.bx.imclient.sender.PrivateDispatchReport());

        PrivateMessageVO recallVo = svc.recallMessage(910L);

        assertEquals(911L, recallVo.getId());
        assertEquals(MessageType.RECALL.code(), recallVo.getType());
        verify(comp).cancelForRecall(910L);
        verify(mockAckTracker).cancelMessage(910L, 202L);
        verify(imClient).sendPrivateMessageWithReport(any());
    }

    // ==================== P4-FIX-03 (P1-05, P1-06) ====================

    @Test
    void p105_syncMessagesDoesNotSkipUnresolvedDlqSeqNoAndReturnsConfirmedFalse() {
        PrivateMessageServiceImpl svc = spy(new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter));
        svc.setObservabilityMetrics(metrics);

        PrivateMessage m100 = msg(1000L, 100L, 101L, 202L);
        PrivateMessage m102 = msg(1002L, 102L, 101L, 202L);

        when(mockBatchStore.getSeqValue(anyString())).thenReturn(102L);
        when(mockBatchStore.findDlqSeqNosInRange("101_202", 100L, 102L)).thenReturn(Set.of(101L));
        when(mockBatchStore.hasPendingForConv(101L, 202L)).thenReturn(false);
        when(messageDeletionService.findByChatIdAndType(eq(101L), any(), eq(202L))).thenReturn(List.of());
        when(mockReadPositionStore.multiGetPrivatePositions(anyList())).thenReturn(Map.of());
        doReturn(List.of(m100, m102)).when(svc).list(any(Wrapper.class));

        PrivateMessageSyncDTO dto = new PrivateMessageSyncDTO();
        dto.setFriendId(202L);
        dto.setFromSeqNo(100L);
        dto.setToSeqNo(102L);
        dto.setIncludeBaseline(false);

        MessageSyncVO<PrivateMessageVO> res = svc.syncMessages(dto);

        assertFalse(res.getConfirmed(), "Unresolved DLQ seq 101 must force confirmed=false");
        assertTrue(res.getSkipRanges().isEmpty(), "Unresolved DLQ seq 101 MUST NOT be placed in skipRanges");
        assertEquals(2, res.getMessages().size());
    }

    @Test
    void p106_corruptedJsonIsolatesUsingIndependentMetaAndReconcilesOrphanedPendingDirOnlyAfterDbConfirm() {
        PrivateMessageBatchStore store = new PrivateMessageBatchStore(
                stringRedis, jdbcTemplate, redissonClient, redisTemplate);
        store.setObservabilityMetrics(metrics);

        when(redissonClient.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH)).thenReturn(rLock);
        when(rLock.tryLock()).thenReturn(true);
        when(zSetOps.range(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, 0, 499))
                .thenReturn(Set.of("505"))
                .thenReturn(Set.of());
        when(hashOps.multiGet(eq(RedisKey.IM_PRIVATE_MESSAGE_PENDING), anyList()))
                .thenReturn(List.of("{bad-json-payload"));
        when(hashOps.get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "505"))
                .thenReturn("101:202:101_202|77");

        store.flush();

        // Even with corrupted JSON, independent PENDING_META recovers direction (101:202) and convKey/seqNo (101_202, 77)!
        verify(stringRedis).execute(
                any(RedisScript.class),
                eq(List.of(
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                        RedisKey.IM_PRIVATE_MESSAGE_DLQ,
                        PrivateMessageBatchStore.pendingDirKey(101L, 202L),
                        PrivateMessageBatchStore.dlqDirKey(101L, 202L),
                        PrivateMessageBatchStore.dlqSeqKey("101_202"),
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ)),
                eq("505"), eq("505"), eq("77"), anyString(), eq("")
        );

        // Orphaned pending dir ID is reconciled ONLY when confirmed persisted in MySQL
        ReadPositionStore readStore = new ReadPositionStore(stringRedis, jdbcTemplate);
        when(hashOps.hasKey(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "506")).thenReturn(false);
        when(hashOps.hasKey(RedisKey.IM_PRIVATE_MESSAGE_DLQ, "506")).thenReturn(false);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(506L))).thenReturn(1);

        assertTrue(readStore.reconcileOrphanedPendingDirId(PrivateMessageBatchStore.pendingDirKey(101L, 202L), 506L));
        verify(zSetOps).remove(PrivateMessageBatchStore.pendingDirKey(101L, 202L), "506");
    }

    // ==================== P4-FIX-04 (P1-07 Real Spring @Transactional Rollback) ====================

    @Configuration
    @EnableTransactionManagement
    static class SpringTxRollbackTestConfig {
        @Bean
        PlatformTransactionManager transactionManager() {
            return new AbstractPlatformTransactionManager() {
                @Override
                protected Object doGetTransaction() {
                    return new Object();
                }

                @Override
                protected void doBegin(Object transaction, TransactionDefinition definition) {
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) {
                }
            };
        }

        @Bean
        TxFriendOutboxCaller txFriendOutboxCaller(InternalOutboxDispatcher dispatcher) {
            return new TxFriendOutboxCaller(dispatcher);
        }
    }

    static class TxFriendOutboxCaller {
        private final InternalOutboxDispatcher dispatcher;

        TxFriendOutboxCaller(InternalOutboxDispatcher dispatcher) {
            this.dispatcher = dispatcher;
        }

        @Transactional(rollbackFor = Exception.class)
        public void enqueueAndFail(InternalOutboxDispatcher.FriendOutboxPayload payload) {
            dispatcher.enqueueFriendEvent(InternalOutboxDispatcher.EVENT_FRIEND_ADDED, payload);
            throw new IllegalStateException("simulated db failure");
        }

        @Transactional(rollbackFor = Exception.class)
        public void enqueueAndCommit(InternalOutboxDispatcher.FriendOutboxPayload payload) {
            dispatcher.enqueueFriendEvent(InternalOutboxDispatcher.EVENT_FRIEND_ADDED, payload);
        }
    }

    @Test
    void p107_realSpringTransactionRollbackSuppressesAfterCommitWhileCommitDelivers() {
        OpenWebhookOutboxMapper outboxMapper = mock(OpenWebhookOutboxMapper.class);
        PrivateMessageService pmService = mock(PrivateMessageService.class);
        AtomicInteger asyncCalls = new AtomicInteger();
        InternalOutboxDispatcher dispatcher = new InternalOutboxDispatcher(
                outboxMapper, pmService, mockBatchStore, imClient, metrics, r -> asyncCalls.incrementAndGet(), 5, 30L);

        doAnswer(inv -> {
            OpenWebhookOutbox r = inv.getArgument(0);
            r.setId(42L);
            return 1;
        }).when(outboxMapper).insert(any(OpenWebhookOutbox.class));

        new ApplicationContextRunner()
                .withUserConfiguration(SpringTxRollbackTestConfig.class)
                .withBean(InternalOutboxDispatcher.class, () -> dispatcher)
                .run(ctx -> {
                    TxFriendOutboxCaller caller = ctx.getBean(TxFriendOutboxCaller.class);
                    InternalOutboxDispatcher.FriendOutboxPayload payload =
                            new InternalOutboxDispatcher.FriendOutboxPayload("101_202", 101L, 0, 202L, 5L, null, null);

                    assertThrows(IllegalStateException.class, () -> caller.enqueueAndFail(payload));
                    assertEquals(0, asyncCalls.get(), "Rollback MUST NOT fire afterCommit delivery");

                    caller.enqueueAndCommit(payload);
                    assertEquals(1, asyncCalls.get(), "Commit MUST fire afterCommit delivery once");
                });
    }

    // ==================== P4-FIX-05 (P1-09, P1-10) ====================

    @Test
    void p109_multicasterAndPrivateMessageListenerPropagateConnGenToDeliveryAckTracker() {
        DeliveryAckTracker mockTracker = mock(DeliveryAckTracker.class);
        DeliveryAckProperties ackProps = new DeliveryAckProperties();
        ackProps.setEnabled(true);

        PrivateMessageListener listener = new PrivateMessageListener();
        ReflectionTestUtils.setField(listener, "batchStore", mockBatchStore);
        ReflectionTestUtils.setField(listener, "ackProperties", ackProps);
        ReflectionTestUtils.setField(listener, "ackTracker", mockTracker);
        ReflectionTestUtils.setField(listener, "offlinePushService", offlinePushService);

        MessageListenerMulticaster multicaster = new MessageListenerMulticaster();
        ReflectionTestUtils.setField(multicaster, "messageListeners", List.<MessageListener>of(listener));

        IMBatchSendResult<PrivateMessageVO> batch = new IMBatchSendResult<>();
        batch.setSender(new IMUserInfo(101L, 0));
        batch.setReceivers(List.of(new IMUserInfo(202L, IMTerminalType.APP.code())));
        batch.setCode(IMSendCode.SUCCESS.code());
        PrivateMessageVO vo = new PrivateMessageVO();
        vo.setId(660L);
        vo.setRecvId(202L);
        batch.setData(vo);
        batch.setReceiverConnGens(Map.of("202:1", "1700000000000_99_chApp"));

        multicaster.multicast(IMListenerType.PRIVATE_MESSAGE, List.of(batch));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DeliveryAckTracker.TrackItem>> captor = ArgumentCaptor.forClass(List.class);
        verify(mockTracker).trackBatch(captor.capture());
        assertEquals(1, captor.getValue().size());
        assertEquals("1700000000000_99_chApp", captor.getValue().get(0).connGen());
    }

    @Test
    void p110_retryFailureIsolatesPerTaskAndBoundsRetriesAtomically() {
        DeliveryAckProperties props = new DeliveryAckProperties();
        props.setEnabled(true);
        props.setTimeoutSeconds(15);
        props.setMaxRetries(2);
        DeliveryAckTracker tracker = new DeliveryAckTracker(
                props, stringRedis, mockBatchStore, privateMessageMapper, offlinePushService);
        tracker.setImClient(imClient);
        tracker.setObservabilityMetrics(metrics);

        PrivateMessage m1 = msg(701L, 1L, 101L, 202L);
        PrivateMessage m2 = msg(702L, 2L, 101L, 202L);

        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2, RedisKey.IM_DELIVERY_ACK_META,
                        RedisKey.IM_DELIVERY_ACK_ANOMALIES)),
                eq("50000"), eq("200"), eq("65000"), anyString()))
                .thenReturn(List.of("701:202:1", "0|35000|g1|tok1|65000", "702:202:1", "0|35000|g2|tok1|65000"));
        when(mockBatchStore.findPendingBatch(any())).thenReturn(Map.of(701L, m1, 702L, m2));
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2, RedisKey.IM_DELIVERY_ACK_META)),
                eq("701:202:1"), eq("g1"), eq("tok1"), eq("50000"), eq("65000"), eq("2"))).thenReturn(1L);
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2, RedisKey.IM_DELIVERY_ACK_META)),
                eq("702:202:1"), eq("g2"), eq("tok1"), eq("50000"), eq("65000"), eq("2"))).thenReturn(1L);

        tracker.setClock(() -> 50_000L);
        // First task send throws, second task MUST still succeed!
        doThrow(new RuntimeException("kafka broker down"))
                .doNothing()
                .when(imClient).sendPrivateMessage(any());

        int count = tracker.processDueTimeouts();

        assertEquals(2, count);
        verify(imClient, times(2)).sendPrivateMessage(any());
        assertEquals(1.0, meterRegistry.find("im.private.ack.events").tag("outcome", "retry_send_error").counter().count());
        assertEquals(1.0, meterRegistry.find("im.private.ack.events").tag("outcome", "timeout_retry").counter().count());
    }

    // ==================== P4-FIX-06 (P2-01, P2-02, P2-03, P2-05) ====================

    @Test
    void p202_receiptWindowIsolatesFirstFailureAndAcksSecondWhileNackingFirst() {
        PrivateMessageServiceImpl svc = new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter);
        svc.setPrivateReceiptWindowEnabled(true);

        ReadPositionStore.PrivateReceiptWindow w1 = new ReadPositionStore.PrivateReceiptWindow(101L, 202L, 50L, "tok1");
        ReadPositionStore.PrivateReceiptWindow w2 = new ReadPositionStore.PrivateReceiptWindow(101L, 303L, 80L, "tok2");
        when(mockReadPositionStore.claimPendingPrivateReceipts()).thenReturn(List.of(w1, w2));

        doThrow(new RuntimeException("transient send failure"))
                .doNothing()
                .when(imClient).sendPrivateMessage(any());

        svc.flushPrivateReceiptPushes();

        verify(mockReadPositionStore).nackPrivateReceipt(w1);
        verify(mockReadPositionStore, never()).ackPrivateReceipt(w1);
        verify(mockReadPositionStore).ackPrivateReceipt(w2);
    }

    @Test
    void p203_legacyPrivateDirtyHashEntriesBackfilledIntoDirtySetWithResumablePageLua() {
        ReadPositionStore readStore = new ReadPositionStore(stringRedis, jdbcTemplate);
        when(hashOps.size(RedisKey.IM_PRIVATE_READED_DIRTY)).thenReturn(2L);
        when(valueOps.get(RedisKey.IM_PRIVATE_READED_DIRTY_BACKFILL_CURSOR)).thenReturn(null);
        when(setOps.size(RedisKey.IM_PRIVATE_READED_DIRTY_SET)).thenReturn(0L);
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_READED_DIRTY,
                        RedisKey.IM_PRIVATE_READED_DIRTY_SET,
                        RedisKey.IM_PRIVATE_READED_DIRTY_BACKFILL_CURSOR)),
                eq("200"), eq("300")))
                .thenReturn(List.of("0", 2L, 2L));

        int scanned = readStore.backfillLegacyPrivateDirtySetIfNeeded();

        assertEquals(2, scanned);
        verify(stringRedis).execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_READED_DIRTY,
                        RedisKey.IM_PRIVATE_READED_DIRTY_SET,
                        RedisKey.IM_PRIVATE_READED_DIRTY_BACKFILL_CURSOR)),
                eq("200"), eq("300"));
    }

    @Test
    void p205_oldestDeliveryAgeUsesCreatedIndexAndMysqlRowLockAndSerializeMetricsWork() {
        // 1. Oldest delivery age reads IM_PRIVATE_DELIVERY_CREATED (creation time, not nextRetryAt)
        PrivateDeliveryCompensationService comp =
                new PrivateDeliveryCompensationService(stringRedis, imClient, metrics, 3, 15_000L, 10);
        double createdMs = (double) (System.currentTimeMillis() - 5000L);
        when(zSetOps.rangeWithScores(RedisKey.IM_PRIVATE_DELIVERY_CREATED, 0, 0))
                .thenReturn(Set.of(new DefaultTypedTuple<>("999", createdMs)));
        long ageMs = comp.getOldestPendingDeliveryAgeMs();
        assertTrue(ageMs >= 4500L && ageMs <= 15_000L, "Expected oldest age ~5000ms, got " + ageMs);

        // 2. MySQL InnoDB row lock delta sampling
        PrivateMessageBatchStore batchStore = new PrivateMessageBatchStore(
                stringRedis, jdbcTemplate, redissonClient, redisTemplate);
        batchStore.setObservabilityMetrics(metrics);
        when(jdbcTemplate.queryForList(anyString()))
                .thenReturn(List.of(
                        Map.of("Variable_name", "Innodb_row_lock_waits", "Value", "10"),
                        Map.of("Variable_name", "Innodb_row_lock_time", "Value", "100")))
                .thenReturn(List.of(
                        Map.of("Variable_name", "Innodb_row_lock_waits", "Value", "13"),
                        Map.of("Variable_name", "Innodb_row_lock_time", "Value", "145")));
        batchStore.sampleMysqlRowLockStats(); // baseline
        batchStore.sampleMysqlRowLockStats(); // delta: waits=3, time=45ms
        assertEquals(3.0, meterRegistry.find("im.private.mysql.row_lock.waits").counter().count());
        assertEquals(45.0, meterRegistry.find("im.private.mysql.row_lock.time.ms").counter().count());

        // 3. MQPublisher records caller-thread serialization metrics
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, byte[]> kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.send(anyString(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        MQTopology topology = mock(MQTopology.class);
        when(topology.topicName(anyString())).thenReturn("im.result.private");
        MQPublisher publisher = new MQPublisher(kafkaTemplate, topology, 5000L, 1,
                new org.springframework.beans.factory.ObjectProvider<>() {
                    @Override public MQMetricsRecorder getObject(Object... args) { return metrics; }
                    @Override public MQMetricsRecorder getIfAvailable() { return metrics; }
                    @Override public MQMetricsRecorder getIfUnique() { return metrics; }
                    @Override public MQMetricsRecorder getObject() { return metrics; }
                });
        try {
            publisher.sendAsync("im:result:private:im-platform", "101", Map.of("id", 1L, "recvId", 202L));
            assertEquals(1L, meterRegistry.find("im.kafka.serialize.duration").timer().count());
            assertTrue(meterRegistry.find("im.kafka.serialize.bytes").counter().count() > 0);
        } finally {
            publisher.shutdown();
        }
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
