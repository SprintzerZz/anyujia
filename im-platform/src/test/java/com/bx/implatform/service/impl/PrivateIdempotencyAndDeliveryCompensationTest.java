package com.bx.implatform.service.impl;

import com.alibaba.fastjson.JSON;
import com.bx.imclient.IMClient;
import com.bx.imclient.sender.PrivateDispatchReport;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.dto.PrivateMessageDTO;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.service.BlacklistService;
import com.bx.implatform.service.FriendService;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RateLimiter;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.PrivateMessageVO;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PrivateIdempotencyAndDeliveryCompensationTest {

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
    private PrivateMessageBatchStore batchStore;
    @Mock
    private ReadPositionStore readPositionStore;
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

    private SimpleMeterRegistry registry;
    private MessageObservabilityMetrics metrics;
    private PrivateDeliveryCompensationService compensationService;
    private PrivateMessageServiceImpl privateService;

    @BeforeEach
    void setUp() {
        UserSession session = new UserSession();
        session.setUserId(101L);
        session.setTerminal(IMTerminalType.WEB.code());
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("session", session);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        lenient().when(stringRedis.opsForHash()).thenReturn(hashOps);
        lenient().when(stringRedis.opsForZSet()).thenReturn(zSetOps);

        registry = new SimpleMeterRegistry();
        metrics = new MessageObservabilityMetrics(registry, 10_000L, 50, 10_000L);
        compensationService = new PrivateDeliveryCompensationService(stringRedis, imClient, metrics, 3, 15_000L);

        privateService = new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redissonClient, batchStore, readPositionStore, blacklistService, rateLimiter
        );
        privateService.setObservabilityMetrics(metrics);
        privateService.setCompensationService(compensationService);
        privateService.setPrivateIdempotencyConfig(true, 86400L, false);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void duplicateLocalIdWithSamePayloadReturnsOriginalIdentityWithoutConsumingRateLimitOrSeq() {
        PrivateMessageDTO dto = textDto("loc-dup-1", 202L, "hello", 88L);
        when(friendService.isFriend(101L, 202L)).thenReturn(true);
        when(sensitiveFilterUtil.filter("hello")).thenReturn("hello");

        PrivateMessage hashProbe = new PrivateMessage();
        hashProbe.setRecvId(202L);
        hashProbe.setType(MessageType.TEXT.code());
        hashProbe.setContent("hello");
        hashProbe.setRefHouseId(88L);
        String expectedHash = PrivateMessageServiceImpl.computePayloadHash(hashProbe);
        String idempKey = PrivateMessageBatchStore.buildIdempotencyKey("101_202", 101L, "loc-dup-1");

        when(batchStore.findIdempotencyRecord(idempKey))
                .thenReturn(new PrivateMessageBatchStore.IdempotencyRecord(777L, 42L, 1700000000000L, expectedHash, true));

        PrivateMessageVO vo = privateService.sendMessage(dto);

        assertEquals(777L, vo.getId());
        assertEquals(42L, vo.getSeqNo());
        verify(rateLimiter, never()).checkPrivateMessage(anyLong());
        verify(imClient, never()).sendPrivateMessageWithReport(any());
        verify(imClient, never()).sendPrivateMessage(any());
        assertEquals(1.0, registry.find("im.private.idempotency.hit").tag("outcome", "published").counter().count());
    }

    @Test
    void duplicateLocalIdWithDifferentRefHouseIdThrowsConflictError() {
        PrivateMessageDTO dto = textDto("loc-conflict-1", 202L, "hello", 99L);
        when(friendService.isFriend(101L, 202L)).thenReturn(true);
        when(sensitiveFilterUtil.filter("hello")).thenReturn("hello");

        PrivateMessage orig = new PrivateMessage();
        orig.setRecvId(202L);
        orig.setType(MessageType.TEXT.code());
        orig.setContent("hello");
        orig.setRefHouseId(88L); // different refHouseId!
        String origHash = PrivateMessageServiceImpl.computePayloadHash(orig);
        String idempKey = PrivateMessageBatchStore.buildIdempotencyKey("101_202", 101L, "loc-conflict-1");

        when(batchStore.findIdempotencyRecord(idempKey))
                .thenReturn(new PrivateMessageBatchStore.IdempotencyRecord(777L, 42L, 1700000000000L, origHash, true));

        assertThrows(GlobalException.class, () -> privateService.sendMessage(dto));
        assertEquals(1.0, registry.find("im.private.idempotency.hit").tag("outcome", "conflict").counter().count());
    }

    @Test
    void partialGatewayFailureReschedulesOnlyFailedTargetsAndDoesNotMarkPublished() {
        PrivateMessageDTO dto = textDto("loc-part-1", 202L, "hi", null);
        when(friendService.isFriend(101L, 202L)).thenReturn(true);
        when(sensitiveFilterUtil.filter("hi")).thenReturn("hi");
        String idempKey = PrivateMessageBatchStore.buildIdempotencyKey("101_202", 101L, "loc-part-1");
        when(batchStore.findIdempotencyRecord(idempKey)).thenReturn(null);

        doAnswer(inv -> {
            PrivateMessage m = inv.getArgument(0);
            PrivateDeliveryCompensationService.PendingPrivateDeliveryTask task = inv.getArgument(7);
            m.setId(901L);
            m.setSeqNo(15L);
            task.setMessageId(901L);
            task.setSeqNo(15L);
            return true;
        }).when(batchStore).enqueueNewIdempotentWithDelivery(
                any(), anyString(), anyString(), anyLong(), eq(idempKey), anyString(), anyLong(), any(), anyLong(), anyString(), any());

        PrivateDispatchReport report = new PrivateDispatchReport();
        report.recordReceiversSuccess(List.of(new IMUserInfo(202L, IMTerminalType.WEB.code())));
        report.recordReceiversFailure(List.of(new IMUserInfo(202L, IMTerminalType.APP.code())));
        report.recordSelfTargetsFailure(List.of(new IMUserInfo(101L, IMTerminalType.APP.code())));
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, PrivateDeliveryCompensationService.recalledKey(901L), RedisKey.IM_PRIVATE_MESSAGE_PENDING)),
                eq("901"), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(1L);
        when(imClient.sendPrivateMessageWithReport(any())).thenReturn(report);
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET, RedisKey.IM_PRIVATE_DELIVERY_LEASE)),
                eq("901"), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(1L);

        PrivateMessageVO vo = privateService.sendMessage(dto);

        assertEquals(901L, vo.getId());
        assertEquals(15L, vo.getSeqNo());
        // Must reschedule with RESCHEDULE_DELIVERY (3 keys, 5 args including nowMs), NOT COMPLETE_DELIVERY
        verify(stringRedis).execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET, RedisKey.IM_PRIVATE_DELIVERY_LEASE)),
                eq("901"), anyString(), anyString(), anyString(), anyString()
        );
        verify(batchStore, never()).markIdempotentPublished(anyString());
        assertEquals(1.0, registry.find("im.private.delivery.compensation").tag("outcome", "partial_retry").counter().count());
    }

    @Test
    void crashBeforeKafkaReclaimsExpiredLeaseAndDispatchesFullIndependentPayload() {
        PrivateMessageVO vo = new PrivateMessageVO();
        vo.setSendId(101L);
        vo.setRecvId(202L);
        vo.setContent("survived crash after flush");
        PrivateDeliveryCompensationService.PendingPrivateDeliveryTask crashedTask =
                new PrivateDeliveryCompensationService.PendingPrivateDeliveryTask(
                        950L, 25L, "101_202", "p:101_202",
                        new IMUserInfo(101L, IMTerminalType.WEB.code()),
                        202L, IMTerminalType.validCodes(), true, true, vo,
                        "im:message:private:idemp:101_202:101:loc-crash",
                        null, null, 0, 1000L);

        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, RedisKey.IM_PRIVATE_DELIVERY_CREATED)),
                eq("20000"), eq("10"), eq("35000"), anyString(), anyString()))
                .thenReturn(List.of("950", JSON.toJSONString(crashedTask), "1"));
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, PrivateDeliveryCompensationService.recalledKey(950L), RedisKey.IM_PRIVATE_MESSAGE_PENDING)),
                eq("950"), anyString(), eq("20000"), eq("35000"), anyString()))
                .thenReturn(1L);

        PrivateDispatchReport okReport = new PrivateDispatchReport();
        okReport.recordReceiversSuccess(List.of(new IMUserInfo(202L, IMTerminalType.WEB.code())));
        okReport.recordOfflineReceivers(List.of(new IMUserInfo(202L, IMTerminalType.APP.code())));
        when(imClient.sendPrivateMessageWithReport(any())).thenReturn(okReport);
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, RedisKey.IM_PRIVATE_DELIVERY_CREATED,
                        "im:message:private:idemp:101_202:101:loc-crash")),
                eq("950"), anyString(), eq("20000")))
                .thenReturn(1L);

        int count = compensationService.processDueDeliveries(20_000L);

        assertEquals(1, count);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMPrivateMessage<PrivateMessageVO>> captor = ArgumentCaptor.forClass(IMPrivateMessage.class);
        verify(imClient).sendPrivateMessageWithReport(captor.capture());
        assertEquals(950L, captor.getValue().getData().getId());
        assertEquals(25L, captor.getValue().getData().getSeqNo());
        assertEquals("survived crash after flush", captor.getValue().getData().getContent());
        assertEquals("p:101_202", captor.getValue().getRouteKey());
        assertEquals(1.0, registry.find("im.private.delivery.compensation").tag("outcome", "lease_reclaimed").counter().count());
        assertEquals(1.0, registry.find("im.private.delivery.compensation").tag("outcome", "recovered").counter().count());
        assertEquals(1.0, registry.find("im.private.delivery.compensation").tag("outcome", "offline_fallback").counter().count());
    }

    @Test
    void partialRetryRequeriesOnlyRemainingTargetsAndExhaustsAtMaxRetries() {
        PrivateMessageVO vo = new PrivateMessageVO();
        vo.setId(960L);
        vo.setSeqNo(26L);
        vo.setSendId(101L);
        vo.setRecvId(202L);
        List<IMUserInfo> remRecv = List.of(new IMUserInfo(202L, IMTerminalType.APP.code()));
        List<IMUserInfo> remSelf = List.of(new IMUserInfo(101L, IMTerminalType.APP.code()));
        PrivateDeliveryCompensationService.PendingPrivateDeliveryTask task =
                new PrivateDeliveryCompensationService.PendingPrivateDeliveryTask(
                        960L, 26L, "101_202", "p:101_202",
                        new IMUserInfo(101L, IMTerminalType.WEB.code()),
                        202L, IMTerminalType.validCodes(), true, true, vo,
                        "im:message:private:idemp:101_202:101:loc-exhaust",
                        remRecv, remSelf, 2, 1000L); // attempt=2 -> nextAttempt=3 == maxRetries(3)

        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, RedisKey.IM_PRIVATE_DELIVERY_CREATED)),
                eq("50000"), eq("10"), eq("65000"), anyString(), anyString()))
                .thenReturn(List.of("960", JSON.toJSONString(task), "0"));
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, PrivateDeliveryCompensationService.recalledKey(960L), RedisKey.IM_PRIVATE_MESSAGE_PENDING)),
                eq("960"), anyString(), eq("50000"), eq("65000"), anyString()))
                .thenReturn(1L);

        PrivateDispatchReport stillFailed = new PrivateDispatchReport();
        stillFailed.recordReceiversFailure(remRecv);
        when(imClient.sendPrivateTargetsWithReport(any(), eq(remRecv), eq(remSelf), eq(true), any(), eq("p:101_202")))
                .thenReturn(stillFailed);
        when(stringRedis.execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, RedisKey.IM_PRIVATE_DELIVERY_CREATED,
                        RedisKey.IM_PRIVATE_DELIVERY_DLQ)),
                eq("960"), anyString(), eq("50000"), anyString()))
                .thenReturn(1L);

        int count = compensationService.processDueDeliveries(50_000L);

        assertEquals(1, count);
        // P1-01: On exhaustion, atomically moves to replayable delivery DLQ (NEVER completes/deletes as success)
        verify(stringRedis).execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE, RedisKey.IM_PRIVATE_DELIVERY_CREATED,
                        RedisKey.IM_PRIVATE_DELIVERY_DLQ)),
                eq("960"), anyString(), eq("50000"), anyString()
        );
        assertEquals(1.0, registry.find("im.private.delivery.compensation").tag("outcome", "moved_to_dlq").counter().count());
    }

    private PrivateMessageDTO textDto(String localId, Long recvId, String content, Long refHouseId) {
        PrivateMessageDTO dto = new PrivateMessageDTO();
        dto.setLocalId(localId);
        dto.setRecvId(recvId);
        dto.setType(MessageType.TEXT.code());
        dto.setContent(content);
        dto.setRefHouseId(refHouseId);
        return dto;
    }
}
