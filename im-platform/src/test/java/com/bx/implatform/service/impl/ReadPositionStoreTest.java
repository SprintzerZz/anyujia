package com.bx.implatform.service.impl;

import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.enums.MessageStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReadPositionStoreTest {

    @Mock
    private StringRedisTemplate redis;
    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private HashOperations<String, Object, Object> hashOps;
    @Mock
    private SetOperations<String, String> setOps;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private ZSetOperations<String, String> zSetOps;

    private ReadPositionStore store;

    @BeforeEach
    void setUp() {
        lenient().when(redis.opsForHash()).thenReturn(hashOps);
        lenient().when(redis.opsForSet()).thenReturn(setOps);
        lenient().when(redis.opsForValue()).thenReturn(valueOps);
        lenient().when(redis.opsForZSet()).thenReturn(zSetOps);
        store = new ReadPositionStore(redis, jdbc);
    }

    @Test
    void advancePrivatePosition_returnsAdvancedWhenCursorMovesForward() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(List.of(1L, 100L, 120L));

        ReadPositionStore.AdvanceResult res = store.advancePrivatePosition(1L, 2L, 120L, 0L);

        assertTrue(res.advanced());
        assertEquals(100L, res.oldId());
        assertEquals(120L, res.newId());
    }

    @Test
    void advancePrivatePosition_isIdempotentWhenMessageIdNotGreater() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(List.of(0L, 120L, 120L));

        ReadPositionStore.AdvanceResult res = store.advancePrivatePosition(1L, 2L, 115L, 0L);

        assertFalse(res.advanced());
        assertEquals(120L, res.oldId());
        assertEquals(120L, res.newId());
    }

    @Test
    void flushPrivateReadPositions_defersOnlyBlockedDirectionWhenPendingInsertNotYetFlushed() {
        when(setOps.distinctRandomMembers(RedisKey.IM_PRIVATE_READED_DIRTY_SET, 200L))
                .thenReturn(Set.of("1:2"));
        when(hashOps.multiGet(RedisKey.IM_PRIVATE_READED_DIRTY, List.of("1:2")))
                .thenReturn(List.of("100:120"));
        when(zSetOps.range(PrivateMessageBatchStore.pendingDirKey(1L, 2L), 0, 0))
                .thenReturn(Set.of("101"));
        when(zSetOps.range(PrivateMessageBatchStore.dlqDirKey(1L, 2L), 0, 0))
                .thenReturn(Set.of());

        store.flushPrivateReadPositions();

        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void flushPrivateReadPositions_updatesMysqlAndAcksDirtyWhenDirectionPendingPassed() {
        when(setOps.distinctRandomMembers(RedisKey.IM_PRIVATE_READED_DIRTY_SET, 200L))
                .thenReturn(Set.of("1:2"));
        when(hashOps.multiGet(RedisKey.IM_PRIVATE_READED_DIRTY, List.of("1:2")))
                .thenReturn(List.of("100:120"));
        when(zSetOps.range(PrivateMessageBatchStore.pendingDirKey(1L, 2L), 0, 0))
                .thenReturn(Set.of("125"));
        when(zSetOps.range(PrivateMessageBatchStore.dlqDirKey(1L, 2L), 0, 0))
                .thenReturn(Set.of());

        store.flushPrivateReadPositions();

        verify(jdbc).update(
                eq("UPDATE im_private_message SET status=? WHERE send_id=? AND recv_id=? AND id>? AND id<=? AND status<>?"),
                eq(MessageStatus.READED.code()), eq(1L), eq(2L), eq(100L), eq(120L), eq(MessageStatus.RECALL.code())
        );
        verify(redis).execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_READED_DIRTY, RedisKey.IM_PRIVATE_READED_DIRTY_SET)),
                eq("1:2"), eq("120")
        );
    }

    @Test
    void flushGroupReadPositions_batchesUpsertWithGreatestAndClearsDirtySet() {
        when(setOps.distinctRandomMembers(RedisKey.IM_GROUP_READED_DIRTY, 500L))
                .thenReturn(Set.of("10:200"));
        when(hashOps.multiGet(ReadPositionStore.groupReadKey(10L), List.of("200")))
                .thenReturn(List.of("999"));

        store.flushGroupReadPositions();

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sqlCaptor.capture(), any(Object[].class));
        assertTrue(sqlCaptor.getValue().contains("INSERT INTO im_group_read_position"));
        assertTrue(sqlCaptor.getValue().contains("GREATEST(max_readed_id, VALUES(max_readed_id))"));
        verify(setOps).remove(eq(RedisKey.IM_GROUP_READED_DIRTY), eq("10:200"));
    }

    @Test
    void getGroupReadPositions_backfillsFromDbOnCacheMiss() {
        String key = ReadPositionStore.groupReadKey(88L);
        String loadedKey = RedisKey.IM_GROUP_READED_LOADED + ":88";
        when(redis.hasKey(key)).thenReturn(false);
        when(redis.hasKey(loadedKey)).thenReturn(false);
        when(jdbc.queryForList(anyString(), eq(88L)))
                .thenReturn(List.of(Map.of("user_id", 7L, "max_readed_id", 555L)));
        when(hashOps.entries(key)).thenReturn(Map.of("7", "555"));

        Map<Long, Long> positions = store.getGroupReadPositions(88L);

        assertEquals(Map.of(7L, 555L), positions);
        verify(redis).execute(any(RedisScript.class), eq(List.of(key)), eq("7"), eq("555"));
        verify(valueOps).set(eq(loadedKey), eq("1"), anyLong(), eq(TimeUnit.HOURS));
    }

    @Test
    void popPendingGroupReceipts_parsesFlattenedLuaResult() {
        when(redis.execute(any(RedisScript.class), eq(List.of(RedisKey.IM_GROUP_RECEIPT_PENDING)), eq("100")))
                .thenReturn(List.of("10", "50:80", "11", "0:25"));

        List<ReadPositionStore.ReceiptWindow> windows = store.popPendingGroupReceipts();

        assertEquals(2, windows.size());
        assertEquals(new ReadPositionStore.ReceiptWindow(10L, 50L, 80L), windows.get(0));
        assertEquals(new ReadPositionStore.ReceiptWindow(11L, 0L, 25L), windows.get(1));
    }
}
