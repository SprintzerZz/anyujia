package com.bx.implatform.service.impl;

import com.bx.imclient.IMClient;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.UserMapper;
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
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PrivatePerformanceOptimizationTest {

    @Mock
    private StringRedisTemplate stringRedis;
    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private RedissonClient redisson;
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private ZSetOperations<String, String> zSetOps;
    @Mock
    private SetOperations<String, String> setOps;
    @Mock
    private UserMapper userMapper;
    @Mock
    private FriendService friendService;
    @Mock
    private IMClient imClient;
    @Mock
    private MessageDeletionService messageDeletionService;
    @Mock
    private SensitiveFilterUtil sensitiveFilterUtil;
    @Mock
    private PrivateMessageBatchStore mockBatchStore;
    @Mock
    private ReadPositionStore mockReadPositionStore;
    @Mock
    private BlacklistService blacklistService;
    @Mock
    private RateLimiter rateLimiter;

    private SimpleMeterRegistry registry;
    private MessageObservabilityMetrics metrics;

    @BeforeEach
    void setUp() {
        lenient().when(stringRedis.opsForZSet()).thenReturn(zSetOps);
        lenient().when(stringRedis.opsForSet()).thenReturn(setOps);
        registry = new SimpleMeterRegistry();
        metrics = new MessageObservabilityMetrics(registry, 10_000L, 50, 10_000L);

        UserSession session = new UserSession();
        session.setUserId(101L);
        session.setTerminal(1);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("session", session);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void flushPendingFastPathSkipsDistributedLockWhenStagingIsEmpty() {
        when(zSetOps.zCard(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS)).thenReturn(0L);
        PrivateMessageBatchStore realStore = new PrivateMessageBatchStore(
                stringRedis, jdbc, redisson, redisTemplate);

        realStore.flushPending();

        verify(redisson, never()).getLock(anyString());
    }

    @Test
    void blacklistCheckInteractionResolvesBothDirectionsInSingleLuaCallOnCacheHit() {
        BlacklistServiceImpl blacklist = new BlacklistServiceImpl(userMapper, stringRedis);
        blacklist.setObservabilityMetrics(metrics);

        // Both cached, neither blocked -> 1 Lua call, 0 hasKey/isMember calls
        when(stringRedis.execute(any(RedisScript.class), anyList(), eq("202"), eq("101")))
                .thenReturn(List.of(1L, 0L, 1L, 0L));

        blacklist.checkInteraction(101L, 202L, "消息已被对方拒收");

        verify(stringRedis, times(1)).execute(any(RedisScript.class), anyList(), eq("202"), eq("101"));
        verify(stringRedis, never()).hasKey(anyString());
        verify(setOps, never()).isMember(anyString(), any());
        assertEquals(1L, registry.find("im.private.lua.duration").tag("script", "blacklist").timer().count());

        // Target blocked self -> immediately throws without extra RTT
        when(stringRedis.execute(any(RedisScript.class), anyList(), eq("202"), eq("101")))
                .thenReturn(List.of(1L, 0L, 1L, 1L));
        GlobalException ex = assertThrows(GlobalException.class,
                () -> blacklist.checkInteraction(101L, 202L, "消息已被对方拒收"));
        assertEquals("消息已被对方拒收", ex.getMessage());
    }

    @Test
    void privateReadReceiptWindowDefersPeerReceiptAndFlushesMergedMaxId() {
        PrivateMessageServiceImpl service = new PrivateMessageServiceImpl(
                friendService, imClient, messageDeletionService, sensitiveFilterUtil,
                redisTemplate, redisson, mockBatchStore, mockReadPositionStore, blacklistService, rateLimiter
        );
        service.setPrivateReceiptWindowEnabled(true);

        when(mockReadPositionStore.getCachedPrivatePosition(202L, 101L)).thenReturn(100L);
        when(mockReadPositionStore.advancePrivatePosition(202L, 101L, 105L, 0L))
                .thenReturn(new ReadPositionStore.AdvanceResult(true, 100L, 105L));

        service.readedMessage(202L, 105L);

        // Only self-sync READED pushed immediately; peer RECEIPT coalesced in Redis window
        verify(mockReadPositionStore).enqueuePrivateReceipt(101L, 202L, 105L);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMPrivateMessage<PrivateMessageVO>> immediateCaptor = ArgumentCaptor.forClass(IMPrivateMessage.class);
        verify(imClient, times(1)).sendPrivateMessage(immediateCaptor.capture());
        assertEquals(MessageType.READED.code(), immediateCaptor.getValue().getData().getType());
        assertTrue(immediateCaptor.getValue().getSendToSelf());

        // Scheduled flush claims merged max ID 105 with lease, emits 1 RECEIPT with unified routeKey, and ACKs it
        ReadPositionStore.PrivateReceiptWindow claimed = new ReadPositionStore.PrivateReceiptWindow(101L, 202L, 105L, "tok-1");
        when(mockReadPositionStore.claimPendingPrivateReceipts()).thenReturn(List.of(claimed));
        service.flushPrivateReceiptPushes();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<IMPrivateMessage<PrivateMessageVO>> allCaptor = ArgumentCaptor.forClass(IMPrivateMessage.class);
        verify(imClient, times(2)).sendPrivateMessage(allCaptor.capture());
        IMPrivateMessage<PrivateMessageVO> receiptPush = allCaptor.getAllValues().get(1);
        assertEquals(MessageType.RECEIPT.code(), receiptPush.getData().getType());
        assertEquals(202L, receiptPush.getRecvId());
        assertFalse(receiptPush.getSendToSelf());
        assertEquals("p:101_202", receiptPush.getRouteKey());
        assertTrue(receiptPush.getData().getContent().contains("105"));
        verify(mockReadPositionStore).ackPrivateReceipt(claimed);
    }
}
