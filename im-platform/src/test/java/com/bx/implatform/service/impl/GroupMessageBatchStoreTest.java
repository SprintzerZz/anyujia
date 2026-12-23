package com.bx.implatform.service.impl;

import com.alibaba.fastjson.JSON;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.enums.MessageStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
class GroupMessageBatchStoreTest {

    @Mock
    private StringRedisTemplate redis;
    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private RedissonClient redisson;
    @Mock
    private RLock lock;
    @Mock
    private HashOperations<String, Object, Object> hashOps;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private ZSetOperations<String, String> zSetOps;

    private GroupMessageBatchStore store;

    @BeforeEach
    void setUp() {
        lenient().when(redis.opsForHash()).thenReturn(hashOps);
        lenient().when(redis.opsForValue()).thenReturn(valueOps);
        lenient().when(redis.opsForZSet()).thenReturn(zSetOps);
        lenient().when(redisson.getLock(anyString())).thenReturn(lock);
        store = new GroupMessageBatchStore(redis, jdbc, redisson);
    }

    @Test
    void enqueueNew_initializesCounterAndSeqBeforeAtomicAllocation() {
        when(redis.hasKey(RedisKey.IM_GROUP_MESSAGE_ID_COUNTER)).thenReturn(false);
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(100L);
        when(zSetOps.range(RedisKey.IM_GROUP_MESSAGE_PENDING_IDS, 0, -1)).thenReturn(Set.of("105"));
        when(redis.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenReturn(List.of(0L, 0L))
                .thenReturn(List.of(-2L, 0L))
                .thenReturn(List.of(106L, 12L));

        AtomicInteger seqInitCalls = new AtomicInteger();
        GroupMessage msg = new GroupMessage();
        msg.setGroupId(9L);
        msg.setSendId(2L);
        msg.setContent("hello");
        msg.setType(0);
        msg.setStatus(MessageStatus.PENDING.code());
        msg.setSendTime(new Date());

        store.enqueueNew(msg, "im:message:group:max_seq:9", "im:message:group:max_id:9", 86400L,
                seqInitCalls::incrementAndGet);

        assertEquals(106L, msg.getId());
        assertEquals(12L, msg.getSeqNo());
        assertEquals(1, seqInitCalls.get());
        verify(valueOps).set(RedisKey.IM_GROUP_MESSAGE_ID_COUNTER, "105");
        verify(redis, times(3)).execute(any(RedisScript.class), anyList(), any(), any());
    }

    @Test
    void enqueueNew_throwsOnJsSafeIntegerOverflow() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenReturn(List.of(-1L, 0L));

        GroupMessage msg = new GroupMessage();
        msg.setGroupId(9L);
        msg.setContent("overflow");
        msg.setSendTime(new Date());

        assertThrows(IllegalStateException.class, () ->
                store.enqueueNew(msg, "seq:9", "max:9", 60L, () -> {}));
    }

    @Test
    void flushPending_insertsIdempotentBatchAndAcksRedis() {
        GroupMessage m1 = new GroupMessage();
        m1.setLocalId("loc-1");
        m1.setGroupId(10L);
        m1.setSeqNo(1L);
        m1.setSendId(100L);
        m1.setSendNickName("alice");
        m1.setContent("hi");
        m1.setAtUserIds("101,102");
        m1.setReceipt(true);
        m1.setReceiptOk(false);
        m1.setType(0);
        m1.setStatus(MessageStatus.PENDING.code());
        m1.setSendTime(new Date(1764000000000L));

        when(zSetOps.zCard(RedisKey.IM_GROUP_MESSAGE_PENDING_IDS)).thenReturn(1L);
        when(zSetOps.range(RedisKey.IM_GROUP_MESSAGE_PENDING_IDS, 0, 499)).thenReturn(Set.of("501"));
        when(hashOps.multiGet(eq(RedisKey.IM_GROUP_MESSAGE_PENDING), anyList()))
                .thenReturn(List.of(JSON.toJSONString(m1)));

        store.flushPending();

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(sqlCaptor.capture(), argsCaptor.capture());
        String sql = sqlCaptor.getValue();
        assertTrue(sql.contains("INSERT INTO im_group_message"));
        assertTrue(sql.contains("ON DUPLICATE KEY UPDATE id=id"));
        assertEquals(13, argsCaptor.getValue().length);
        assertEquals(501L, argsCaptor.getValue()[0]);
        assertEquals("loc-1", argsCaptor.getValue()[1]);
        assertEquals(10L, argsCaptor.getValue()[2]);
        assertEquals(1L, argsCaptor.getValue()[3]);
        assertEquals(true, argsCaptor.getValue()[8]);
        assertEquals(false, argsCaptor.getValue()[9]);
        verify(redis).execute(any(RedisScript.class),
                eq(List.of(RedisKey.IM_GROUP_MESSAGE_PENDING, RedisKey.IM_GROUP_MESSAGE_PENDING_IDS)),
                eq("501"));
    }

    @Test
    void updatePendingStatus_updatesStagedCopyAndReturnsFalseWhenAlreadyFlushed() {
        GroupMessage staged = new GroupMessage();
        staged.setGroupId(10L);
        staged.setStatus(MessageStatus.PENDING.code());
        when(hashOps.get(RedisKey.IM_GROUP_MESSAGE_PENDING, "777"))
                .thenReturn(JSON.toJSONString(staged))
                .thenReturn(null);

        assertTrue(store.updatePendingStatus(777L, MessageStatus.RECALL.code()));
        ArgumentCaptor<String> updatedJson = ArgumentCaptor.forClass(String.class);
        verify(hashOps).put(eq(RedisKey.IM_GROUP_MESSAGE_PENDING), eq("777"), updatedJson.capture());
        assertEquals(MessageStatus.RECALL.code(), JSON.parseObject(updatedJson.getValue(), GroupMessage.class).getStatus());

        assertFalse(store.updatePendingStatus(777L, MessageStatus.RECALL.code()));
    }

    @Test
    void findMinPendingId_returnsLowestPendingIdOrNull() {
        when(zSetOps.range(RedisKey.IM_GROUP_MESSAGE_PENDING_IDS, 0, 0))
                .thenReturn(Set.of("888"))
                .thenReturn(Set.of());

        assertEquals(888L, store.findMinPendingId());
        assertNull(store.findMinPendingId());
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void hasPendingAndSeqValues_readsRedisDirectly() {
        when(zSetOps.zCard(RedisKey.IM_GROUP_MESSAGE_PENDING_IDS)).thenReturn(2L).thenReturn(0L);
        when(valueOps.get("im:message:group:max_seq:10")).thenReturn("120");
        when(valueOps.multiGet(List.of("im:message:group:max_seq:10", "im:message:group:max_seq:11")))
                .thenReturn(java.util.Arrays.asList("120", null));

        assertTrue(store.hasPending());
        assertFalse(store.hasPending());
        assertEquals(120L, store.getSeqValue("im:message:group:max_seq:10"));
        assertEquals(java.util.Arrays.asList(120L, null),
                store.multiGetSeqValues(List.of("im:message:group:max_seq:10", "im:message:group:max_seq:11")));
    }
}
